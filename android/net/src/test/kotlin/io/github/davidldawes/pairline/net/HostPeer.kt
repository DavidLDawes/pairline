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
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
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
 * - `-PhostPeerMode=connect`: the same without discovery. `-PhostPeerAddress`
 *   is the phone's `address:port`; it reconnects when the connection ends.
 *
 * - `-PhostPeerMode=internet`: the same over the internet (prototype).
 *   `-PhostPeerAddress` is the phone's internet address, from This phone;
 *   without it, this waits for the phone to connect to the address it logs.
 *
 * Once connected it takes every file offered, into `<dir>/files`, and logs how
 * fast each went. To make it send something, write lines to `<dir>/send.txt`,
 * which it reads and deletes: `text <words>` or `file <path>`. A file is offered
 * again on the next connection until the phone has it.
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
            "connect" -> {
                val (host, port) = address.split(":")
                connect { key, secret -> PeerConnection.open(Endpoint(host, port.toInt()), device, key, secret, ::nextSession) }
            }
            "internet" -> InternetHost.start(device, emptyList()).use { internet ->
                note("this computer's internet address is ${internet.address}")
                while (internet.relay() == null) delay(200)
                note("relay ${internet.relay()}")
                if (System.getProperty("pairline.hostPeerAddress") == null) {
                    listen(device, internet)
                } else {
                    connect { key, secret -> PeerConnection.open(internet, address, device, key, secret, ::nextSession) }
                }
            }
            else -> discover(device, identity.publicKey)
        }
    }

    private suspend fun pair(device: LocalDevice) {
        val invite = File(dir, "invite.txt").readText().trim()
        val started = System.nanoTime()
        val paired = joinPairing(invite, device, confirm = { note("check code ${it.checkCode} after ${since(started)} ms"); true }) { peer ->
            File(dir, "peer").writeText("${peer.peerStatic.toHex()}\n${peer.pairSecret.toHex()}\n${peer.displayName}\n")
            File(dir, "sessions").delete()
        }
        note(if (paired) "paired" else "declined")
    }

    /** The number for the next session with the phone, kept in a file between runs. */
    private fun nextSession(): Long {
        val file = File(dir, "sessions")
        val next = (if (file.exists()) file.readText().trim().toLong() else 0) + 1
        file.writeText("$next\n")
        return next
    }

    /** Greet the phone and log what arrives until the connection ends. */
    private suspend fun talk(connection: PeerConnection) = coroutineScope {
        note("connected (${if (connection.outgoing) "this computer" else "the phone"} opened it)")
        val files = Files(connection, CoroutineScope(coroutineContext + Job()))
        val orders = launch { obey(connection, files) }
        val routes = launch {
            var last: String? = null
            while (true) {
                connection.route?.takeIf { it != last }?.let { note("route: $it").also { _ -> last = it } }
                delay(200)
            }
        }
        try {
            val now = System.currentTimeMillis()
            connection.sendText(newMessageId(now), "hello from the test computer", now)
            outgoing.values.forEach { files.offer(it) }
            connection.run { event ->
                when (event) {
                    is PeerEvent.TextReceived -> note("text from the phone: ${event.body}")
                    is PeerEvent.Delivered -> {
                        note("the phone stored ${event.messageIds.size} message(s)")
                        files.delivered(event.messageIds)
                    }
                    is PeerEvent.File -> files.exchange.handle(event)
                    is PeerEvent.Preferences -> note("the phone ${if (event.refusesFiles) "refuses" else "takes"} files")
                }
            }
        } catch (e: IOException) {
            note("connection ended: ${e.message}")
        } finally {
            orders.cancel()
            routes.cancel()
            files.stop()
        }
    }

    /** Send what `<dir>/send.txt` asks for, as it appears. */
    private suspend fun obey(connection: PeerConnection, files: Files) {
        val commands = File(dir, "send.txt")
        while (true) {
            delay(500)
            // Renamed first, so a line isn't read half written or twice.
            val taken = File(dir, "send.taken")
            if (!commands.exists() || !commands.renameTo(taken)) continue
            for (line in taken.readLines()) {
                val (verb, rest) = line.split(' ', limit = 2).takeIf { it.size == 2 } ?: continue
                val now = System.currentTimeMillis()
                val id = newMessageId(now)
                when (verb) {
                    "text" -> connection.sendText(id, rest, now)
                    "file" -> {
                        val name = File(rest).name
                        val (size, hash) = File(rest).inputStream().use { spool.import(it, id, name) }
                        val offer = FileOffer(id, name, size, "application/octet-stream", hash, now)
                        outgoing[id.toHex()] = offer
                        files.offer(offer)
                    }
                }
            }
            taken.delete()
        }
    }

    /** Files the phone doesn't have yet, by hex ID. */
    private val outgoing = ConcurrentHashMap<String, FileOffer>()
    private val spool by lazy { FileSpool(File(dir, "files")) }
    private val incoming = ConcurrentHashMap<String, StoredIncoming>()

    private inner class Files(connection: PeerConnection, private val scope: CoroutineScope) : FileLedger {
        /** When each file started moving here, and from which byte. */
        private val starts = ConcurrentHashMap<String, Pair<Long, Long>>()
        private val last = ConcurrentHashMap<String, Long>()
        val exchange = FileExchange(connection, spool, this, scope) { id, bytes ->
            if (bytes != null) {
                starts.putIfAbsent(id, System.nanoTime() to bytes)
                last[id] = bytes
            }
        }

        suspend fun offer(file: FileOffer) {
            note("offering ${file.name}, ${file.size} bytes")
            exchange.offer(file)
        }

        fun delivered(ids: List<ByteArray>) {
            for (id in ids) {
                val file = outgoing.remove(id.toHex()) ?: continue
                note("the phone has ${file.name}: ${speed(id)}")
                last.remove(id.toHex())
            }
        }

        fun stop() {
            last.forEach { (id, bytes) -> note("file ${id.take(8)} was at $bytes bytes") }
            exchange.stopped()
            scope.cancel()
        }

        private fun speed(id: ByteArray): String {
            val (from, first) = starts[id.toHex()] ?: return "nothing moved"
            val ms = since(from).coerceAtLeast(1)
            val bytes = last.getValue(id.toHex()) - first
            return "$bytes bytes in $ms ms (${"%.1f".format(bytes / 1048.576 / ms)} MiB/s)"
        }

        override suspend fun offered(peer: ByteArray, offer: FileOffer): StoredIncoming {
            note("the phone offers a file of ${offer.size} bytes")
            return incoming.getOrPut(offer.id.toHex()) { StoredIncoming(offer.name, offer.size, offer.hash, OfferStatus.ACCEPTED) }
        }

        override suspend fun arrived(peer: ByteArray, id: ByteArray) {
            incoming.computeIfPresent(id.toHex()) { _, s -> StoredIncoming(s.name, s.size, s.hash, OfferStatus.COMPLETE) }
            note("file ${id.toHex().take(8)} is here, hash checked: ${speed(id)}")
            last.remove(id.toHex())
        }

        override suspend fun failed(peer: ByteArray, id: ByteArray, outgoing: Boolean, reason: String) {
            if (outgoing) this@HostPeer.outgoing.remove(id.toHex())
            note("file ${id.toHex().take(8)} failed: $reason")
        }

        override suspend fun outgoing(peer: ByteArray, id: ByteArray) = this@HostPeer.outgoing[id.toHex()]

        override suspend fun withdrawn(peer: ByteArray, id: ByteArray) {
            incoming.computeIfPresent(id.toHex()) { _, s -> StoredIncoming(s.name, s.size, s.hash, OfferStatus.DELETED) }
        }
    }

    private val address get() = System.getProperty("pairline.hostPeerAddress")!!

    private suspend fun connect(open: suspend (key: ByteArray, secret: ByteArray) -> PeerConnection) {
        val (keyHex, secretHex) = File(dir, "peer").readLines()
        withTimeoutOrNull(seconds * 1000) {
            while (true) {
                val started = System.nanoTime()
                try {
                    val connection = open(keyHex.hexToBytes(), secretHex.hexToBytes())
                    note("handshake done after ${since(started)} ms")
                    talk(connection)
                } catch (e: IOException) {
                    note("could not connect: ${e.message}")
                }
                delay(3_000)
            }
        }
        note("stopped after $seconds s")
    }

    /** Wait for the phone to connect over the internet, again and again. */
    private suspend fun listen(device: LocalDevice, internet: InternetHost) {
        val (keyHex, secretHex) = File(dir, "peer").readLines()
        withTimeoutOrNull(seconds * 1000) {
            coroutineScope {
                SessionListener(device, OnePeer(keyHex.hexToBytes(), secretHex.hexToBytes())).run(internet) { launch { talk(it) } }
            }
        }
        note("stopped after $seconds s")
    }

    private class OnePeer(private val key: ByteArray, private val secret: ByteArray) : PeerStore {
        override fun pairSecret(peerStatic: ByteArray) = if (peerStatic.contentEquals(key)) secret.copyOf() else null

        // Only for this run: the phone's numbers go on rising, so that is enough to talk to it.
        private var last = 0L

        @Synchronized
        override fun isNewSession(peerStatic: ByteArray, number: Long) = (number > last).also { if (it) last = number }
    }

    private val seconds get() = (System.getProperty("pairline.hostPeerSeconds") ?: "120").toLong()

    private fun since(nanos: Long) = (System.nanoTime() - nanos) / 1_000_000

    private suspend fun discover(device: LocalDevice, own: ByteArray) {
        val (keyHex, secretHex, name) = File(dir, "peer").readLines()
        val peerKey = keyHex.hexToBytes()
        val secret = secretHex.hexToBytes()
        val store = OnePeer(peerKey, secret)
        val goFirst = lower(deviceId(own), deviceId(peerKey))
        note("peer $name; ${if (goFirst) "this computer" else "the phone"} has the lower ID and connects first")
        val local = InetAddress.getByName(address)
        withTimeoutOrNull(seconds * 1000) {
            withServer(47470) { server ->
                coroutineScope {
                    var connected = false
                    fun talk(connection: PeerConnection) = launch {
                        connected = true
                        try {
                            this@HostPeer.talk(connection)
                        } finally {
                            connected = false
                        }
                    }
                    launch { SessionListener(device, store).run(server) { talk(it) } }

                    val tags = DiscoveryTags.build(own, listOf(PeerSecret(peerKey, secret.copyOf())), DiscoveryTags.window(System.currentTimeMillis()))
                    val jmdns = JmDNS.create(local, "pairline-test")
                    val resolved = Channel<ServiceInfo>(Channel.UNLIMITED)
                    try {
                        val serviceName = "pairline-" + ByteArray(4).also(SecureRandom()::nextBytes).toHex()
                        jmdns.registerService(ServiceInfo.create(TYPE, serviceName, server.localPort, 0, 0, tags.attributes()))
                        note("advertising $serviceName on $local:${server.localPort}")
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
                                    talk(PeerConnection.open(endpoints, device, peerKey, secret.copyOf(), ::nextSession))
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
