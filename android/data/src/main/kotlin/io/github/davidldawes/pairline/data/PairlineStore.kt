// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import android.database.SQLException
import android.util.AtomicFile
import android.util.Log
import androidx.room3.Room
import io.github.davidldawes.pairline.core.PeerStore
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.driver.SQLCipherDriver

/** A paired device, without its secret. */
class PairedPeer(val publicKey: ByteArray, val displayName: String)

/** A paired device and its newest text, if any, for the list of chats. */
class Conversation(
    val publicKey: ByteArray,
    val displayName: String,
    val lastBody: String?,
    val lastOutgoing: Boolean,
    val lastAtMs: Long?,
    /** Incoming texts newer than the last one [PairlineStore.markRead] was given. */
    val unread: Int,
)

/** A paired device with its secret. Wipe [pairSecret] after use. */
class PeerWithSecret(val publicKey: ByteArray, val pairSecret: ByteArray)

/** A stored text. [id] rises in the order texts were stored on this phone. */
class StoredMessage(
    val id: Long,
    val peerKey: ByteArray,
    val messageId: ByteArray,
    val body: String,
    val sentAtMs: Long,
    val outgoing: Boolean,
    val delivered: Boolean,
)

/**
 * Paired devices, texts and the outbox, in one SQLCipher database.
 *
 * The database key is 32 random bytes, kept on disk only as a [KeyWrapper]
 * blob. It stays in memory while the database is open. Every failure, the
 * Keystore's included, arrives as an [IOException].
 *
 * [get] shares one instance across the process, so that every change reaches
 * every flow. It is never closed; SQLite copes with the process just ending.
 */
class PairlineStore internal constructor(context: Context, name: String) : PeerStore {
    private val database by lazy { open(context.applicationContext, name) }

    fun peers(): Flow<List<PairedPeer>> = query { dao ->
        dao.peers().map { rows -> rows.map { PairedPeer(it.publicKey, it.displayName) } }
    }

    /** Add a peer, or update the pairing with one already known and keep its texts. */
    suspend fun savePeer(publicKey: ByteArray, pairSecret: ByteArray, displayName: String) {
        require(publicKey.size == KEY_LEN && pairSecret.size == KEY_LEN) { "keys must be $KEY_LEN bytes" }
        run { it.savePeer(publicKey, pairSecret, displayName) }
    }

    /** Every paired device, oldest first, for discovery tags. Wipe the secrets after use. */
    suspend fun peerSecrets(): List<PeerWithSecret> =
        run { dao -> dao.peerSecrets().map { PeerWithSecret(it.publicKey, it.pairSecret) } }

    /** Wipe the result after use. */
    suspend fun findPairSecret(publicKey: ByteArray): ByteArray? = run { it.pairSecret(publicKey) }

    /** Called by the Rust core, off the main thread, when a peer connects. Must not throw. */
    override fun pairSecret(peerStatic: ByteArray): ByteArray? = try {
        runBlocking { findPairSecret(peerStatic) }
    } catch (e: IOException) {
        Log.w("PairlineStore", "could not look up a paired device", e)
        null
    }

    /** Every paired device, newest conversation first. */
    fun conversations(): Flow<List<Conversation>> = query { dao ->
        dao.conversations().map { rows ->
            rows.map { Conversation(it.publicKey, it.displayName, it.lastBody, it.lastOutgoing == true, it.lastAtMs, it.unread) }
        }
    }

    /** The latest [limit] texts with [peer], oldest first. */
    fun messagesWith(peer: ByteArray, limit: Int): Flow<List<StoredMessage>> =
        query { dao -> dao.messagesWith(peer, limit).map(::toStored) }

    /** The user has seen [peer]'s texts up to and including [upTo] (a [StoredMessage.id]). */
    suspend fun markRead(peer: ByteArray, upTo: Long) = run { it.markRead(peer, upTo) }

    /** The latest texts with every peer, oldest first. */
    fun messages(limit: Int): Flow<List<StoredMessage>> = query { dao -> dao.latestMessages(limit).map(::toStored) }

    /** Texts [peer] hasn't acknowledged, oldest first, updated as they change. */
    fun outbox(peer: ByteArray): Flow<List<StoredMessage>> = query { dao -> dao.outbox(peer).map(::toStored) }

    /** Queue a text for [peer]; it leaves the outbox once [markDelivered]. */
    suspend fun queue(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long) = run {
        it.add(MessageEntity(peerKey = peer, messageId = messageId, outgoing = true, body = body, sentAtMs = sentAtMs))
    }

    /** Store a text from [peer]. One already stored is ignored: it is a resend. */
    suspend fun addReceived(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long) =
        run { it.addReceived(peer, messageId, body, sentAtMs) }

    /** Record [peer]'s acknowledgements. IDs that aren't ours are ignored. */
    suspend fun markDelivered(peer: ByteArray, messageIds: List<ByteArray>) =
        run { dao -> messageIds.forEach { dao.markDelivered(peer, it) } }

    /** For tests. */
    internal fun close() = database.close()

    private fun toStored(rows: List<MessageEntity>) = rows.map {
        StoredMessage(it.id, it.peerKey, it.messageId, it.body, it.sentAtMs, it.outgoing, it.delivered)
    }

    private suspend fun <T> run(block: suspend (PairlineDao) -> T): T = withContext(Dispatchers.IO) {
        try {
            block(database.dao())
        } catch (e: Exception) {
            throw storageFailure(e)
        }
    }

    private fun <T> query(block: (PairlineDao) -> Flow<T>): Flow<T> =
        flow { emitAll(block(database.dao())) }.catch { throw storageFailure(it) }.flowOn(Dispatchers.IO)

    private fun storageFailure(e: Throwable): Throwable = when (e) {
        is GeneralSecurityException, is SQLException -> IOException("this phone's secure storage failed", e)
        else -> e
    }

    companion object {
        private const val KEY_LEN = 32
        private var shared: PairlineStore? = null

        @Synchronized
        fun get(context: Context): PairlineStore =
            shared ?: PairlineStore(context.applicationContext, "pairline.db").also { shared = it }

        private fun open(context: Context, name: String): PairlineDatabase {
            System.loadLibrary("sqlcipher")
            // Pairings from before the database; unreadable to this version.
            File(context.noBackupFilesDir, "peers").deleteRecursively()
            val key = loadOrCreateKey(context, name)
            // The x'..' form is a raw key. Anything else would go through
            // PBKDF2, which is slow and adds nothing to a random key.
            val raw = ByteArray(2 * KEY_LEN + 3)
            raw[0] = 'x'.code.toByte()
            raw[1] = '\''.code.toByte()
            for (i in key.indices) {
                raw[2 + 2 * i] = HEX[(key[i].toInt() shr 4) and 0xf].code.toByte()
                raw[3 + 2 * i] = HEX[key[i].toInt() and 0xf].code.toByte()
            }
            raw[raw.size - 1] = '\''.code.toByte()
            key.fill(0)
            // The default handler deletes a database it can't read, and a wrong
            // key looks the same as a damaged file. Leave it to fail instead.
            val keepFile = DatabaseErrorHandler { _, _ -> Log.e("PairlineStore", "the database can't be read") }
            return Room.databaseBuilder(context, PairlineDatabase::class.java, context.getDatabasePath(name).absolutePath)
                .setDriver(SQLCipherDriver(raw, null, keepFile))
                .build()
        }

        /** Written atomically, and before the database exists: losing it loses the database. */
        private fun loadOrCreateKey(context: Context, name: String): ByteArray {
            val wrapper = KeyWrapper(context)
            val dir = File(context.noBackupFilesDir, "keys").apply { mkdirs() }
            val file = AtomicFile(File(dir, "$name.key.wrapped"))
            if (file.baseFile.exists()) return wrapper.unwrap(file.readFully())
            if (context.getDatabasePath(name).exists()) throw IOException("the database key is missing")
            val key = ByteArray(KEY_LEN).also(SecureRandom()::nextBytes)
            val stream = file.startWrite()
            try {
                stream.write(wrapper.wrap(key))
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
            return key
        }

        private const val HEX = "0123456789abcdef"
    }
}
