// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.Incoming
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.SecureSession
import io.github.davidldawes.pairline.core.acceptSession
import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.PeerStore
import io.github.davidldawes.pairline.core.SessionInitiator
import java.io.Closeable
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long either side may take over a whole handshake. */
internal const val HANDSHAKE_TIMEOUT_MS = 10_000L

/** Ping this often, and give up after this many pings with nothing heard, or one message stuck as long. */
private const val KEEP_ALIVE_MS = 30_000L
private const val KEEP_ALIVE_MISSES = 3

/** How long to try to tell the other phone why before closing anyway. */
private const val GOODBYE_TIMEOUT_MS = 1_000L

/**
 * The other phone ended the session on purpose: [reason] is a `Close` reason
 * such as [PeerConnection.DISCONNECTED], or [PeerConnection.UNPAIRED] when it
 * deleted the pairing.
 */
class ClosedByPeer(val reason: String) : IOException("closed by the other phone ($reason)")

/** What a live connection reports. IDs are the 16-byte message IDs. */
sealed interface PeerEvent {
    class TextReceived(val messageId: ByteArray, val body: String, val sentAtMs: Long) : PeerEvent {
        /**
         * Set to false if it couldn't be stored: it is then not acknowledged,
         * and the peer sends it again on the next connection.
         */
        var stored = true
    }
    class Delivered(val messageIds: List<ByteArray>) : PeerEvent

    /** What the peer's user has chosen for this phone: with [refusesFiles], every file is turned down. */
    class Preferences(val refusesFiles: Boolean) : PeerEvent

    /** A file message, for [FileExchange.handle]. */
    class File internal constructor(internal val message: Incoming) : PeerEvent
}

/**
 * A live, authenticated session with a paired peer. Both [open] and [accept]
 * return only once the peer has proved it is really there, so holding one of
 * these means "connected" (see the replay rule in docs/protocol.md).
 */
class PeerConnection private constructor(
    private val connection: FramedConnection,
    private val session: SecureSession,
    private var first: Incoming?,
    /** This phone opened the connection, rather than the peer. */
    val outgoing: Boolean,
) : Closeable {
    val peerStatic: ByteArray = session.peerStatic()
    val peerHello: PeerHello = session.peerHello()

    /** The IP addresses at each end, to tell which network it uses. */
    val localAddress: String? get() = connection.localAddress
    val remoteAddress: String? get() = connection.remoteAddress

    /** How packets travel now, if this goes over the internet; null on the local network. */
    val route: String? get() = connection.route

    // Noise numbers its messages, so sealing and writing must happen together.
    private val sending = Mutex()

    // Held while the preferences are looked up and sent.
    private val preferences = Mutex()

    // Keep-alive intervals since the peer was last heard from, and messages written.
    private val quiet = AtomicInteger()
    private val sent = AtomicLong()

    // Held by run, so that sayAndClose reads only when nothing else does;
    // ended completes when run does.
    private val reading = Mutex()
    private val ended = CompletableDeferred<Unit>()

    /**
     * Read messages until the connection ends, which is always by exception:
     * [IOException] when it closes or the peer goes silent, [CoreException] on
     * a bad message. Call it once. A text is acknowledged only after [onEvent]
     * returns.
     */
    suspend fun run(keepAliveMs: Long = KEEP_ALIVE_MS, onEvent: suspend (PeerEvent) -> Unit): Nothing =
        reading.withLock {
            try {
                coroutineScope {
                    launch { ping(keepAliveMs) }
                    launch { watch(keepAliveMs) }
                    first?.let { handle(it, onEvent) }
                    first = null
                    while (true) {
                        val message = openMessage(session, connection.receive())
                        quiet.set(0)
                        handle(message, onEvent)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
            } finally {
                ended.complete(Unit)
            }
        }

    private suspend fun ping(intervalMs: Long) {
        while (true) {
            delay(intervalMs)
            send { it.sealPing(0u) }
        }
    }

    /**
     * A phone that dies or leaves the network may never close its connection,
     * so silence is the only sign. Failing here ends [run], which closes the
     * socket. This never sends: once the buffers are full a send blocks until
     * then, and a ping behind it would too.
     */
    private suspend fun watch(intervalMs: Long) {
        var lastSent = -1L
        var stuck = 0
        while (true) {
            delay(intervalMs)
            if (quiet.getAndIncrement() >= KEEP_ALIVE_MISSES) throw IOException("the other phone went silent")
            // It may also talk but never read, which blocks sending for good.
            val now = sent.get()
            stuck = if (sending.isLocked && now == lastSent) stuck + 1 else 0
            lastSent = now
            if (stuck > KEEP_ALIVE_MISSES) throw IOException("the other phone stopped reading")
        }
    }

    /**
     * Send a text of at most [MAX_TEXT_BYTES]. A later [PeerEvent.Delivered]
     * names its ID (see [newMessageId]). Until then, send it again with the same
     * ID on the next connection: the other phone stores it once.
     */
    suspend fun sendText(messageId: ByteArray, body: String, sentAtMs: Long) =
        send { it.sealText(messageId, body, sentAtMs) }

    /**
     * Tell the peer what this phone's user has chosen for it: at the start, and
     * on every change. [refusesFiles] looks it up, one call at a time, so that
     * what is sent last is always the latest.
     */
    suspend fun sendPreferences(refusesFiles: suspend () -> Boolean) = preferences.withLock {
        val refuses = refusesFiles()
        send { it.sealPreferences(refuses) }
    }

    private suspend fun handle(message: Incoming, onEvent: suspend (PeerEvent) -> Unit) {
        when (message) {
            is Incoming.Text -> {
                val text = PeerEvent.TextReceived(message.messageId, message.body, message.sentAtMs)
                onEvent(text)
                if (text.stored) send { it.sealAck(listOf(message.messageId)) }
            }
            is Incoming.Ack -> onEvent(PeerEvent.Delivered(message.messageIds))
            is Incoming.Preferences -> onEvent(PeerEvent.Preferences(message.refusesFiles))
            is Incoming.Ping -> send { it.sealPong(message.nonce) }
            // The other phone is waiting for this end to close (see sayAndClose).
            is Incoming.Close -> {
                close()
                throw ClosedByPeer(message.reason)
            }
            Incoming.Unpair -> {
                close()
                throw ClosedByPeer(UNPAIRED)
            }
            is Incoming.FileOffer, is Incoming.FileAccept, is Incoming.FileReject,
            is Incoming.FileChunk, is Incoming.FileDone,
            -> onEvent(PeerEvent.File(message))
            is Incoming.Pong, Incoming.Rekey, Incoming.Other -> Unit
        }
    }

    internal suspend fun send(seal: (SecureSession) -> ByteArray) = sending.withLock { sendLocked(seal) }

    private suspend fun sendLocked(seal: (SecureSession) -> ByteArray) {
        if (session.shouldRekey()) connection.send(session.sealRekey())
        connection.send(withContext(Dispatchers.Default) { seal(session) })
        sent.incrementAndGet()
    }

    override fun close() = connection.close()

    /** Close, telling the other phone why: a reason of at most 255 UTF-8 bytes, such as [DISCONNECTED]. */
    suspend fun leave(reason: String) = sayAndClose { it.sealClose(reason) }

    /** Tell the other phone this one deleted the pairing, then close. */
    suspend fun unpair() = sayAndClose { it.sealUnpair() }

    /**
     * Send a last message, stop sending, and wait for the other phone to close
     * before closing: closing at once could reset the connection and lose that
     * message (see [FramedConnection.drain]). Closing matters more than being
     * heard: a dead or busy connection still closes, soon.
     */
    private suspend fun sayAndClose(seal: (SecureSession) -> ByteArray) {
        try {
            withTimeoutOrNull(GOODBYE_TIMEOUT_MS) {
                sending.withLock {
                    sendLocked(seal)
                    connection.shutdownOutput()
                }
                // Whoever is reading sees the other phone close: run, if it is
                // going, or else this.
                if (reading.tryLock()) {
                    try {
                        connection.drain()
                    } finally {
                        reading.unlock()
                    }
                } else {
                    ended.await()
                }
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    companion object {
        /**
         * `Close` reason: this phone's user disconnected. It won't reconnect, and
         * refuses connections, until it stops seeing the other phone or its user
         * connects.
         */
        const val DISCONNECTED = "disconnected"

        /** [ClosedByPeer.reason] when the other phone sent `Unpair`; never sent as a `Close` reason. */
        const val UNPAIRED = "unpaired"

        /** Message 1 without its Hello: Noise's 96 bytes, an ML-KEM-1024 public key, the session number and its proof. */
        private const val MIN_FIRST_MESSAGE = 96 + 1568 + 8 + 32

        /** A refused session closes at a multiple of this after its first message. */
        internal const val REFUSAL_MS = 500L

        /** Longest text in UTF-8, leaving room for the envelope in one Noise message. */
        const val MAX_TEXT_BYTES = 60 * 1024

        /**
         * Connect to a paired peer, trying [endpoints] in order. Whatever
         * goes wrong at one, the next is still tried: anyone on the network
         * could be answering there. Throws the last failure if none works.
         *
         * [nextNumber] gives each attempt its session number, higher than any
         * before with this peer and already stored: the other phone ignores
         * one it has seen.
         */
        suspend fun open(
            endpoints: List<Endpoint>,
            device: LocalDevice,
            peerStatic: ByteArray,
            pairSecret: ByteArray,
            nextNumber: suspend () -> Long,
            binder: SocketBinder = SocketBinder.ANY,
        ): PeerConnection {
            require(endpoints.isNotEmpty()) { "no address to try" }
            var failure: Exception? = null
            for (endpoint in endpoints) {
                try {
                    return open(endpoint, device, peerStatic, pairSecret, nextNumber, binder)
                } catch (e: IOException) {
                    failure = e
                } catch (e: CoreException) {
                    failure = e
                }
            }
            throw failure!!
        }

        /** Connect to a paired peer at a known address. */
        suspend fun open(
            endpoint: Endpoint,
            device: LocalDevice,
            peerStatic: ByteArray,
            pairSecret: ByteArray,
            nextNumber: suspend () -> Long,
            binder: SocketBinder = SocketBinder.ANY,
        ): PeerConnection =
            open(FramedConnection.connect(endpoint, binder = binder), device, peerStatic, pairSecret, nextNumber)

        /** Connect over the internet to the paired peer whose [InternetHost.address] is [address]. */
        suspend fun open(
            internet: InternetHost,
            address: String,
            device: LocalDevice,
            peerStatic: ByteArray,
            pairSecret: ByteArray,
            nextNumber: suspend () -> Long,
        ): PeerConnection = open(internet.connect(address), device, peerStatic, pairSecret, nextNumber)

        private suspend fun open(
            connection: FramedConnection,
            device: LocalDevice,
            peerStatic: ByteArray,
            pairSecret: ByteArray,
            nextNumber: suspend () -> Long,
        ): PeerConnection = handshake(connection) {
            val number = nextNumber()
            device.withIdentity { SessionInitiator(it, peerStatic, pairSecret, number, device.hello) }.use { initiator ->
                connection.send(initiator.firstMessage())
                val session = initiator.readReply(connection.receive())
                // The responder treats us as connected only once a
                // transport message arrives, so send one straight away.
                connection.send(session.sealPing(0u))
                PeerConnection(connection, session, first = null, outgoing = true)
            }
        }

        /**
         * Answer an incoming connection. A repeated message 1 gets no answer,
         * but one that was held back could still come from anyone, so this
         * waits for the first valid transport message before returning.
         *
         * How far a refused message 1 got depends on whether it was meant for
         * this phone, so refusals wait until the time no longer shows it.
         */
        internal suspend fun accept(
            connection: FramedConnection,
            device: LocalDevice,
            peers: PeerStore,
        ): PeerConnection = handshake(connection) {
            val hello = connection.receive()
            // Decided before the Keystore is asked for the identity.
            if (hello.size < MIN_FIRST_MESSAGE) throw IOException("not a session")
            val start = System.nanoTime()
            val accepted = try {
                device.withIdentity { acceptSession(it, hello, device.hello, peers) }
            } catch (e: Exception) {
                waitToRefuse(start)
                throw e
            }
            connection.send(accepted.reply)
            val first = openMessage(accepted.session, connection.receive())
            PeerConnection(connection, accepted.session, first, outgoing = false)
        }

        /** Wait for the next multiple of [REFUSAL_MS] after [start], a [System.nanoTime]. */
        private suspend fun waitToRefuse(start: Long) = withContext(Dispatchers.Default) {
            val step = REFUSAL_MS * 1_000_000
            val due = start + ((System.nanoTime() - start) / step + 1) * step
            // This counts whole milliseconds from now, and so would still show
            // a smaller difference: wait for the last one exactly.
            delay((due - System.nanoTime()) / 1_000_000 - 1)
            while (true) {
                val left = due - System.nanoTime()
                if (left <= 0) break
                LockSupport.parkNanos(left)
            }
        }

        private suspend fun openMessage(session: SecureSession, ciphertext: ByteArray): Incoming =
            withContext(Dispatchers.Default) { session.open(ciphertext) }
    }
}

/** Run a handshake step under the deadline; any failure closes the connection. */
internal suspend fun <T : Any> handshake(
    connection: FramedConnection,
    timeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
    block: suspend () -> T,
): T {
    var done = false
    try {
        val result = withTimeoutOrNull(timeoutMs) { block() } ?: throw IOException("the other phone did not answer")
        done = true
        return result
    } finally {
        if (!done) connection.close()
    }
}

private val random = SecureRandom()

/** An ID for a new text, a UUIDv7 (RFC 9562): 48-bit millisecond timestamp, then random bits. */
fun newMessageId(nowMs: Long): ByteArray {
    val id = ByteArray(16).also(random::nextBytes)
    for (i in 0 until 6) id[i] = (nowMs ushr (40 - 8 * i)).toByte()
    id[6] = ((id[6].toInt() and 0x0f) or 0x70).toByte()
    id[8] = ((id[8].toInt() and 0x3f) or 0x80).toByte()
    return id
}
