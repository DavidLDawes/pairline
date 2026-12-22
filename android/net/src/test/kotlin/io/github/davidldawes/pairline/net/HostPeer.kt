// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.PeerStore
import io.github.davidldawes.pairline.core.deviceId
import io.github.davidldawes.pairline.core.generateIdentity
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.time.LocalTime
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Stands in for a second phone, so discovery can be checked with one real
 * phone on the same Wi-Fi (see CLAUDE.md). Skipped unless Gradle gets
 * `-PhostPeer=<dir>`; the directory keeps this stand-in's identity, pairing and
 * log (`log.txt`) between runs.
 *
 * - `-PhostPeerMode=pair`: pair using the invite in `<dir>/invite.txt`.
 * - `-PhostPeerMode=discover` (default): advertise, look for the phone, connect
 *   as the app would, send a text and log what arrives, for
 *   `-PhostPeerSeconds` (default 120). `-PhostPeerAddress` is the computer's
 *   address on the phone's network.
 */
class HostPeer {
    private val dir = System.getProperty("pairline.hostPeer")?.let(::File)
    private val log = dir?.let { File(it, "log.txt") }

    @Test
    fun run() = runBlocking {
        assumeTrue("a manual test; see the class comment", dir != null)
        dir!!.mkdirs()
        val identity = identity()
        val device = LocalDevice(PeerHello("Pairline test computer", "JVM", 1u)) {
            Identity(identity.publicKey.copyOf(), identity.privateKey.copyOf())
        }
        note("device ID ${deviceId(identity.publicKey).toHex()}")
        when (System.getProperty("pairline.hostPeerMode", "discover")) {
            "pair" -> pair(device)
            else -> discover(device, identity.publicKey)
        }
    }

    private suspend fun pair(device: LocalDevice) {
        val invite = File(dir, "invite.txt").readText().trim()
        val paired = joinPairing(invite, device, onCandidate = { note("check code ${it.checkCode}") }) { peer ->
            File(dir, "peer").writeText("${peer.peerStatic.toHex()}\n${peer.pairSecret.toHex()}\n${peer.displayName}\n")
        }
        note(if (paired) "paired" else "declined")
    }

    private suspend fun discover(device: LocalDevice, own: ByteArray) {
        val (keyHex, secretHex, name) = File(dir, "peer").readLines()
        val peerKey = keyHex.hexToBytes()
        val secret = secretHex.hexToBytes()
        val store = object : PeerStore {
            override fun pairSecret(peerStatic: ByteArray) = if (peerStatic.contentEquals(peerKey)) secret.copyOf() else null
        }
        val goFirst = lower(deviceId(own), deviceId(peerKey))
        note("peer $name; ${if (goFirst) "this computer" else "the phone"} has the lower ID and connects first")
        val seconds = (System.getProperty("pairline.hostPeerSeconds") ?: "120").toLong()
        val address = InetAddress.getByName(System.getProperty("pairline.hostPeerAddress")!!)
        withTimeoutOrNull(seconds * 1000) {
            withServer(47470) { server ->
                coroutineScope {
                    var connected = false
                    fun talk(connection: PeerConnection) = launch {
                        connected = true
                        note("connected (${if (connection.outgoing) "this computer" else "the phone"} opened it)")
                        try {
                            val now = System.currentTimeMillis()
                            connection.sendText(newMessageId(now), "hello from the test computer", now)
                            connection.run { event ->
                                when (event) {
                                    is PeerEvent.TextReceived -> note("text from the phone: ${event.body}")
                                    is PeerEvent.Delivered -> note("the phone stored ${event.messageIds.size} text(s)")
                                    is PeerEvent.File -> note("a file message (not handled here)")
                                }
                            }
                        } catch (e: IOException) {
                            note("connection ended: ${e.message}")
                        } finally {
                            connected = false
                        }
                    }
                    launch { SessionListener(device, store).run(server) { talk(it) } }

                    val tags = DiscoveryTags.build(own, listOf(PeerSecret(peerKey, secret.copyOf())), DiscoveryTags.window(System.currentTimeMillis()))
                    val jmdns = JmDNS.create(address, "pairline-test")
                    val resolved = Channel<ServiceInfo>(Channel.UNLIMITED)
                    try {
                        val serviceName = "pairline-" + ByteArray(4).also(SecureRandom()::nextBytes).toHex()
                        jmdns.registerService(ServiceInfo.create(TYPE, serviceName, server.localPort, 0, 0, tags.attributes()))
                        note("advertising $serviceName on $address:${server.localPort}")
                        jmdns.addServiceListener(TYPE, object : ServiceListener {
                            override fun serviceAdded(event: ServiceEvent) = jmdns.requestServiceInfo(event.type, event.name)
                            override fun serviceRemoved(event: ServiceEvent) = note("advert gone: ${event.name}")
                            override fun serviceResolved(event: ServiceEvent) {
                                resolved.trySend(event.info)
                            }
                        })
                        for (info in resolved) {
                            if (info.name == serviceName) continue
                            val attributes = info.propertyNames.toList().associateWith { info.getPropertyBytes(it) }
                            val match = tags.match(DiscoveryTags.parse(attributes))
                            val addresses = (info.inet4Addresses.toList() + info.inet6Addresses.toList()).map { it.hostAddress }
                            note("saw ${info.name} at $addresses port ${info.port}: ${if (match != null) "our phone" else "not ours"}")
                            // The first answer may carry only a link-local address.
                            val endpoints = info.inet4Addresses.map { Endpoint(it.hostAddress!!, info.port) }
                            if (match == null || connected || endpoints.isEmpty()) continue
                            launch {
                                if (!goFirst) delay(5_000)
                                if (connected) return@launch
                                try {
                                    talk(PeerConnection.open(endpoints, device, peerKey, secret.copyOf()))
                                } catch (e: IOException) {
                                    note("could not connect: ${e.message}")
                                }
                            }
                        }
                    } finally {
                        jmdns.unregisterAllServices()
                        jmdns.close()
                    }
                }
            }
        }
        note("stopped after $seconds s")
    }

    private fun identity(): Identity {
        val file = File(dir, "identity")
        if (!file.exists()) {
            val made = generateIdentity()
            file.writeText("${made.publicKey.toHex()}\n${made.privateKey.toHex()}\n")
        }
        val (pub, priv) = file.readLines()
        return Identity(pub.hexToBytes(), priv.hexToBytes())
    }

    private fun note(text: String) {
        val line = "${LocalTime.now().withNano(0)} $text"
        println(line)
        log!!.appendText(line + "\n")
    }

    private fun lower(a: ByteArray, b: ByteArray): Boolean {
        for (i in a.indices) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d < 0
        }
        return false
    }

    private fun String.hexToBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val TYPE = "_pairline._tcp.local."
    }
}
