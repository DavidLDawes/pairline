// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import io.github.davidldawes.pairline.core.InternetException
import io.github.davidldawes.pairline.core.InternetNode
import io.github.davidldawes.pairline.core.InternetStream
import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** How long to look for the other phone, at the relays and directly. */
private const val CONNECT_TIMEOUT_MS = 15_000

/** Bytes to take from the internet at once: about one full frame, as for TCP. */
private const val READ_SIZE = 64 * 1024

/**
 * PROTOTYPE of phase 2 (docs/design.md, "Internet connectivity"): this phone's
 * presence on the internet, through iroh and n0's public relays, which see its
 * IP address. It uses whatever network Android does, mobile data included.
 * Until [close], phones that know [address] can connect. The same Noise
 * session as on the local network runs inside, and decides who gets in.
 */
class InternetHost private constructor(private val node: InternetNode) : Closeable {
    /** What the other phone needs to connect to this one. It stays the same. */
    val address: String = node.address()

    /** The relay server this phone can be reached through now, if any. */
    fun relay(): String? = node.relay()

    /** The next connection from anyone; cancelling it closes this. */
    internal suspend fun accept(): FramedConnection =
        FramedConnection(InternetLink(blockingIo(this) { orIoException { node.accept() } }))

    /** Connect to the phone with [address]. */
    internal suspend fun connect(address: String): FramedConnection {
        var stream: InternetStream? = null
        var done = false
        try {
            withContext(Dispatchers.IO) {
                stream = orIoException { node.connect(address, CONNECT_TIMEOUT_MS.toUInt()) }
            }
            return FramedConnection(InternetLink(stream!!)).also { done = true }
        } finally {
            // Cancelled just as it connected.
            if (!done) stream?.shutDown()
        }
    }

    /** Call with the DNS servers in use whenever the phone's network changes. */
    suspend fun networkChanged(nameServers: List<String>) = withContext(Dispatchers.IO) { node.networkChanged(nameServers) }

    /** Ends every connection made with it. Returns at once; telling the other phones takes a moment. */
    override fun close() {
        thread(name = "pairline-net-close") { node.shutDown() }
    }

    companion object {
        /** Go online. Returns before a relay is found; see [relay]. */
        suspend fun start(device: LocalDevice, nameServers: List<String>): InternetHost =
            device.withIdentity { identity -> InternetHost(orIoException { InternetNode.start(identity, nameServers) }) }
    }
}

/** A stream inside a connection that iroh made. */
private class InternetLink(private val stream: InternetStream) : Link {
    // They change as the connection moves between routes.
    override val localAddress: String? get() = null
    override val remoteAddress: String? get() = null
    override val route: String get() = stream.route()

    override fun read(): ByteArray? = orIoException { stream.read(READ_SIZE.toUInt()) }

    override fun write(bytes: ByteArray) = orIoException { stream.write(bytes) }

    override fun shutdownOutput() = orIoException { stream.finish() }

    override fun close() = stream.shutDown()
}

private inline fun <T> orIoException(block: () -> T): T = try {
    block()
} catch (e: InternetException.Failed) {
    // Its message would start with the field's name.
    throw IOException(e.detail, e)
}

/**
 * The DNS servers of the network Android uses by default, now and whenever
 * that network changes: iroh can't see either from native code.
 */
fun nameServers(context: Context): Flow<List<String>> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            trySend(properties.dnsServers.mapNotNull { it.hostAddress })
        }
    }
    manager.registerDefaultNetworkCallback(callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.conflate()
