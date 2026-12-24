// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import java.io.Closeable
import java.net.Socket

/**
 * A reliable stream of bytes each way, which [FramedConnection] runs over.
 * Calls block; closing it from another thread makes them fail with
 * [java.io.IOException].
 */
internal interface Link : Closeable {
    /** The IP addresses at each end, if it has fixed ones. */
    val localAddress: String?
    val remoteAddress: String?

    /** How packets travel now, on the internet; null on the local network. */
    val route: String?

    /** The next bytes, at least one; null once the peer has shut down its output. */
    fun read(): ByteArray?

    fun write(bytes: ByteArray)

    /** Stop writing: the peer reads everything written so far, then the end. */
    fun shutdownOutput()
}

/** TCP, on the local network. */
internal class TcpLink(private val socket: Socket) : Link {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    // About one full frame per read: each read ends in a call into the Rust decoder.
    private val buffer = ByteArray(64 * 1024)

    override val localAddress: String? get() = socket.localAddress?.hostAddress
    override val remoteAddress: String? get() = socket.inetAddress?.hostAddress
    override val route: String? get() = null

    override fun read(): ByteArray? {
        val n = input.read(buffer)
        return if (n < 0) null else buffer.copyOf(n)
    }

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    override fun shutdownOutput() = socket.shutdownOutput()

    override fun close() = socket.close()
}
