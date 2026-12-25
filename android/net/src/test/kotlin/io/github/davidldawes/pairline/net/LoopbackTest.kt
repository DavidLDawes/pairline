// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.CoreException
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.PeerStore
import io.github.davidldawes.pairline.core.SessionInitiator
import io.github.davidldawes.pairline.core.WifiHotspot
import io.github.davidldawes.pairline.core.WifiSecurity
import io.github.davidldawes.pairline.core.generateIdentity
import io.github.davidldawes.pairline.core.identityFromPrivateKey
import io.github.davidldawes.pairline.core.parseInvite
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Two phones over real localhost sockets and the real Rust core. */
class LoopbackTest {
    private class Phone(name: String) : PeerStore {
        private val identity = generateIdentity()
        private val secrets = ConcurrentHashMap<String, ByteArray>()
        private val lastOut = ConcurrentHashMap<String, Long>()
        private val lastIn = ConcurrentHashMap<String, Long>()
        val publicKey: ByteArray = identity.publicKey
        val device = LocalDevice(PeerHello(name, "test", 1u), ::load)

        fun load() = Identity(identity.publicKey.copyOf(), identity.privateKey.copyOf())

        fun save(peer: NewPeer) {
            secrets[key(peer.peerStatic)] = peer.pairSecret.copyOf()
            lastOut.remove(key(peer.peerStatic))
            lastIn.remove(key(peer.peerStatic))
        }

        fun forget(peerStatic: ByteArray) {
            secrets.remove(key(peerStatic))
        }

        override fun pairSecret(peerStatic: ByteArray): ByteArray? = secrets[key(peerStatic)]

        fun nextSession(peerStatic: ByteArray): Long = lastOut.merge(key(peerStatic), 1, Long::plus)!!

        override fun isNewSession(peerStatic: ByteArray, number: Long): Boolean {
            var new = false
            lastIn.compute(key(peerStatic)) { _, last ->
                new = number > (last ?: 0)
                if (new) number else last
            }
            return new
        }

        val isPaired get() = secrets.isNotEmpty()

        private fun key(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }

    private val ann = Phone("Ann")
    private val bob = Phone("Bob")

    private fun server() = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private fun ServerSocket.endpoint() = Endpoint("127.0.0.1", localPort)

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) {
        withTimeout(30_000) { block() }
    }

    /** Ann hosts, Bob joins; returns what each side was told. */
    private suspend fun CoroutineScope.pair(accept: Boolean): Pair<Boolean, Boolean> {
        val invite = CompletableDeferred<String>()
        val hostCode = CompletableDeferred<String>()
        val joinCode = CompletableDeferred<String>()
        val hosting = async {
            hostPairing(server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) }, {
                assertEquals("Bob", it.hello.displayName)
                hostCode.complete(it.checkCode)
                assertEquals(joinCode.await(), it.checkCode)
                accept
            }, ann::save)
        }
        val joined = joinPairing(invite.await(), bob.device, {
            assertEquals("Ann", it.hello.displayName)
            joinCode.complete(it.checkCode)
            assertEquals(6, it.checkCode.length)
            true
        }, save = bob::save)
        return hosting.await() to joined
    }

    private suspend fun connectBobToAnn(endpoint: Endpoint) =
        PeerConnection.open(
            endpoint, bob.device, ann.publicKey, bob.pairSecret(ann.publicKey)!!, { bob.nextSession(ann.publicKey) },
        )

    @Test
    fun pairThenChatBothWays() = test {
        assertEquals(true to true, pair(accept = true))

        val server = server()
        val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
        val listening = launch { SessionListener(ann.device, ann).run(server) { accepted.trySend(it) } }
        val bobSide = connectBobToAnn(server.endpoint())
        val annSide = accepted.receive()
        assertArrayEquals(bob.publicKey, annSide.peerStatic)
        assertEquals("Ann", bobSide.peerHello.displayName)

        val annEvents = Channel<PeerEvent>(Channel.UNLIMITED)
        val bobEvents = Channel<PeerEvent>(Channel.UNLIMITED)
        val runs = listOf(
            launch { runCatching { annSide.run { annEvents.send(it) } } },
            launch { runCatching { bobSide.run { bobEvents.send(it) } } },
        )
        repeat(20) { i ->
            for ((from, fromEvents, toEvents) in listOf(
                Triple(bobSide, bobEvents, annEvents),
                Triple(annSide, annEvents, bobEvents),
            )) {
                val id = newMessageId(i.toLong())
                from.sendText(id, "message $i", sentAtMs = i.toLong())
                val text = toEvents.receive() as PeerEvent.TextReceived
                assertEquals("message $i", text.body)
                assertArrayEquals(id, text.messageId)
                assertArrayEquals(id, (fromEvents.receive() as PeerEvent.Delivered).messageIds.single())
            }
        }

        // Closing one side ends the other side's run too.
        bobSide.close()
        runs.forEach { it.join() }
        listening.cancelAndJoin()
        assertTrue(server.isClosed)
    }

    @Test
    fun declineStoresNothing() = test {
        assertEquals(false to false, pair(accept = false))
        assertFalse(ann.isPaired)
        assertFalse(bob.isPaired)
    }

    /** Bob joins, and [decide] or [save] hang him up; returns how Ann's side ended. */
    private suspend fun CoroutineScope.bobHangsUp(
        decide: suspend (Job) -> Boolean,
        save: suspend (Job, NewPeer) -> Unit = { _, peer -> ann.save(peer) },
    ): Throwable? {
        val invite = CompletableDeferred<String>()
        val joining = CompletableDeferred<Job>()
        // Bob has the code. Hanging him up sooner would test something else.
        val asked = CompletableDeferred<Unit>()
        val hosting = async {
            runCatching {
                hostPairing(
                    server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) },
                    { asked.await(); decide(joining.await()) }, { save(joining.await(), it) }, ann::forget,
                )
            }
        }
        joining.complete(launch { joinPairing(invite.await(), bob.device, { asked.complete(Unit) }, save = bob::save) })
        return hosting.await().exceptionOrNull()
    }

    @Test
    fun joinerHangingUpEndsTheHostsQuestion() = test {
        val failure = withTimeout(5_000) {
            bobHangsUp(decide = { bob ->
                bob.cancelAndJoin()
                awaitCancellation()
            })
        }
        assertTrue(failure is PairingAbandoned)
        assertFalse(ann.isPaired)
        assertFalse(bob.isPaired)
    }

    /** Ann answers [accept] and Bob [confirm]; returns how each side ended. */
    private suspend fun CoroutineScope.answers(
        accept: suspend () -> Boolean,
        confirm: suspend () -> Boolean,
        clock: () -> Long = { 0 },
    ): Pair<Result<Boolean>, Result<Boolean>> {
        val invite = CompletableDeferred<String>()
        val hosting = async {
            runCatching {
                hostPairing(
                    server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) }, { accept() }, ann::save, ann::forget,
                    clock = clock,
                )
            }
        }
        val joined = runCatching { joinPairing(invite.await(), bob.device, { confirm() }, save = bob::save) }
        return hosting.await() to joined
    }

    @Test
    fun joinerSayingTheCodesDifferStopsBothSides() = test {
        // Ann may have accepted already, or be looking still.
        for (accept in listOf<suspend () -> Boolean>({ true }, { awaitCancellation() })) {
            val (host, joiner) = answers(accept, confirm = { delay(200); false })
            assertTrue("$host", host.exceptionOrNull() is CodesDiffer)
            assertTrue("$joiner", joiner.exceptionOrNull() is CodesDiffer)
            assertFalse(ann.isPaired)
            assertFalse(bob.isPaired)
        }
    }

    @Test
    fun hostWaitsForTheJoinerToConfirm() = test {
        var savedEarly = true
        val (host, joiner) = answers(accept = { true }, confirm = {
            delay(300)
            savedEarly = ann.isPaired
            true
        })
        assertEquals(true to true, host.getOrThrow() to joiner.getOrThrow())
        assertFalse(savedEarly)
        assertTrue(ann.isPaired && bob.isPaired)
    }

    @Test
    fun hostDecliningEndsTheJoinersQuestion() = test {
        val (host, joiner) = answers(accept = { false }, confirm = { awaitCancellation() })
        assertEquals(false to false, host.getOrThrow() to joiner.getOrThrow())
        assertFalse(bob.isPaired)
    }

    @Test
    fun inviteExpiresWhileThePhoneSleeps() = test {
        // Asleep for two minutes, which the coroutine timeouts don't notice.
        var calls = 0
        val (host, joiner) = answers({ true }, { true }, clock = { if (calls++ == 0) 0 else 120_001 })
        assertEquals("the invite expired", host.exceptionOrNull()?.message)
        assertTrue(joiner.isFailure)
        assertFalse(ann.isPaired)
    }

    @Test
    fun cancellingTheHostWhileItSavesLeavesNeitherPaired() = test {
        val invite = CompletableDeferred<String>()
        var saved = false
        var failure: Throwable? = null
        lateinit var hosting: Job
        hosting = launch {
            failure = runCatching {
                hostPairing(server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) }, { true }, {
                    ann.save(it)
                    saved = true
                    hosting.cancel()
                    delay(200)
                }, ann::forget)
            }.exceptionOrNull()
        }
        val joined = runCatching { joinPairing(invite.await(), bob.device, { true }, save = bob::save) }
        hosting.join()
        assertTrue(saved && joined.isFailure)
        assertTrue("$failure", failure is CancellationException)
        assertFalse(ann.isPaired)
        assertFalse(bob.isPaired)
    }

    @Test
    fun hostForgetsAPairingTheJoinerHungUpOn() = test {
        // Bob hangs up after Ann accepts, while she stores the pairing.
        var saved = false
        val failure = bobHangsUp({ true }) { bob, peer ->
            ann.save(peer)
            saved = true
            bob.cancelAndJoin()
            delay(500)
        }
        assertTrue(saved)
        assertTrue(failure is PairingAbandoned)
        assertFalse(ann.isPaired)
        assertFalse(bob.isPaired)
    }

    @Test
    fun inviteCarriesTheHotspot() = test {
        val hotspot = WifiHotspot("AndroidShare_12", "x7k2m9p4q8w3e5r", WifiSecurity.WPA2)
        val invite = CompletableDeferred<String>()
        val hosting = async {
            hostPairing(
                server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) }, { true }, ann::save,
                hotspot = hotspot, sessionPort = 47470,
            )
        }
        val info = parseInvite(invite.await())
        assertEquals(hotspot, info.hotspot)
        assertEquals(47470, info.sessionPort?.toInt())
        assertTrue(joinPairing(invite.await(), bob.device, { true }, save = bob::save))
        assertTrue(hosting.await())
    }

    @Test
    fun unreachableHostIsReportedAsSuch() = test {
        val invite = CompletableDeferred<String>()
        val hosting = launch { hostPairing(server(), listOf("127.0.0.1"), ann.device, { invite.complete(it) }, { true }, ann::save) }
        val uri = invite.await()
        hosting.cancelAndJoin()
        try {
            joinPairing(uri, bob.device, { true }, save = bob::save)
            fail("joined a host that was gone")
        } catch (_: HostUnreachable) {
        }
    }

    @Test
    fun silentConnectionDoesNotUseUpTheInvite() = test {
        val invite = CompletableDeferred<String>()
        val server = server()
        val hosting = async {
            hostPairing(server, listOf("127.0.0.1"), ann.device, { invite.complete(it) }, { true }, ann::save)
        }
        invite.await()
        withContextIo { Socket("127.0.0.1", server.localPort).close() }
        assertTrue(joinPairing(invite.await(), bob.device, { true }, save = bob::save))
        assertTrue(hosting.await())
    }

    @Test
    fun strangerIsNotAccepted() = test {
        val server = server()
        val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
        val listening = launch { SessionListener(ann.device, ann).run(server) { accepted.trySend(it) } }
        try {
            PeerConnection.open(server.endpoint(), bob.device, ann.publicKey, ByteArray(32), { 1 })
            fail("stranger connected")
        } catch (_: IOException) {
        }
        assertNull(accepted.tryReceive().getOrNull())
        listening.cancelAndJoin()
    }

    @Test
    fun repeatedFirstMessageGetsNoAnswer() = test {
        pair(accept = true)
        val server = server()
        val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
        val listening = launch { SessionListener(ann.device, ann).run(server) { accepted.trySend(it) } }

        suspend fun firstMessage() = bob.device.withIdentity {
            SessionInitiator(
                it, ann.publicKey, bob.pairSecret(ann.publicKey)!!, bob.nextSession(ann.publicKey), bob.device.hello,
            )
        }.firstMessage()
        suspend fun assertNoAnswer(message: ByteArray) {
            val connection = FramedConnection.connect(server.endpoint())
            connection.send(message)
            try {
                connection.receive()
                fail("a repeated message 1 was answered")
            } catch (_: IOException) {
            }
        }
        val older = firstMessage()
        val recorded = firstMessage()
        // The attacker kept message 1 from arriving, so it is new to Ann and
        // gets a reply, but the attacker can only guess at a transport message.
        val attacker = FramedConnection.connect(server.endpoint())
        attacker.send(recorded)
        attacker.receive()
        assertNull(withTimeoutOrNull(300) { accepted.receive() })
        attacker.send(ByteArray(40))
        try {
            attacker.receive()
            fail("listener kept the attacker's connection")
        } catch (_: IOException) {
        }
        assertNull(accepted.tryReceive().getOrNull())
        assertNoAnswer(recorded)
        assertNoAnswer(older)

        // The real peer still gets in.
        connectBobToAnn(server.endpoint()).close()
        accepted.receive().close()
        assertNoAnswer(recorded)

        // Pairing again starts the numbers over; what was recorded before stays useless.
        val beforePairing = firstMessage()
        pair(accept = true)
        assertNoAnswer(beforePairing)
        connectBobToAnn(server.endpoint()).close()
        accepted.receive().close()
        listening.cancelAndJoin()
    }

    @Test
    fun wrongPairSecretGetsNoAnswer() = test {
        pair(accept = true)
        val server = server()
        val listening = launch { SessionListener(ann.device, ann).run(server) { it.close() } }
        try {
            PeerConnection.open(server.endpoint(), bob.device, ann.publicKey, ByteArray(32), { 1 })
            fail("connected with the wrong secret")
        } catch (_: IOException) {
        }
        listening.cancelAndJoin()
    }

    @Test
    fun refusalsTakeTheSameTimeWhateverTheReason() = test {
        pair(accept = true)
        val recorded = bob.device.withIdentity {
            SessionInitiator(it, ann.publicKey, bob.pairSecret(ann.publicKey)!!, 1, bob.device.hello)
        }.firstMessage()
        // A recorded message at the phone it was for, and at one it wasn't.
        for ((phone, uses) in listOf(ann to 2, Phone("Carol") to 1)) {
            val server = server()
            val listening = launch { SessionListener(phone.device, phone).run(server) { it.close() } }
            repeat(uses) { use ->
                val connection = FramedConnection.connect(server.endpoint())
                val start = System.nanoTime()
                connection.send(recorded)
                val answered = runCatching { connection.receive() }.isSuccess
                val ms = (System.nanoTime() - start) / 1_000_000
                assertEquals(phone === ann && use == 0, answered)
                if (!answered) assertTrue("$ms ms", ms >= PeerConnection.REFUSAL_MS - 5)
                connection.close()
            }
            listening.cancelAndJoin()
        }
    }

    /** Both ends of a session between the paired phones: Ann's, then Bob's. */
    private suspend fun CoroutineScope.connected(block: suspend (PeerConnection, PeerConnection) -> Unit) {
        pair(accept = true)
        val server = server()
        val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
        val listening = launch { SessionListener(ann.device, ann).run(server) { accepted.trySend(it) } }
        val bobSide = connectBobToAnn(server.endpoint())
        accepted.receive().use { annSide -> bobSide.use { block(annSide, bobSide) } }
        listening.cancelAndJoin()
    }

    @Test
    fun closeSaysWhy() = test {
        // Ann's text is unread when Bob leaves. Closing with it unread would
        // reset the connection, and Ann could lose the Close; that doesn't
        // happen every time, so try several.
        repeat(20) { i ->
            connected { annSide, bobSide ->
                val ending = async { runCatching { annSide.run {} }.exceptionOrNull() }
                annSide.sendText(newMessageId(i.toLong()), "unread", sentAtMs = 1)
                bobSide.leave(PeerConnection.DISCONNECTED)
                assertEquals(PeerConnection.DISCONNECTED, (ending.await() as ClosedByPeer).reason)
            }
        }
    }

    @Test
    fun unpairReachesTheOtherPhone() = test {
        connected { annSide, bobSide ->
            val ending = async { runCatching { bobSide.run {} }.exceptionOrNull() }
            annSide.unpair()
            assertEquals(PeerConnection.UNPAIRED, (ending.await() as ClosedByPeer).reason)
        }
    }

    @Test
    fun silentPeerIsDropped() = test {
        connected { annSide, _ ->
            // Bob's end stays open but nothing reads it, like a frozen phone.
            val error = runCatching { withTimeout(5_000) { annSide.run(keepAliveMs = 100) {} } }.exceptionOrNull()
            assertEquals("the other phone went silent", error?.message)
        }
    }

    @Test
    fun silentPeerIsDroppedWhileSendingIsBlocked() = test {
        connected { annSide, _ ->
            // As when a phone drops off the network in the middle of a file.
            val sender = launch { runCatching { while (true) annSide.sendText(newMessageId(0), "x".repeat(60 * 1024), 0) } }
            val error = runCatching { withTimeout(10_000) { annSide.run(keepAliveMs = 200) {} } }.exceptionOrNull()
            assertEquals("the other phone went silent", error?.message)
            // Closing also frees whoever was sending.
            withTimeout(5_000) { sender.join() }
        }
    }

    @Test
    fun peerThatNeverReadsIsDropped() = test {
        connected { annSide, bobSide ->
            // Bob keeps talking, so he isn't silent, but reads nothing.
            val talker = launch {
                runCatching {
                    while (true) {
                        bobSide.send { it.sealPong(0u) }
                        delay(50)
                    }
                }
            }
            val sender = launch { runCatching { while (true) annSide.sendText(newMessageId(0), "x".repeat(60 * 1024), 0) } }
            val error = runCatching { withTimeout(10_000) { annSide.run(keepAliveMs = 200) {} } }.exceptionOrNull()
            assertEquals("the other phone stopped reading", error?.message)
            withTimeout(5_000) { sender.join() }
            talker.cancelAndJoin()
        }
    }

    @Test
    fun badAnswerAtOneAddressDoesNotStopTheNext() = test {
        pair(accept = true)
        val server = server()
        val listening = launch { SessionListener(ann.device, ann).run(server) { it.close() } }
        val impostor = server()
        val answering = launch {
            val connection = impostor.acceptFramed()
            connection.receive()
            connection.send(ByteArray(2000))
        }
        PeerConnection.open(
            listOf(impostor.endpoint(), server.endpoint()), bob.device, ann.publicKey, bob.pairSecret(ann.publicKey)!!,
            { bob.nextSession(ann.publicKey) },
        ).close()
        answering.join() // It was tried first.
        impostor.close()
        listening.cancelAndJoin()
    }

    @Test
    fun aTextNotStoredIsNotAcknowledged() = test {
        connected { annSide, bobSide ->
            val delivered = Channel<ByteArray>(Channel.UNLIMITED)
            val preferences = Channel<Boolean>(Channel.UNLIMITED)
            val runs = listOf(
                launch { runCatching { annSide.run { if ((it as? PeerEvent.TextReceived)?.body == "no room") it.stored = false } } },
                launch {
                    runCatching {
                        bobSide.run {
                            if (it is PeerEvent.Delivered) delivered.send(it.messageIds.single())
                            if (it is PeerEvent.Preferences) preferences.send(it.refusesFiles)
                        }
                    }
                },
            )
            val kept = newMessageId(2)
            bobSide.sendText(newMessageId(1), "no room", 1)
            bobSide.sendText(kept, "kept", 2)
            assertArrayEquals(kept, delivered.receive())
            annSide.sendPreferences { true }
            annSide.sendPreferences { false }
            assertEquals(listOf(true, false), List(2) { preferences.receive() })
            runs.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun anUnexpectedFailureInOneHandshakeDoesNotEndTheListener() = test {
        pair(accept = true)
        // Such as a Keystore error nothing expects, but only once.
        var failed = false
        val flaky = LocalDevice(PeerHello("Ann", "test", 1u)) {
            if (failed) return@LocalDevice ann.load()
            failed = true
            throw IllegalStateException("busy")
        }
        val server = server()
        val listening = launch { SessionListener(flaky, ann).run(server) { it.close() } }
        assertTrue(runCatching { connectBobToAnn(server.endpoint()) }.exceptionOrNull() is IOException)
        assertTrue(failed)
        connectBobToAnn(server.endpoint()).close()
        listening.cancelAndJoin()
    }

    @Test
    fun identityComesFromThePrivateKeyAlone() {
        val made = generateIdentity()
        val again = identityFromPrivateKey(made.privateKey)
        assertArrayEquals(made.publicKey, again.publicKey)
        assertArrayEquals(made.privateKey, again.privateKey)
        assertTrue(runCatching { identityFromPrivateKey(ByteArray(0)) }.exceptionOrNull() is CoreException)
    }

    @Test
    fun connectionsFromOtherNetworksAreClosedUnread() = test {
        pair(accept = true)
        // Every 127.x address is this computer, so two stand for two networks.
        val server = ServerSocket(0, 50, InetAddress.getByName("0.0.0.0"))
        val wifi = InetAddress.getByName("127.0.0.1")
        val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
        val listening = launch {
            SessionListener(ann.device, ann, { it == wifi }).run(server) { accepted.trySend(it) }
        }
        val refused = runCatching { connectBobToAnn(Endpoint("127.0.0.2", server.localPort)) }.exceptionOrNull()
        assertTrue("got $refused", refused is IOException)
        assertNull(accepted.tryReceive().getOrNull())
        connectBobToAnn(Endpoint("127.0.0.1", server.localPort)).close()
        accepted.receive().close()
        listening.cancelAndJoin()
    }

    @Test
    fun idleConnectionStaysUp() = test {
        connected { annSide, bobSide ->
            val annEvents = Channel<PeerEvent>(Channel.UNLIMITED)
            // Stopping one side at the end closes the connection under the other,
            // so a run may end with an IOException. Ending early fails isActive.
            val runs = listOf(
                launch { runCatching { annSide.run(keepAliveMs = 100) { annEvents.send(it) } } },
                // Only Ann pings here; Bob's answers alone must keep it alive.
                launch { runCatching { bobSide.run {} } },
            )
            delay(1_000)
            assertTrue(runs.all { it.isActive })
            bobSide.sendText(newMessageId(1), "still here", sentAtMs = 1)
            assertEquals("still here", (annEvents.receive() as PeerEvent.TextReceived).body)
            runs.forEach { it.cancelAndJoin() }
        }
    }

    @Test
    fun cancellingInterruptsBlockedReads() = test {
        val server = server()
        val hosting = launch {
            hostPairing(server, listOf("127.0.0.1"), ann.device, {}, { true }, ann::save)
        }
        delay(200)
        withTimeout(2_000) { hosting.cancelAndJoin() }
        assertTrue(server.isClosed)
    }

    @Test
    fun messageIdsAreUuidV7() {
        val now = 1_765_000_000_123
        val id = newMessageId(now)
        assertEquals(now, id.take(6).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) })
        assertEquals(7, (id[6].toInt() and 0xff) shr 4)
        assertEquals(2, (id[8].toInt() and 0xff) shr 6)
        assertFalse(id.contentEquals(newMessageId(now)))
    }

    private suspend fun withContextIo(block: () -> Unit) = kotlinx.coroutines.withContext(Dispatchers.IO) { block() }

    // ---------- files ----------

    private class Ledger : FileLedger {
        val incoming = ConcurrentHashMap<String, StoredIncoming>()
        val outgoing = ConcurrentHashMap<String, FileOffer>()
        val failures = Channel<String>(Channel.UNLIMITED)
        val offers = Channel<String>(Channel.UNLIMITED)
        val withdrawals = Channel<String>(Channel.UNLIMITED)

        /** Runs before a file is recorded as whole. */
        var onArrived: suspend () -> Unit = {}

        /** Status for new offers. */
        var newOffers = OfferStatus.ACCEPTED

        override suspend fun offered(peer: ByteArray, offer: FileOffer) =
            incoming.getOrPut(offer.id.toHex()) { StoredIncoming(offer.name, offer.size, offer.hash, newOffers) }
                .also { offers.send(offer.id.toHex()) }

        override suspend fun arrived(peer: ByteArray, id: ByteArray) {
            onArrived()
            incoming.computeIfPresent(id.toHex()) { _, s -> StoredIncoming(s.name, s.size, s.hash, OfferStatus.COMPLETE) }
        }

        override suspend fun failed(peer: ByteArray, id: ByteArray, outgoing: Boolean, reason: String) {
            if (outgoing) this.outgoing.remove(id.toHex())
            failures.send(reason)
        }

        override suspend fun outgoing(peer: ByteArray, id: ByteArray) = outgoing[id.toHex()]

        override suspend fun withdrawn(peer: ByteArray, id: ByteArray) {
            // As the app does: only a file not yet whole.
            val s = incoming[id.toHex()] ?: return
            if (s.status == OfferStatus.COMPLETE) return
            incoming[id.toHex()] = StoredIncoming(s.name, s.size, s.hash, OfferStatus.DELETED)
            withdrawals.send(id.toHex())
        }
    }

    /** Free space on a pretend disk. */
    private var free = 1L shl 40

    /** Runs once, on another thread, while Ann's free space is looked up for a file she is accepting. */
    @Volatile private var whileAccepting: (() -> Unit)? = null

    private fun freeSpace(): Long {
        whileAccepting?.let {
            whileAccepting = null
            kotlin.concurrent.thread(block = it)
            Thread.sleep(300)
        }
        return free
    }

    private class Side(val spool: FileSpool, val ledger: Ledger = Ledger()) {
        val delivered = Channel<String>(Channel.UNLIMITED)
        val texts = Channel<String>(Channel.UNLIMITED)
        val progress = ConcurrentLinkedQueue<Long>()
        lateinit var exchange: FileExchange
    }

    private var bobSends: suspend (String) -> Unit = {}

    /** Ann and Bob connected, each with a file exchange over their own spool. */
    private suspend fun CoroutineScope.withFiles(block: suspend (ann: Side, bob: Side) -> Unit) {
        val dir = Files.createTempDirectory("pairline-files").toFile()
        val transfers = CoroutineScope(coroutineContext + Job())
        try {
            connected { annSide, bobSide ->
                val ann = Side(FileSpool(File(dir, "ann")) { freeSpace() })
                val bob = Side(FileSpool(File(dir, "bob")))
                val runs = listOf(annSide to ann, bobSide to bob).map { (connection, side) ->
                    side.exchange = FileExchange(connection, side.spool, side.ledger, transfers) { _, bytes ->
                        bytes?.let(side.progress::add)
                    }
                    launch {
                        runCatching {
                            connection.run { event ->
                                when (event) {
                                    is PeerEvent.File -> side.exchange.handle(event)
                                    is PeerEvent.Delivered -> event.messageIds.forEach { side.delivered.send(it.toHex()) }
                                    is PeerEvent.TextReceived -> side.texts.send(event.body)
                                    is PeerEvent.Preferences -> Unit
                                }
                            }
                        }
                    }
                }
                bobSends = { bobSide.sendText(newMessageId(1), it, 1) }
                block(ann, bob)
                runs.forEach { it.cancelAndJoin() }
            }
        } finally {
            transfers.cancel()
            dir.deleteRecursively()
        }
    }

    /** Bob's copy of [bytes], ready to offer. */
    private fun Side.prepare(bytes: ByteArray, name: String = "notes.bin"): FileOffer {
        val id = newMessageId(1)
        val (size, hash) = spool.import(ByteArrayInputStream(bytes), id, name)
        return FileOffer(id, name, size, "application/octet-stream", hash, sentAtMs = 1).also {
            ledger.outgoing[id.toHex()] = it
        }
    }

    private val bytes = ByteArray(150_000).also(Random(7)::nextBytes)

    @Test
    fun fileArrivesWholeAndIsAcknowledged() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(bytes)
            bob.exchange.offer(offer)
            assertEquals(offer.id.toHex(), bob.delivered.receive())
            assertArrayEquals(bytes, ann.spool.received(offer.id, offer.name).readBytes())
            assertEquals(OfferStatus.COMPLETE, ann.ledger.incoming.getValue(offer.id.toHex()).status)
            assertEquals(bytes.size.toLong(), bob.progress.max())
        }
    }

    @Test
    fun transferResumesFromWhatArrived() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(bytes)
            ann.spool.partial(offer.id).apply { parentFile!!.mkdirs() }.writeBytes(bytes.copyOf(70_000))
            bob.exchange.offer(offer)
            assertEquals(offer.id.toHex(), bob.delivered.receive())
            assertArrayEquals(bytes, ann.spool.received(offer.id, offer.name).readBytes())
            // Bob sent only what was missing.
            assertEquals(70_000L + FileSpool.CHUNK, bob.progress.min())
        }
    }

    @Test
    fun repeatedOfferKeepsTheFirstName() = test {
        withFiles { ann, bob ->
            ann.ledger.newOffers = OfferStatus.AWAITING
            val first = bob.prepare(bytes, "first.bin")
            bob.exchange.offer(first)
            ann.ledger.offers.receive()
            bob.exchange.offer(FileOffer(first.id, "second.bin", first.size, first.mimeType, first.hash, first.sentAtMs))
            ann.ledger.offers.receive()
            delay(200)
            ann.exchange.approved(first.id)
            assertEquals(first.id.toHex(), bob.delivered.receive())
            assertArrayEquals(bytes, ann.spool.received(first.id, "first.bin").readBytes())
            assertFalse(ann.spool.received(first.id, "second.bin").exists())
        }
    }

    @Test
    fun damagedFileIsRefusedAndNotKept() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(bytes)
            ann.spool.partial(offer.id).apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(70_000))
            bob.exchange.offer(offer)
            assertEquals("the file arrived damaged", bob.ledger.failures.receive())
            assertEquals("arrived damaged", ann.ledger.failures.receive())
            assertFalse(ann.spool.partial(offer.id).exists())
            assertFalse(ann.spool.received(offer.id, offer.name).exists())
            assertNull(bob.ledger.outgoing[offer.id.toHex()])
        }
    }

    @Test
    fun fileAlreadyReceivedIsOnlyAcknowledged() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(bytes)
            ann.ledger.incoming[offer.id.toHex()] = StoredIncoming(offer.name, offer.size, offer.hash, OfferStatus.COMPLETE)
            bob.exchange.offer(offer)
            assertEquals(offer.id.toHex(), bob.delivered.receive())
            assertTrue(bob.progress.isEmpty())
        }
    }

    @Test
    fun fileWaitsForTheUsersAnswer() = test {
        withFiles { ann, bob ->
            ann.ledger.newOffers = OfferStatus.AWAITING
            val wanted = bob.prepare(bytes, "wanted.bin")
            val unwanted = bob.prepare(bytes, "unwanted.bin")
            bob.exchange.offer(wanted)
            bob.exchange.offer(unwanted)
            assertEquals(wanted.id.toHex(), ann.ledger.offers.receive())
            assertEquals(unwanted.id.toHex(), ann.ledger.offers.receive())
            // Nothing moves until Ann answers.
            delay(300)
            assertTrue(bob.progress.isEmpty())
            ann.exchange.declined(unwanted.id)
            assertEquals("declined", bob.ledger.failures.receive())
            ann.exchange.approved(wanted.id)
            assertEquals(wanted.id.toHex(), bob.delivered.receive())
            assertArrayEquals(bytes, ann.spool.received(wanted.id, wanted.name).readBytes())
            assertFalse(ann.spool.received(unwanted.id, unwanted.name).exists())
        }
    }

    @Test
    fun declinedFileStaysDeclined() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(bytes)
            ann.ledger.incoming[offer.id.toHex()] = StoredIncoming(offer.name, offer.size, offer.hash, OfferStatus.DECLINED)
            bob.exchange.offer(offer)
            assertEquals("declined", bob.ledger.failures.receive())
            assertTrue(bob.progress.isEmpty())
        }
    }

    @Test
    fun deletingAFileLeavesTheOthers() = test {
        withFiles { ann, bob ->
            val first = bob.prepare(bytes, "first.bin")
            val second = bob.prepare(bytes, "second.bin")
            bob.exchange.offer(first)
            assertEquals(first.id.toHex(), bob.delivered.receive())
            ann.spool.delete(first.id)
            bob.spool.delete(first.id)
            assertFalse(ann.spool.received(first.id, first.name).exists())
            assertFalse(bob.spool.sent(first.id, first.name).exists())
            assertTrue(bob.spool.sent(second.id, second.name).exists())
        }
    }

    /** Wait until [side] has moved some of a file, then a little more. */
    private suspend fun moving(side: Side) {
        while (side.progress.isEmpty()) delay(2)
    }

    private val big = ByteArray(24 * 1024 * 1024).also(Random(8)::nextBytes)

    @Test
    fun senderDeletingAFileStopsIt() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(big, "big.bin")
            bob.exchange.offer(offer)
            moving(bob)
            bob.exchange.withdraw(offer.id)
            assertEquals(offer.id.toHex(), ann.ledger.withdrawals.receive())
            assertEquals(OfferStatus.DELETED, ann.ledger.incoming.getValue(offer.id.toHex()).status)
            // Stopped between chunks, so the session carries on.
            val next = bob.prepare(bytes, "next.bin")
            bob.exchange.offer(next)
            assertEquals(next.id.toHex(), bob.delivered.receive())
            assertFalse(ann.spool.received(offer.id, offer.name).exists())
            assertFalse(ann.spool.partial(offer.id).exists())
            assertTrue(bob.progress.max() < big.size)
        }
    }

    @Test
    fun senderDeletingAWaitingFileWithdrawsIt() = test {
        withFiles { ann, bob ->
            ann.ledger.newOffers = OfferStatus.AWAITING
            val offer = bob.prepare(bytes)
            bob.exchange.offer(offer)
            assertEquals(offer.id.toHex(), ann.ledger.offers.receive())
            bob.exchange.withdraw(offer.id)
            assertEquals(offer.id.toHex(), ann.ledger.withdrawals.receive())
            // Accepting it now asks for nothing.
            ann.exchange.approved(offer.id)
            delay(300)
            assertTrue(bob.progress.isEmpty())
        }
    }

    @Test
    fun receiverDeletingAFileStopsItAndRefusesItAgain() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(big, "big.bin")
            bob.exchange.offer(offer)
            moving(ann)
            ann.ledger.incoming[offer.id.toHex()] = StoredIncoming(offer.name, offer.size, offer.hash, OfferStatus.DELETED)
            ann.exchange.withdraw(offer.id)
            assertEquals(FileExchange.DELETED, bob.ledger.failures.receive())
            assertFalse(ann.spool.partial(offer.id).exists())
            // Offered again, as after a lost message: refused again.
            bob.ledger.outgoing[offer.id.toHex()] = offer
            bob.exchange.offer(offer)
            assertEquals(FileExchange.DELETED, bob.ledger.failures.receive())
            val next = bob.prepare(bytes, "next.bin")
            bob.exchange.offer(next)
            assertEquals(next.id.toHex(), bob.delivered.receive())
            assertFalse(ann.spool.received(offer.id, offer.name).exists())
        }
    }

    @Test
    fun filesTurnedOffAreRefused() = test {
        withFiles { ann, bob ->
            val moving = bob.prepare(big, "big.bin")
            bob.exchange.offer(moving)
            moving(ann)
            ann.ledger.newOffers = OfferStatus.AWAITING
            val waiting = bob.prepare(bytes, "waiting.bin")
            bob.exchange.offer(waiting)
            repeat(2) { ann.ledger.offers.receive() }
            ann.ledger.newOffers = OfferStatus.FILES_OFF
            ann.exchange.refuseFiles()
            repeat(2) { assertEquals(FileExchange.FILES_OFF, bob.ledger.failures.receive()) }
            assertFalse(ann.spool.partial(moving.id).exists())
            assertFalse(ann.spool.received(moving.id, moving.name).exists())
            // Anything new is refused too, and the session carries on.
            bob.exchange.offer(bob.prepare(bytes, "next.bin"))
            assertEquals(FileExchange.FILES_OFF, bob.ledger.failures.receive())
            // On again.
            ann.ledger.newOffers = OfferStatus.ACCEPTED
            val last = bob.prepare(bytes, "last.bin")
            bob.exchange.offer(last)
            assertEquals(last.id.toHex(), bob.delivered.receive())
        }
    }

    @Test
    fun aFileBeingAcceptedIsRefusedWhenFilesAreTurnedOff() = test {
        withFiles { ann, bob ->
            whileAccepting = { runBlocking { runCatching { ann.exchange.refuseFiles() } } }
            val offer = bob.prepare(bytes)
            bob.exchange.offer(offer)
            assertEquals(FileExchange.FILES_OFF, bob.ledger.failures.receive())
            delay(300)
            assertFalse(ann.spool.received(offer.id, offer.name).exists())
            assertFalse(ann.spool.partial(offer.id).exists())
        }
    }

    @Test
    fun aConnectionEndingWhileAFileIsAcceptedKeepsNoRoom() = test {
        withFiles { ann, bob ->
            ann.ledger.newOffers = OfferStatus.AWAITING
            val offer = bob.prepare(bytes)
            bob.ledger.outgoing.clear() // Bob never sends it.
            bob.exchange.offer(offer)
            ann.ledger.offers.receive()
            delay(200)
            free = FileExchange.SPACE_MARGIN + bytes.size
            whileAccepting = { ann.exchange.stopped() }
            ann.exchange.approved(offer.id)
            delay(300)
            assertNotNull(ann.spool.reserve("another", bytes.size.toLong()))
        }
    }

    @Test
    fun checkingAFileDoesNotHoldUpTheConnection() = test {
        withFiles { ann, bob ->
            val checked = CompletableDeferred<Unit>()
            ann.ledger.onArrived = { checked.await() }
            val offer = bob.prepare(bytes)
            bob.exchange.offer(offer)
            while (ann.spool.partial(offer.id).length() < bytes.size && !ann.spool.received(offer.id, offer.name).exists()) delay(10)
            delay(200)
            bobSends("meanwhile")
            assertEquals("meanwhile", withTimeout(3_000) { ann.texts.receive() })
            // Only the text is acknowledged yet.
            assertTrue(offer.id.toHex() != bob.delivered.receive())
            assertNull(bob.delivered.tryReceive().getOrNull())
            checked.complete(Unit)
            assertEquals(offer.id.toHex(), bob.delivered.receive())
        }
    }

    /** Whatever the moment, a deleted file leaves nothing behind and nothing stuck. */
    @Test
    fun deletingAFileWhileItIsChecked() = test {
        withFiles { ann, bob ->
            repeat(12) { round ->
                val offer = bob.prepare(big, "big$round.bin")
                // All here already, so only the check is left.
                ann.spool.partial(offer.id).apply { parentFile!!.mkdirs() }.writeBytes(big)
                ann.ledger.offers.tryReceive()
                bob.exchange.offer(offer)
                ann.ledger.offers.receive()
                delay(round * 8L)
                withTimeout(3_000) { ann.exchange.withdraw(offer.id) }
                val whole = ann.ledger.incoming.getValue(offer.id.toHex()).status == OfferStatus.COMPLETE
                assertEquals(whole, ann.spool.received(offer.id, offer.name).exists())
                assertFalse(ann.spool.partial(offer.id).exists())
            }
            // Nothing is set aside any more, and the next file arrives.
            free = FileExchange.SPACE_MARGIN + bytes.size
            val next = bob.prepare(bytes, "next.bin")
            bob.exchange.offer(next)
            withTimeout(5_000) { while (bob.delivered.receive() != next.id.toHex()) Unit }
        }
    }

    @Test
    fun filesOnTheirWayCountAsSpaceUsed() = test {
        withFiles { ann, bob ->
            free = FileExchange.SPACE_MARGIN + 100
            assertNotNull(ann.spool.reserve("a", 60))
            assertNull(ann.spool.reserve("b", 60))
            // The same file resuming on a new connection isn't counted twice.
            val again = ann.spool.reserve("a", 60)
            assertNotNull(again)
            again!!.bytes = 10
            ann.spool.release(again)
            // The first of the two is still there.
            assertNull(ann.spool.reserve("b", 60))
            bob.exchange.offer(bob.prepare(bytes))
            assertEquals("not enough space", ann.ledger.failures.receive())
            assertEquals("not enough space on the other phone", bob.ledger.failures.receive())
        }
    }

    @Test
    fun aFileStopsWhenThePhoneFillsUp() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(big, "big.bin")
            bob.exchange.offer(offer)
            moving(ann)
            free = 1024 // Something else took the space.
            assertEquals("not enough space", ann.ledger.failures.receive())
            assertEquals("not enough space on the other phone", bob.ledger.failures.receive())
            assertFalse(ann.spool.partial(offer.id).exists())
            // The room set aside for it is free again.
            free = FileExchange.SPACE_MARGIN + bytes.size
            val next = bob.prepare(bytes, "next.bin")
            bob.exchange.offer(next)
            assertEquals(next.id.toHex(), bob.delivered.receive())
        }
    }

    @Test
    fun allowanceLetsBurstsThroughAndThenSlowsDown() {
        var now = 0L
        val allowance = Allowance(burst = 100_000, perSecond = 1_000, nowMs = { now })
        // Row costs included: 10 KB each.
        repeat(10) { assertEquals(0L, allowance.use(10_000 - 1024)) }
        assertEquals(10_001L, allowance.use(10_000 - 1024))
        now += 10_000
        assertEquals(2_025L, allowance.use(1_000))
        // It fills up again, but never beyond the burst.
        now += 1_000_000
        repeat(10) { assertEquals(0L, allowance.use(10_000 - 1024)) }
        assertTrue(allowance.use(0) > 0)
    }

    @Test
    fun emptyFileArrives() = test {
        withFiles { ann, bob ->
            val offer = bob.prepare(ByteArray(0), "empty.txt")
            bob.exchange.offer(offer)
            assertEquals(offer.id.toHex(), bob.delivered.receive())
            assertEquals(0L, ann.spool.received(offer.id, offer.name).length())
        }
    }

    @Test
    fun fileNamesAreMadeSafe() {
        assertEquals("_.._etc_passwd", safeFileName("../../etc/passwd"))
        assertEquals("C__Windows_x.ini", safeFileName("C:\\Windows\\x.ini"))
        assertEquals("photo.jpg", safeFileName(".photo.jpg"))
        // A right-to-left override would show this as "evilexe.jpg".
        assertEquals("evilgpj.exe", safeFileName("evil\u202Egpj.exe"))
        assertEquals("ab.txt", safeFileName("a\nb.txt"))
        assertEquals("file", safeFileName(" .. "))
        val long = safeFileName("x".repeat(300) + ".jpeg")
        assertTrue(long.endsWith(".jpeg"))
        assertTrue(long.encodeToByteArray().size <= 200)
        val emoji = safeFileName("\uD83D\uDE00".repeat(100) + ".png")
        assertTrue(emoji.encodeToByteArray().size <= 200)
        assertFalse(emoji.removeSuffix(".png").last().isHighSurrogate())
    }
}
