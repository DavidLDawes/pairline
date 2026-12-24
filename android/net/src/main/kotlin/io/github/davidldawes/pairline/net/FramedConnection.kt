// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.FrameDecoder
import io.github.davidldawes.pairline.core.encodeFrame
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * A connection carrying length-prefixed frames (see docs/protocol.md).
 *
 * Bytes are framed and reassembled by the Rust core; this class only moves
 * them. One coroutine should own [receive]; [send] is safe from any one other
 * coroutine at a time. Cancelling either one closes the connection, because
 * that is the only way to interrupt blocking socket I/O.
 */
class FramedConnection internal constructor(private val link: Link) : Closeable {
    private val decoder = FrameDecoder()

    /** The IP addresses at each end. */
    val localAddress: String? get() = link.localAddress
    val remoteAddress: String? get() = link.remoteAddress

    /** How packets travel now, on the internet; null on the local network. */
    val route: String? get() = link.route

    suspend fun send(payload: ByteArray) {
        blockingIo(link) { link.write(encodeFrame(payload)) }
    }

    /** Next frame payload; throws [IOException] when the peer closes. */
    suspend fun receive(): ByteArray = blockingIo(link) {
        var frame = decoder.nextFrame()
        while (frame == null) {
            decoder.push(link.read() ?: throw IOException("connection closed"))
            frame = decoder.nextFrame()
        }
        frame
    }

    /**
     * Stop sending: the peer reads everything sent so far, then the end of
     * the stream. Receiving goes on.
     */
    suspend fun shutdownOutput() = blockingIo(link) { link.shutdownOutput() }

    /**
     * Read and discard until the peer closes. Only while nothing else reads:
     * closing with unread data makes TCP reset the connection instead of
     * ending it, and a reset can make the peer drop what it hasn't read yet.
     */
    suspend fun drain() = blockingIo(link) {
        while (link.read() != null) Unit
    }

    /** Safe to call from any thread, any number of times. */
    override fun close() {
        // The decoder is left to its cleaner: a reader may still be using it.
        link.close()
    }

    companion object {
        /** Connect to a peer, e.g. an address from an invite, over the network [binder] picks. */
        suspend fun connect(
            endpoint: Endpoint,
            timeoutMs: Int = 5_000,
            binder: SocketBinder = SocketBinder.ANY,
        ): FramedConnection {
            val socket = Socket()
            try {
                blockingIo(socket) {
                    binder.bind(socket, endpoint)
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
                }
                return FramedConnection(TcpLink(socket))
            } catch (e: IOException) {
                socket.close()
                throw e
            }
        }
    }
}

/**
 * Run blocking socket I/O off the caller's thread. If the caller is cancelled,
 * [resource] is closed, which makes [block] fail instead of blocking on.
 */
internal suspend fun <T> blockingIo(resource: Closeable, block: () -> T): T = coroutineScope {
    // Failures come back as values: once cancelled, the error that closing
    // causes must not replace the cancellation.
    val work = async(Dispatchers.IO) { runCatching(block) }
    val result = try {
        work.await()
    } catch (e: CancellationException) {
        resource.close()
        throw e
    }
    result.getOrThrow()
}
