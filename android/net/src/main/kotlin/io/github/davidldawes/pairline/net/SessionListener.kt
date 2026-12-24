// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import android.util.Log
import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.PeerStore
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/** Accepts sessions from paired peers. */
class SessionListener(
    private val device: LocalDevice,
    private val peers: PeerStore,
    private val filter: SocketFilter = SocketFilter.ANY,
) {
    /**
     * Accept until cancelled or [server] fails; closes [server] either way.
     * [onConnected] takes ownership of each connection and must not block.
     * Strangers and failed handshakes are dropped without a reply.
     */
    suspend fun run(server: ServerSocket, onConnected: (PeerConnection) -> Unit): Nothing =
        server.use { serve({ server.acceptFramed(filter) }, onConnected) }

    /** The same for connections over the internet. */
    suspend fun run(internet: InternetHost, onConnected: (PeerConnection) -> Unit): Nothing =
        internet.use { serve(internet::accept, onConnected) }

    private suspend fun serve(accept: suspend () -> FramedConnection, onConnected: (PeerConnection) -> Unit): Nothing =
        coroutineScope {
            // Handshakes run side by side so a silent stranger can't hold up a
            // paired phone; the cap bounds what strangers can tie up.
            val slots = Semaphore(MAX_HANDSHAKES)
            while (true) {
                slots.acquire()
                val connection = accept()
                launch {
                    try {
                        onConnected(PeerConnection.accept(connection, device, peers))
                    } catch (_: IOException) {
                    } catch (_: CoreException) {
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Unexpected, but one handshake must never end the listener.
                        Log.w(TAG, "a handshake failed: ${e.javaClass.name}")
                    } finally {
                        slots.release()
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private companion object {
        const val MAX_HANDSHAKES = 8
        const val TAG = "SessionListener"
    }
}

/**
 * The next connection that [filter] allows. A listener is open on every
 * network the phone has, so others are closed unread.
 */
internal suspend fun ServerSocket.acceptFramed(filter: SocketFilter = SocketFilter.ANY): FramedConnection {
    val socket = blockingIo(this) {
        var next = accept()
        while (!filter.allows(next.localAddress)) {
            next.close()
            next = accept()
        }
        next
    }
    socket.tcpNoDelay = true
    return FramedConnection(TcpLink(socket))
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
