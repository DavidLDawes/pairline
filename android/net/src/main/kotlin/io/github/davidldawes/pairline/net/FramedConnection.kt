// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.FrameDecoder
import io.github.davidldawes.pairline.core.encodeFrame
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A TCP connection carrying length-prefixed frames (see docs/protocol.md).
 *
 * Bytes are framed and reassembled by the Rust core; this class only moves
 * them. One coroutine should own [receive]; [send] is safe from any one other
 * coroutine at a time.
 */
class FramedConnection(private val socket: Socket) : Closeable {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val decoder = FrameDecoder()
    private val buffer = ByteArray(16 * 1024)

    suspend fun send(payload: ByteArray) = withContext(Dispatchers.IO) {
        output.write(encodeFrame(payload))
        output.flush()
    }

    /** Next frame payload; throws [IOException] when the peer closes. */
    suspend fun receive(): ByteArray = withContext(Dispatchers.IO) {
        while (true) {
            decoder.nextFrame()?.let { return@withContext it }
            val n = input.read(buffer)
            if (n < 0) throw IOException("connection closed")
            decoder.push(buffer.copyOf(n))
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    override fun close() {
        decoder.close()
        socket.close()
    }

    companion object {
        /** Connect to a peer, e.g. an address from a scanned invite. */
        suspend fun connect(host: String, port: Int, timeoutMs: Int = 5_000): FramedConnection =
            withContext(Dispatchers.IO) {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                FramedConnection(socket)
            }
    }
}
