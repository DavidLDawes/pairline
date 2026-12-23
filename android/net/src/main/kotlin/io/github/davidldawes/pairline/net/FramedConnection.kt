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
 * A TCP connection carrying length-prefixed frames (see docs/protocol.md).
 *
 * Bytes are framed and reassembled by the Rust core; this class only moves
 * them. One coroutine should own [receive]; [send] is safe from any one other
 * coroutine at a time. Cancelling either one closes the connection, because
 * that is the only way to interrupt blocking socket I/O.
 */
class FramedConnection(private val socket: Socket) : Closeable {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val decoder = FrameDecoder()

    /** The IP addresses at each end. */
    val localAddress: String? get() = socket.localAddress?.hostAddress
    val remoteAddress: String? get() = socket.inetAddress?.hostAddress

    // About one full frame per read: each read is a call into the Rust decoder.
    private val buffer = ByteArray(64 * 1024)

    suspend fun send(payload: ByteArray) {
        blockingIo(socket) {
            output.write(encodeFrame(payload))
            output.flush()
        }
    }

    /** Next frame payload; throws [IOException] when the peer closes. */
    suspend fun receive(): ByteArray = blockingIo(socket) {
        var frame = decoder.nextFrame()
        while (frame == null) {
            val n = input.read(buffer)
            if (n < 0) throw IOException("connection closed")
            decoder.push(buffer.copyOf(n))
            frame = decoder.nextFrame()
        }
        frame
    }

    /**
     * Stop sending: the peer reads everything sent so far, then the end of
     * the stream. Receiving goes on.
     */
    suspend fun shutdownOutput() = blockingIo(socket) { socket.shutdownOutput() }

    /**
     * Read and discard until the peer closes. Only while nothing else reads:
     * closing with unread data makes TCP reset the connection instead of
     * ending it, and a reset can make the peer drop what it hasn't read yet.
     */
    suspend fun drain() = blockingIo(socket) {
        val scratch = ByteArray(4096)
        while (input.read(scratch) >= 0) Unit
    }

    /** Safe to call from any thread, any number of times. */
    override fun close() {
        // The decoder is left to its cleaner: a reader may still be using it.
        socket.close()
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
                return FramedConnection(socket)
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
