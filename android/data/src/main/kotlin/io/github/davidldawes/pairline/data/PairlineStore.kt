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
    /** The newest message is a file, and [lastBody] its name. */
    val lastFile: Boolean,
    /** Incoming texts newer than the last one [PairlineStore.markRead] was given. */
    val unread: Int,
    /** Files from this peer are accepted without asking. */
    val autoAcceptFiles: Boolean,
    /** Keep this phone awake while this peer is connected. */
    val stayConnected: Boolean,
    /** Take files from this peer at all. */
    val allowFilesIn: Boolean,
    /** The other phone takes no files from this one. */
    val refusesFiles: Boolean,
    /** The other phone deleted the pairing: the chat can be read, but not continued without pairing again. */
    val unpaired: Boolean,
)

/** A paired device with its secret. Wipe [pairSecret] after use. */
class PeerWithSecret(val publicKey: ByteArray, val pairSecret: ByteArray)

/** A stored text or file. [id] rises in the order they were stored on this phone. */
class StoredMessage(
    val id: Long,
    val peerKey: ByteArray,
    val messageId: ByteArray,
    /** The text, or a file's name. */
    val body: String,
    val sentAtMs: Long,
    val outgoing: Boolean,
    val delivered: Boolean,
    /** Null for a text. */
    val file: StoredFile? = null,
)

/** A file's details. [state] is one of [FileState]; [error] says why it failed. */
class StoredFile(val size: Long, val hash: ByteArray, val mimeType: String, val state: Int, val error: String?)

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

    /**
     * The number for the next session this phone starts with [publicKey],
     * stored before it is returned; null if not paired.
     */
    suspend fun nextSession(publicKey: ByteArray): Long? = run { it.nextSession(publicKey) }

    private suspend fun useSessionIn(publicKey: ByteArray, number: Long): Boolean =
        run { it.useSessionIn(publicKey, number) > 0 }

    /** Called by the Rust core like [pairSecret]. If the number can't be stored, the peer gets no answer. */
    override fun isNewSession(peerStatic: ByteArray, number: Long): Boolean = try {
        runBlocking { useSessionIn(peerStatic, number) }
    } catch (e: IOException) {
        Log.w("PairlineStore", "could not store a session number", e)
        false
    }

    /** Every paired device, newest conversation first. */
    fun conversations(): Flow<List<Conversation>> = query { dao ->
        dao.conversations().map { rows ->
            rows.map {
                Conversation(
                    it.publicKey, it.displayName, it.lastBody, it.lastOutgoing == true, it.lastAtMs,
                    it.lastFile == true, it.unread, it.autoAcceptFiles, it.stayConnected, it.allowFilesIn,
                    it.refusesFiles, it.unpaired,
                )
            }
        }
    }

    /** The latest [limit] texts with [peer], oldest first. */
    fun messagesWith(peer: ByteArray, limit: Int): Flow<List<StoredMessage>> =
        query { dao -> dao.messagesWith(peer, limit).map(::toStoredList) }

    /** The user has seen [peer]'s texts up to and including [upTo] (a [StoredMessage.id]). */
    suspend fun markRead(peer: ByteArray, upTo: Long) = run { it.markRead(peer, upTo) }

    /** The latest texts with every peer, oldest first. */
    fun messages(limit: Int): Flow<List<StoredMessage>> = query { dao -> dao.latestMessages(limit).map(::toStoredList) }

    /**
     * Texts and files [peer] hasn't acknowledged, oldest first, updated as they
     * change. Failed files are left out; deleted ones stay until the other
     * phone has been told.
     */
    fun outbox(peer: ByteArray): Flow<List<StoredMessage>> = query { dao -> dao.outbox(peer).map(::toStoredList) }

    /** Queue a text for [peer]; it leaves the outbox once [markDelivered]. */
    suspend fun queue(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long) = run {
        it.add(MessageEntity(peerKey = peer, messageId = messageId, outgoing = true, body = body, sentAtMs = sentAtMs))
    }

    /** Store a text from [peer]. One already stored is ignored: it is a resend. True if it was new. */
    suspend fun addReceived(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long): Boolean =
        run { it.addReceivedText(peer, messageId, body, sentAtMs) }

    /** An incoming file or text, by its ID. */
    suspend fun incoming(peer: ByteArray, messageId: ByteArray): StoredMessage? =
        run { dao -> dao.message(peer, outgoing = false, messageId = messageId)?.let(::toStored) }

    /** Queue a file for [peer], already copied in; it leaves the outbox once delivered or failed. */
    suspend fun queueFile(
        peer: ByteArray,
        messageId: ByteArray,
        name: String,
        size: Long,
        mimeType: String,
        hash: ByteArray,
        sentAtMs: Long,
    ) = run {
        it.add(
            MessageEntity(
                peerKey = peer, messageId = messageId, outgoing = true, body = name, sentAtMs = sentAtMs,
                fileSize = size, fileHash = hash, mimeType = mimeType,
            ),
        )
    }

    /** Show [peer] as [nickname], or by the name it gave at pairing if null. */
    suspend fun setNickname(peer: ByteArray, nickname: String?) = run { it.setNickname(peer, nickname) }

    /** The other phone deleted the pairing: wipe its secret, keep the chat. Pairing again restores it. */
    suspend fun markUnpaired(peer: ByteArray) = run { it.markUnpaired(peer) }

    /** Whether [peer] has a chat here, paired or not. */
    suspend fun hasPeer(peer: ByteArray): Boolean = run { it.hasPeer(peer) }

    /**
     * Delete [peer], its secret and all its texts and files. Returns the IDs
     * of its files, whose stored bytes the caller deletes.
     */
    suspend fun deletePeer(peer: ByteArray): List<ByteArray> = run { it.deletePeer(peer) }

    /** Accept files from [peer] without asking, or ask each time. */
    suspend fun setAutoAcceptFiles(peer: ByteArray, on: Boolean) = run { it.setAutoAcceptFiles(peer, on) }

    /** Whether files from [peer] are taken at all. */
    suspend fun allowsFilesIn(peer: ByteArray): Boolean = run { it.allowFilesIn(peer) ?: false }

    /** Take files from [peer] again, asking or not as [setAutoAcceptFiles] says. */
    suspend fun allowFilesIn(peer: ByteArray) = run { it.setAllowFilesIn(peer, true) }

    /**
     * Take no more files from [peer]. Those not yet whole stop, with [error]
     * for the user; returns the IDs of those that may be here in part, which
     * the caller deletes.
     */
    suspend fun refuseFilesIn(peer: ByteArray, error: String): List<ByteArray> = run { it.refuseFiles(peer, error) }

    /** [peer] says whether it takes files from this phone. */
    suspend fun setRefusesFiles(peer: ByteArray, on: Boolean) = run { it.setRefusesFiles(peer, on) }

    /** How many files from [peer] await the user's answer. */
    suspend fun awaitingFiles(peer: ByteArray): Int = run { it.awaitingFiles(peer) }

    /** Whether any phone is paired, rather than only a chat kept from one that was. */
    suspend fun hasPairings(): Boolean = run { it.hasPairings() }

    /** Keep this phone awake while this peer is connected, or not. */
    suspend fun setStayConnected(peer: ByteArray, on: Boolean) = run { it.setStayConnected(peer, on) }

    /**
     * The user accepts or declines a file awaiting an answer. False if it
     * wasn't awaiting one.
     */
    suspend fun decideFile(peer: ByteArray, messageId: ByteArray, accept: Boolean): Boolean = run {
        val state = if (accept) FileState.PENDING else FileState.DECLINED
        it.decideFile(peer, messageId, state, if (accept) null else "declined") > 0
    }

    /**
     * Store a file [peer] offers, unless stored already, and return what is
     * stored. A new one is accepted if [peer]'s files are auto-accepted, and
     * otherwise awaits the user. A failed one starts again.
     */
    suspend fun offeredFile(
        peer: ByteArray,
        messageId: ByteArray,
        name: String,
        size: Long,
        mimeType: String,
        hash: ByteArray,
        sentAtMs: Long,
    ): StoredMessage = run { toStored(it.offeredFile(peer, messageId, name, sentAtMs, size, hash, mimeType)) }

    /** An incoming file is complete and checked. */
    suspend fun fileArrived(peer: ByteArray, messageId: ByteArray) =
        run { it.setFileState(peer, outgoing = false, messageId = messageId, state = FileState.DONE, error = null) }

    /** A file can't be transferred; an outgoing one leaves the outbox. */
    suspend fun fileFailed(peer: ByteArray, messageId: ByteArray, outgoing: Boolean, reason: String) =
        run { it.setFileState(peer, outgoing, messageId, FileState.FAILED, reason) }

    /**
     * The user deleted a file; the caller deletes its bytes. An outgoing one not
     * yet delivered stays in the outbox until [markDelivered], so the other
     * phone can be told. False if there was no such file.
     */
    suspend fun deleteFile(peer: ByteArray, messageId: ByteArray, outgoing: Boolean): Boolean =
        run { it.deleteFile(peer, outgoing, messageId) > 0 }

    /** The sender deleted an incoming file before it was whole here. */
    suspend fun fileWithdrawn(peer: ByteArray, messageId: ByteArray, reason: String) =
        run { it.withdrawFile(peer, messageId, reason) }

    /** Offer a failed outgoing file again: it goes back into the outbox. False if it hadn't failed. */
    suspend fun retryFile(peer: ByteArray, messageId: ByteArray): Boolean = run { it.retryFile(peer, messageId) > 0 }

    /** An outgoing file, or text, by its ID. */
    suspend fun outgoing(peer: ByteArray, messageId: ByteArray): StoredMessage? =
        run { dao -> dao.message(peer, outgoing = true, messageId = messageId)?.let(::toStored) }

    /** Record [peer]'s acknowledgements. IDs that aren't ours are ignored. */
    suspend fun markDelivered(peer: ByteArray, messageIds: List<ByteArray>) =
        run { dao -> messageIds.forEach { dao.markDelivered(peer, it) } }

    /** For tests. */
    internal fun close() = database.close()

    private fun toStoredList(rows: List<MessageEntity>) = rows.map(::toStored)

    private fun toStored(it: MessageEntity) = StoredMessage(
        it.id, it.peerKey, it.messageId, it.body, it.sentAtMs, it.outgoing, it.delivered,
        it.fileSize?.let { size -> StoredFile(size, it.fileHash ?: ByteArray(0), it.mimeType.orEmpty(), it.fileState, it.fileError) },
    )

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
            val file = AtomicFile(File(dir, "$name.key${KeyWrapper.FILE_SUFFIX}"))
            if (file.baseFile.exists()) return wrapper.unwrap(file.readFully())
            if (context.getDatabasePath(name).exists()) throw IOException("the database key is missing")
            val key = ByteArray(KEY_LEN).also(SecureRandom()::nextBytes)
            // Before the file exists, which would look like one that needs the old Keystore key.
            val wrapped = wrapper.wrap(key)
            val stream = file.startWrite()
            try {
                stream.write(wrapped)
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
