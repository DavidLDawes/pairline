// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.PeerStore
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/** Accepts sessions from paired peers. */
class SessionListener(private val device: LocalDevice, private val peers: PeerStore) {
    /**
     * Accept until cancelled or [server] fails; closes [server] either way.
     * [onConnected] takes ownership of each connection and must not block.
     * Strangers and failed handshakes are dropped without a reply.
     */
    suspend fun run(server: ServerSocket, onConnected: (PeerConnection) -> Unit): Nothing = server.use {
        coroutineScope {
            // Handshakes run side by side so a silent stranger can't hold up a
            // paired phone; the cap bounds what strangers can tie up.
            val slots = Semaphore(MAX_HANDSHAKES)
            while (true) {
                slots.acquire()
                val connection = server.acceptFramed()
                launch {
                    try {
                        onConnected(PeerConnection.accept(connection, device, peers))
                    } catch (_: IOException) {
                    } catch (_: CoreException) {
                    } finally {
                        slots.release()
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private companion object {
        const val MAX_HANDSHAKES = 8
    }
}

internal suspend fun ServerSocket.acceptFramed(): FramedConnection {
    val socket = blockingIo(this) { accept() }
    socket.tcpNoDelay = true
    return FramedConnection(socket)
}

/**
 * Open a listener on [port], or on any free port if it is taken (or 0), and
 * close it when [block] ends.
 */
suspend fun <T> withServer(port: Int, block: suspend (ServerSocket) -> T): T = ServerSocket().use { server ->
    blockingIo(server) {
        try {
            server.bind(InetSocketAddress(port))
        } catch (_: BindException) {
            server.bind(InetSocketAddress(0))
        }
    }
    block(server)
}
