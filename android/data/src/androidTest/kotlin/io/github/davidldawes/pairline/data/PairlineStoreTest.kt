// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Needs a device: the real SQLCipher library and the real Keystore. */
@RunWith(AndroidJUnit4::class)
class PairlineStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val ann = ByteArray(32) { 1 }
    private val bob = ByteArray(32) { 2 }
    private val secret = ByteArray(32) { 3 }
    private lateinit var store: PairlineStore

    @Before
    fun open() {
        wipe()
        store = PairlineStore(context, NAME)
    }

    @After
    fun close() {
        store.close()
        wipe()
    }

    private fun wipe() {
        context.deleteDatabase(NAME)
        keyFile().delete()
    }

    private fun keyFile() = File(context.noBackupFilesDir, "keys/$NAME.key.wrapped")

    private fun reopen() {
        store.close()
        store = PairlineStore(context, NAME)
    }

    private fun id(n: Int) = ByteArray(16) { n.toByte() }

    private suspend fun bodies() = store.messages(100).first().map { it.body }

    @Test
    fun everythingSurvivesAReopen() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.queue(ann, id(1), "hello", 10)
        store.addReceived(ann, id(2), "hi", 20)
        reopen()
        assertEquals(listOf("Ann"), store.peers().first().map { it.displayName })
        assertArrayEquals(secret, store.pairSecret(ann))
        assertNull(store.pairSecret(bob))
        assertEquals(listOf("hello", "hi"), bodies())
    }

    @Test
    fun outboxHoldsUnacknowledgedTextsInOrder() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        for (n in 1..3) store.queue(ann, id(n), "to Ann $n", 100L - n) // clock running backwards
        store.queue(bob, id(1), "to Bob", 0)
        // Bob can't acknowledge Ann's texts, and unknown IDs do nothing.
        store.markDelivered(bob, listOf(id(2), id(9)))
        assertEquals(listOf("to Ann 1", "to Ann 2", "to Ann 3"), store.outbox(ann).first().map { it.body })
        store.markDelivered(ann, listOf(id(1), id(3)))
        assertEquals(listOf("to Ann 2"), store.outbox(ann).first().map { it.body })
        assertEquals(4, bodies().size)
    }

    @Test
    fun aResentTextIsStoredOnce() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        store.addReceived(ann, id(1), "once", 1)
        store.addReceived(ann, id(1), "once", 1)
        store.addReceived(bob, id(1), "same ID, other phone", 1)
        assertEquals(listOf("once", "same ID, other phone"), bodies())
    }

    @Test
    fun pairingAgainKeepsTheTexts() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.addReceived(ann, id(1), "keep me", 1)
        val newSecret = ByteArray(32) { 9 }
        store.savePeer(ann, newSecret, "Ann's new name")
        assertEquals(listOf("keep me"), bodies())
        assertEquals(listOf("Ann's new name"), store.peers().first().map { it.displayName })
        assertArrayEquals(newSecret, store.pairSecret(ann))
    }

    @Test
    fun sessionNumbersOnlyRise() = runBlocking {
        assertNull(store.nextSession(ann))
        assertFalse(store.isNewSession(ann, 1))
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        assertEquals(1L, store.nextSession(ann))
        assertTrue(store.isNewSession(ann, 5))
        reopen()
        assertEquals(2L, store.nextSession(ann))
        assertFalse(store.isNewSession(ann, 5))
        assertFalse(store.isNewSession(ann, 4))
        assertTrue(store.isNewSession(ann, 6))
        // Each peer has its own.
        assertEquals(1L, store.nextSession(bob))
        assertTrue(store.isNewSession(bob, 1))

        store.markUnpaired(ann)
        assertNull(store.nextSession(ann))
        assertFalse(store.isNewSession(ann, 7))
        // Pairing again starts over.
        store.savePeer(ann, secret, "Ann")
        assertEquals(1L, store.nextSession(ann))
        assertTrue(store.isNewSession(ann, 1))
    }

    @Test
    fun oneSessionNumberIsUsedOnce() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        val wins = java.util.concurrent.atomic.AtomicInteger()
        val threads = List(8) { thread { if (store.isNewSession(ann, 1)) wins.incrementAndGet() } }
        threads.forEach { it.join() }
        assertEquals(1, wins.get())
    }

    @Test
    fun renamingUnpairingAndDeleting() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        store.addReceived(ann, id(1), "from Ann", 1)
        store.queueFile(ann, id(2), "photo.png", 10, "image/png", ByteArray(32), 2)
        store.addReceived(bob, id(3), "from Bob", 3)

        // A nickname shows instead of the phone's own name, also after pairing again.
        store.setNickname(ann, "Mum")
        store.savePeer(ann, secret, "Ann's phone")
        assertEquals(setOf("Mum", "Bob"), store.conversations().first().map { it.displayName }.toSet())
        store.setNickname(ann, null)
        assertEquals("Ann's phone", store.peers().first().first().displayName)

        // Unpaired by the other phone: the chat stays, nothing can connect.
        store.markUnpaired(bob)
        assertNull(store.pairSecret(bob))
        assertTrue(store.hasPeer(bob))
        assertEquals(listOf(ann.toList()), store.peerSecrets().map { it.publicKey.toList() })
        assertEquals(listOf("Ann's phone"), store.peers().first().map { it.displayName })
        assertTrue(store.conversations().first().single { it.displayName == "Bob" }.unpaired)
        assertEquals(listOf("from Bob"), store.messagesWith(bob, 10).first().map { it.body })
        // Pairing again restores it.
        store.savePeer(bob, secret, "Bob")
        assertArrayEquals(secret, store.pairSecret(bob))
        assertFalse(store.conversations().first().single { it.displayName == "Bob" }.unpaired)

        // Deleting takes the peer, its texts and files, and names the files.
        val files = store.deletePeer(ann)
        assertEquals(listOf(id(2).toList()), files.map { it.toList() })
        assertNull(store.pairSecret(ann))
        assertFalse(store.hasPeer(ann))
        assertEquals(listOf("Bob"), store.conversations().first().map { it.displayName })
        assertEquals(listOf("from Bob"), bodies())
    }

    @Test
    fun conversationsShowTheNewestTextAndUnreadCount() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        assertEquals(listOf("Ann", "Bob"), store.conversations().first().map { it.displayName })

        store.addReceived(bob, id(1), "one", 1)
        store.addReceived(bob, id(2), "two", 2)
        store.queue(bob, id(3), "mine", 3)
        val bobs = store.conversations().first().first()
        assertEquals("Bob", bobs.displayName)
        assertEquals("mine", bobs.lastBody)
        assertTrue(bobs.lastOutgoing)
        assertEquals(2, bobs.unread)

        val ids = store.messagesWith(bob, 10).first().map { it.id }
        store.markRead(bob, ids[0])
        assertEquals(1, store.conversations().first().first().unread)
        store.markRead(bob, ids[2])
        // Reading never goes backwards.
        store.markRead(bob, ids[0])
        assertEquals(0, store.conversations().first().first().unread)

        // Pairing again keeps what was read.
        store.savePeer(bob, ByteArray(32) { 8 }, "Bob")
        assertEquals(0, store.conversations().first().first().unread)
        assertEquals(listOf("one", "two", "mine"), store.messagesWith(bob, 10).first().map { it.body })
        assertEquals(listOf("two", "mine"), store.messagesWith(bob, 2).first().map { it.body })
        assertEquals(emptyList<String>(), store.messagesWith(ann, 10).first().map { it.body })
    }

    @Test
    fun filesMoveThroughTheirStates() = runBlocking {
        store.savePeer(bob, secret, "Bob")
        val hash = ByteArray(32) { 5 }

        // Outgoing: in the outbox until it fails or is delivered.
        store.queueFile(bob, id(1), "photo.jpg", 1000, "image/jpeg", hash, 1)
        store.queueFile(bob, id(2), "notes.txt", 10, "text/plain", hash, 2)
        assertEquals(listOf("photo.jpg", "notes.txt"), store.outbox(bob).first().map { it.body })
        val photo = store.outgoing(bob, id(1))!!.file!!
        assertEquals(1000L, photo.size)
        assertEquals("image/jpeg", photo.mimeType)
        assertArrayEquals(hash, photo.hash)
        store.fileFailed(bob, id(1), outgoing = true, reason = "not enough space")
        store.markDelivered(bob, listOf(id(2)))
        assertEquals(emptyList<String>(), store.outbox(bob).first().map { it.body })
        assertEquals("not enough space", store.outgoing(bob, id(1))!!.file!!.error)

        // Incoming: stored once, and a failed one starts again when offered again.
        store.setAutoAcceptFiles(bob, true)
        assertTrue(store.conversations().first().single().autoAcceptFiles)
        val first = store.offeredFile(bob, id(3), "song.mp3", 500, "audio/mpeg", hash, 3)!!
        assertEquals(FileState.PENDING, first.file!!.state)
        store.fileFailed(bob, id(3), outgoing = false, reason = "arrived damaged")
        val again = store.offeredFile(bob, id(3), "other.mp3", 999, "audio/mpeg", hash, 3)!!
        assertEquals("song.mp3", again.body)
        assertEquals(500L, again.file!!.size)
        val retried = store.messagesWith(bob, 10).first().single { !it.outgoing }.file!!
        assertEquals(FileState.PENDING, retried.state)
        assertNull(retried.error)
        store.fileArrived(bob, id(3))
        assertEquals(FileState.DONE, store.messagesWith(bob, 10).first().single { !it.outgoing }.file!!.state)

        // Without auto-accept, a file awaits the user's answer, given once.
        store.setAutoAcceptFiles(bob, false)
        assertEquals(FileState.AWAITING, store.offeredFile(bob, id(5), "a.pdf", 9, "application/pdf", hash, 5)!!.file!!.state)
        assertEquals(FileState.AWAITING, store.offeredFile(bob, id(5), "a.pdf", 9, "application/pdf", hash, 5)!!.file!!.state)
        assertTrue(store.decideFile(bob, id(5), accept = true))
        assertFalse(store.decideFile(bob, id(5), accept = false))
        assertEquals(FileState.PENDING, store.offeredFile(bob, id(5), "a.pdf", 9, "application/pdf", hash, 5)!!.file!!.state)
        store.offeredFile(bob, id(6), "b.pdf", 9, "application/pdf", hash, 6)
        assertTrue(store.decideFile(bob, id(6), accept = false))
        val declined = store.offeredFile(bob, id(6), "b.pdf", 9, "application/pdf", hash, 6)!!.file!!
        assertEquals(FileState.DECLINED, declined.state)
        assertEquals("declined", declined.error)
        assertTrue(store.addReceived(bob, id(7), "after", 7))
        assertFalse(store.addReceived(bob, id(7), "after", 7))
        assertEquals("b.pdf", store.incoming(bob, id(6))!!.body)
        assertNull(store.incoming(bob, id(1)))
        store.addReceived(bob, id(8), "the files", 8)
        // Pairing again keeps the settings.
        assertTrue(store.conversations().first().single().stayConnected)
        store.setAutoAcceptFiles(bob, true)
        store.setStayConnected(bob, false)
        store.savePeer(bob, secret, "Bob")
        assertTrue(store.conversations().first().single().autoAcceptFiles)
        assertFalse(store.conversations().first().single().stayConnected)
        store.offeredFile(bob, id(9), "c.mp3", 9, "audio/mpeg", hash, 9)
        store.addReceived(bob, id(10), "last", 10)

        val chat = store.conversations().first().single()
        assertEquals("last", chat.lastBody)
        assertFalse(chat.lastFile)
        val song = store.messagesWith(bob, 20).first().single { it.body == "song.mp3" }
        assertEquals("song.mp3", song.body)
        assertTrue(song.file != null)
        assertNull(store.messagesWith(bob, 20).first().last().file)
    }

    @Test
    fun retryingAndDeletingFiles() = runBlocking {
        store.savePeer(bob, secret, "Bob")
        val hash = ByteArray(32) { 6 }
        suspend fun state(outgoing: Boolean, n: Int) =
            store.messagesWith(bob, 20).first().single { it.outgoing == outgoing && it.messageId.contentEquals(id(n)) }.file!!

        // Retry puts a failed file back in the outbox; only a failed one.
        store.queueFile(bob, id(1), "a.bin", 10, "application/octet-stream", hash, 1)
        assertFalse(store.retryFile(bob, id(1)))
        store.fileFailed(bob, id(1), outgoing = true, reason = "not enough space")
        assertEquals(emptyList<String>(), store.outbox(bob).first().map { it.body })
        assertTrue(store.retryFile(bob, id(1)))
        assertEquals(FileState.PENDING, state(true, 1).state)
        assertNull(state(true, 1).error)
        assertEquals(listOf("a.bin"), store.outbox(bob).first().map { it.body })

        // A delivered file keeps its state whatever the other phone says later.
        store.markDelivered(bob, listOf(id(1)))
        store.fileFailed(bob, id(1), outgoing = true, reason = "deleted on the other phone")
        assertEquals(FileState.PENDING, state(true, 1).state)
        assertFalse(store.retryFile(bob, id(1)))

        // Deleting one not yet delivered keeps it in the outbox until the other phone is told.
        store.queueFile(bob, id(2), "b.bin", 10, "application/octet-stream", hash, 2)
        assertTrue(store.deleteFile(bob, id(2), outgoing = true))
        assertEquals(FileState.DELETED, state(true, 2).state)
        assertEquals(listOf("b.bin"), store.outbox(bob).first().map { it.body })
        store.fileFailed(bob, id(2), outgoing = true, reason = "declined")
        assertEquals(FileState.DELETED, state(true, 2).state)
        store.markDelivered(bob, listOf(id(2)))
        assertEquals(emptyList<String>(), store.outbox(bob).first().map { it.body })

        // Incoming: a deleted file stays deleted when offered again.
        store.setAutoAcceptFiles(bob, true)
        store.offeredFile(bob, id(3), "c.bin", 10, "application/octet-stream", hash, 3)
        assertTrue(store.deleteFile(bob, id(3), outgoing = false))
        assertEquals(FileState.DELETED, store.offeredFile(bob, id(3), "c.bin", 10, "application/octet-stream", hash, 3)!!.file!!.state)
        store.fileArrived(bob, id(3))
        assertEquals(FileState.DELETED, state(false, 3).state)

        // The sender withdrawing one: only while it isn't whole here.
        store.offeredFile(bob, id(4), "d.bin", 10, "application/octet-stream", hash, 4)
        store.offeredFile(bob, id(5), "e.bin", 10, "application/octet-stream", hash, 5)
        store.fileArrived(bob, id(5))
        store.fileWithdrawn(bob, id(4), "Deleted by the sender")
        store.fileWithdrawn(bob, id(5), "Deleted by the sender")
        assertEquals(FileState.DELETED, state(false, 4).state)
        assertEquals("Deleted by the sender", state(false, 4).error)
        assertEquals(FileState.DONE, state(false, 5).state)

        // Texts aren't files.
        store.addReceived(bob, id(6), "hello", 6)
        assertFalse(store.deleteFile(bob, id(6), outgoing = false))
        assertFalse(store.deleteFile(bob, id(9), outgoing = true))
    }

    @Test
    fun turningFilesOffStopsThoseUnfinished() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.savePeer(bob, secret, "Bob")
        suspend fun offer(peer: ByteArray, n: Int) =
            store.offeredFile(peer, id(n), "f$n", 10, "a/b", ByteArray(32), 1)!!.file!!.state
        suspend fun state(peer: ByteArray, n: Int) = store.incoming(peer, id(n))!!.file!!.state
        assertTrue(store.allowsFilesIn(ann))
        assertFalse(store.allowsFilesIn(ByteArray(32)))

        assertEquals(FileState.AWAITING, offer(ann, 1))
        offer(bob, 1)
        for (n in 2..4) {
            offer(ann, n)
            store.decideFile(ann, id(n), accept = true)
        }
        store.fileArrived(ann, id(3))
        store.fileFailed(ann, id(4), outgoing = false, reason = "not enough space")
        assertEquals(1, store.awaitingFiles(ann))

        val partial = store.refuseFilesIn(ann, "off").map { it[0].toInt() }
        assertEquals(setOf(2, 4), partial.toSet())
        assertFalse(store.allowsFilesIn(ann))
        assertEquals(
            listOf(FileState.REFUSED, FileState.FAILED, FileState.DONE, FileState.FAILED),
            (1..4).map { state(ann, it) },
        )
        assertEquals(0, store.awaitingFiles(ann))
        // Nothing new is stored, and no answer changes, but a file that is whole still says so.
        suspend fun offerNow(n: Int) = store.offeredFile(ann, id(n), "f$n", 10, "a/b", ByteArray(32), 1)?.file?.state
        assertNull(offerNow(5))
        assertNull(store.incoming(ann, id(5)))
        assertNull(offerNow(1))
        assertEquals(FileState.REFUSED, state(ann, 1))
        assertEquals(FileState.DONE, offerNow(3))
        // Bob's are untouched.
        assertTrue(store.allowsFilesIn(bob))
        assertEquals(FileState.AWAITING, state(bob, 1))

        // On again: what the user never accepted asks again, what they did goes on.
        store.allowFilesIn(ann)
        assertEquals(FileState.AWAITING, offer(ann, 1))
        assertEquals(FileState.PENDING, offer(ann, 2))

        // The other phone's choice shows in the list, until the phones pair again.
        suspend fun refuses() = store.conversations().first().first { it.publicKey.contentEquals(ann) }.refusesFiles
        store.setRefusesFiles(ann, true)
        assertTrue(refuses())
        store.savePeer(ann, secret, "Ann")
        assertFalse(refuses())

        assertTrue(store.hasPairings())
        store.markUnpaired(ann)
        store.markUnpaired(bob)
        assertFalse(store.hasPairings())
    }

    @Test
    fun nothingReadableOnDisk() = runBlocking {
        store.savePeer(ann, secret, "Ann Plaintext")
        store.queue(ann, id(1), "a secret message", 1)
        store.close()
        val files = context.getDatabasePath(NAME).parentFile!!.listFiles { f -> f.name.startsWith(NAME) }!!
        assertTrue(files.any { it.length() > 0 })
        for (file in files) {
            val content = String(file.readBytes(), Charsets.ISO_8859_1)
            for (plain in listOf("SQLite format", "Ann Plaintext", "a secret message", String(secret, Charsets.ISO_8859_1))) {
                assertFalse("${file.name} contains '$plain'", plain in content)
            }
        }
        store = PairlineStore(context, NAME)
    }

    @Test
    fun aLostOrWrongKeyIsAnErrorAndKeepsTheData() = runBlocking {
        store.savePeer(ann, secret, "Ann")
        store.close()
        val key = keyFile().readBytes()

        keyFile().delete()
        store = PairlineStore(context, NAME)
        assertThrows(IOException::class.java) { runBlocking { store.peers().first() } }

        keyFile().writeBytes(KeyWrapper(context).wrap(ByteArray(32) { 7 }))
        store = PairlineStore(context, NAME)
        assertThrows(IOException::class.java) { runBlocking { store.peers().first() } }
        store.close()

        keyFile().writeBytes(key)
        store = PairlineStore(context, NAME)
        assertEquals(1, store.peers().first().size)
    }

    @Test
    fun firstUseFromManyThreadsMakesOneKey() {
        val alias = "pairline-test-${System.nanoTime()}"
        val blobs = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        List(8) { thread { blobs += KeyWrapper(context, alias) { false }.wrap(id(4)) } }.forEach { it.join() }
        assertEquals(8, blobs.size)
        for (blob in blobs) assertArrayEquals(id(4), KeyWrapper(context, alias).unwrap(blob))
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    private companion object {
        const val NAME = "test.db"
    }
}
