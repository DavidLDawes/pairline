// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.PeerHello
import io.github.davidldawes.pairline.core.PeerStore
import io.github.davidldawes.pairline.core.generateIdentity
import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * PROTOTYPE: two sessions over the internet through n0's public relays, both
 * ends on this computer. Skipped unless Gradle gets `-PinternetTest=1`, since
 * it needs the internet and uses someone else's servers.
 */
class InternetTest {
    private class Phone(name: String) {
        private val identity = generateIdentity()
        val publicKey: ByteArray = identity.publicKey
        val device = LocalDevice(PeerHello(name, "test", 1u)) {
            Identity(identity.publicKey.copyOf(), identity.privateKey.copyOf())
        }
    }

    private val secret = ByteArray(32).also(SecureRandom()::nextBytes)

    private inner class Knows(private val peer: Phone) : PeerStore {
        private var last = 0L
        override fun pairSecret(peerStatic: ByteArray) = if (peerStatic.contentEquals(peer.publicKey)) secret.copyOf() else null

        @Synchronized
        override fun isNewSession(peerStatic: ByteArray, number: Long) = (number > last).also { if (it) last = number }
    }

    @Test
    fun chatOverTheInternet() = runBlocking(Dispatchers.Default) {
        assumeTrue("needs the internet; see the class comment", System.getProperty("pairline.internetTest") != null)
        withTimeout(90_000) {
            val ann = Phone("Ann")
            val bob = Phone("Bob")
            val annHost = InternetHost.start(ann.device, emptyList())
            val bobHost = InternetHost.start(bob.device, emptyList())
            while (annHost.relay() == null || bobHost.relay() == null) delay(100)

            val accepted = Channel<PeerConnection>(Channel.UNLIMITED)
            val listening = launch { SessionListener(ann.device, Knows(bob)).run(annHost) { accepted.trySend(it) } }

            repeat(3) { round ->
                val started = System.nanoTime()
                val number = round + 1L
                val bobSide = PeerConnection.open(bobHost, annHost.address, bob.device, ann.publicKey, secret.copyOf(), { number })
                println("session after ${(System.nanoTime() - started) / 1_000_000} ms, ${bobSide.route}")
                val annSide = accepted.receive()
                assertNotNull(annSide.route)

                val delivered = CompletableDeferred<Unit>()
                val bobRuns = async {
                    runCatching { bobSide.run { if (it is PeerEvent.Delivered) delivered.complete(Unit) } }.exceptionOrNull()
                }
                val got = CompletableDeferred<String>()
                val annRuns = async {
                    runCatching { annSide.run { if (it is PeerEvent.TextReceived) got.complete(it.body) } }.exceptionOrNull()
                }
                bobSide.sendText(newMessageId(1), "x".repeat(PeerConnection.MAX_TEXT_BYTES), sentAtMs = 1)
                assertEquals(PeerConnection.MAX_TEXT_BYTES, got.await().length)
                delivered.await()

                // The reason must arrive although QUIC drops unsent bytes on close.
                annSide.leave(PeerConnection.DISCONNECTED)
                assertEquals(PeerConnection.DISCONNECTED, (bobRuns.await() as ClosedByPeer).reason)
                assertTrue(annRuns.await() is IOException)
            }

            // Turning it off ends the listener and refuses new connections.
            listening.cancel()
            listening.join()
            bobHost.close()
        }
    }
}
