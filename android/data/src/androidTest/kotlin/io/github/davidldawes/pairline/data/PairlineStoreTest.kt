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
        List(8) { thread { blobs += KeyWrapper(context, alias).wrap(id(4)) } }.forEach { it.join() }
        assertEquals(8, blobs.size)
        for (blob in blobs) assertArrayEquals(id(4), KeyWrapper(context, alias).unwrap(blob))
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    private companion object {
        const val NAME = "test.db"
    }
}
