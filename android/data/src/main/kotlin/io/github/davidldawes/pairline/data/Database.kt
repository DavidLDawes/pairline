// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import androidx.room3.AutoMigration
import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.Transaction
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "peers")
internal class PeerEntity(
    @PrimaryKey @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "pair_secret") val pairSecret: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
    /** The newest incoming text the user has seen (a [MessageEntity.id]); added in version 2. */
    @ColumnInfo(name = "last_read_id", defaultValue = "0") val lastReadId: Long = 0,
    /** Accept files from this peer without asking; added in version 4. */
    @ColumnInfo(name = "auto_accept_files", defaultValue = "0") val autoAcceptFiles: Boolean = false,
    /** The user's name for this phone, shown instead of [displayName]; added in version 5. */
    @ColumnInfo(name = "nickname") val nickname: String? = null,
    /** The other phone deleted the pairing and [pairSecret] is wiped; added in version 5. */
    @ColumnInfo(name = "unpaired", defaultValue = "0") val unpaired: Boolean = false,
    /** Keep this phone awake while this peer is connected; added in version 6. */
    @ColumnInfo(name = "stay_connected", defaultValue = "1") val stayConnected: Boolean = true,
    /** Take files from this peer at all; added in version 7. */
    @ColumnInfo(name = "allow_files_in", defaultValue = "1") val allowFilesIn: Boolean = true,
    /** The other phone last said it takes no files from this one; added in version 7. */
    @ColumnInfo(name = "refuses_files", defaultValue = "0") val refusesFiles: Boolean = false,
    /** The number of the last session this phone started with this peer since pairing; added in version 8. */
    @ColumnInfo(name = "last_session_out", defaultValue = "0") val lastSessionOut: Long = 0,
    /** The highest session number this peer has used since pairing; added in version 8. */
    @ColumnInfo(name = "last_session_in", defaultValue = "0") val lastSessionIn: Long = 0,
)

/**
 * A text or file in either direction. [id] is the order it was stored on this
 * phone. A file has a [fileSize] (columns added in version 3), and its
 * [body] is the file name.
 */
@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = PeerEntity::class,
            parentColumns = ["public_key"],
            childColumns = ["peer_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    // The sender picks the ID and resends with the same one, so this is what
    // makes a repeat harmless.
    indices = [Index("peer_key", "outgoing", "message_id", unique = true)],
)
internal class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "peer_key") val peerKey: ByteArray,
    @ColumnInfo(name = "message_id") val messageId: ByteArray,
    val outgoing: Boolean,
    val body: String,
    @ColumnInfo(name = "sent_at_ms") val sentAtMs: Long,
    /** Outgoing only: the other phone has acknowledged it. */
    val delivered: Boolean = false,
    @ColumnInfo(name = "file_size") val fileSize: Long? = null,
    @ColumnInfo(name = "file_hash") val fileHash: ByteArray? = null,
    @ColumnInfo(name = "mime_type") val mimeType: String? = null,
    /** One of [FileState]. */
    @ColumnInfo(name = "file_state", defaultValue = "0") val fileState: Int = FileState.PENDING,
    @ColumnInfo(name = "file_error") val fileError: String? = null,
)

internal class PeerSecretRow(
    @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "pair_secret") val pairSecret: ByteArray,
)

/** A paired peer with its newest text, for the list of chats. */
internal class ConversationRow(
    @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "last_body") val lastBody: String?,
    @ColumnInfo(name = "last_outgoing") val lastOutgoing: Boolean?,
    @ColumnInfo(name = "last_at") val lastAtMs: Long?,
    @ColumnInfo(name = "last_file") val lastFile: Boolean?,
    val unread: Int,
    @ColumnInfo(name = "auto_accept_files") val autoAcceptFiles: Boolean,
    @ColumnInfo(name = "stay_connected") val stayConnected: Boolean,
    @ColumnInfo(name = "allow_files_in") val allowFilesIn: Boolean,
    @ColumnInfo(name = "refuses_files") val refusesFiles: Boolean,
    val unpaired: Boolean,
)

internal class PeerSummary(
    @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
)

@Dao
internal interface PairlineDao {
    /** Without the secrets, which stay in the database until one is needed. Not the unpaired. */
    @Query("SELECT public_key, COALESCE(nickname, display_name) AS display_name FROM peers WHERE unpaired = 0 ORDER BY rowid")
    fun peers(): Flow<List<PeerSummary>>

    // Not REPLACE, which would delete the row and so its messages, and not
    // @Upsert, which would reset what the user has read.
    @Query(
        "INSERT INTO peers (public_key, pair_secret, display_name) VALUES (:publicKey, :pairSecret, :displayName) " +
            "ON CONFLICT (public_key) DO UPDATE SET pair_secret = excluded.pair_secret, " +
            "display_name = excluded.display_name, unpaired = 0, refuses_files = 0, " +
            "last_session_out = 0, last_session_in = 0",
    )
    suspend fun savePeer(publicKey: ByteArray, pairSecret: ByteArray, displayName: String)

    /** Newest conversation first; peers with no texts last, oldest pairing first. */
    @Query(
        "SELECT p.public_key, COALESCE(p.nickname, p.display_name) AS display_name, p.auto_accept_files, p.stay_connected, p.allow_files_in, p.refuses_files, p.unpaired, m.body AS last_body, m.outgoing AS last_outgoing, " +
            "m.sent_at_ms AS last_at, m.file_size IS NOT NULL AS last_file, (SELECT COUNT(*) FROM messages u WHERE u.peer_key = p.public_key " +
            "AND u.outgoing = 0 AND u.id > p.last_read_id) AS unread FROM peers p " +
            "LEFT JOIN messages m ON m.id = (SELECT MAX(id) FROM messages x WHERE x.peer_key = p.public_key) " +
            "ORDER BY m.id IS NULL, m.id DESC, p.rowid",
    )
    fun conversations(): Flow<List<ConversationRow>>

    @Query("SELECT * FROM (SELECT * FROM messages WHERE peer_key = :peer ORDER BY id DESC LIMIT :limit) ORDER BY id")
    fun messagesWith(peer: ByteArray, limit: Int): Flow<List<MessageEntity>>

    @Query("UPDATE peers SET last_read_id = :upTo WHERE public_key = :peer AND last_read_id < :upTo")
    suspend fun markRead(peer: ByteArray, upTo: Long)

    @Query("SELECT public_key, pair_secret FROM peers WHERE unpaired = 0 ORDER BY rowid")
    suspend fun peerSecrets(): List<PeerSecretRow>

    @Query("SELECT pair_secret FROM peers WHERE public_key = :publicKey AND unpaired = 0")
    suspend fun pairSecret(publicKey: ByteArray): ByteArray?

    @Query("UPDATE peers SET last_session_out = last_session_out + 1 WHERE public_key = :peer AND unpaired = 0")
    suspend fun raiseSessionOut(peer: ByteArray)

    @Query("SELECT last_session_out FROM peers WHERE public_key = :peer AND unpaired = 0")
    suspend fun lastSessionOut(peer: ByteArray): Long?

    /** The number for a new session with [peer], never given out before; null if not paired. */
    @Transaction
    suspend fun nextSession(peer: ByteArray): Long? {
        raiseSessionOut(peer)
        return lastSessionOut(peer)
    }

    /** Compares and stores in one statement: of two connections with one number, only one gets 1. */
    @Query(
        "UPDATE peers SET last_session_in = :number " +
            "WHERE public_key = :peer AND unpaired = 0 AND last_session_in < :number",
    )
    suspend fun useSessionIn(peer: ByteArray, number: Long): Int

    @Query("UPDATE peers SET nickname = :nickname WHERE public_key = :peer")
    suspend fun setNickname(peer: ByteArray, nickname: String?)

    /** Keep the chat, but nothing that could connect. */
    @Query("SELECT EXISTS (SELECT 1 FROM peers WHERE unpaired = 0)")
    suspend fun hasPairings(): Boolean

    @Query("SELECT EXISTS (SELECT 1 FROM peers WHERE public_key = :peer)")
    suspend fun hasPeer(peer: ByteArray): Boolean

    @Query("UPDATE peers SET unpaired = 1, pair_secret = zeroblob(32) WHERE public_key = :peer")
    suspend fun markUnpaired(peer: ByteArray)

    @Query("SELECT message_id FROM messages WHERE peer_key = :peer AND file_size IS NOT NULL")
    suspend fun fileIds(peer: ByteArray): List<ByteArray>

    @Query("DELETE FROM messages WHERE peer_key = :peer")
    suspend fun deleteMessages(peer: ByteArray)

    @Query("DELETE FROM peers WHERE public_key = :peer")
    suspend fun deletePeerRow(peer: ByteArray)

    /** Delete a peer and its texts and files; returns the files' IDs, whose bytes the caller deletes. */
    @Transaction
    suspend fun deletePeer(peer: ByteArray): List<ByteArray> {
        val files = fileIds(peer)
        deleteMessages(peer)
        deletePeerRow(peer)
        return files
    }

    @Query("SELECT * FROM (SELECT * FROM messages ORDER BY id DESC LIMIT :limit) ORDER BY id")
    fun latestMessages(limit: Int): Flow<List<MessageEntity>>

    @Query(
        "SELECT * FROM messages WHERE peer_key = :peer AND outgoing = 1 AND delivered = 0 " +
            "AND file_state != ${FileState.FAILED} ORDER BY id",
    )
    fun outbox(peer: ByteArray): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE peer_key = :peer AND outgoing = :outgoing AND message_id = :messageId")
    suspend fun message(peer: ByteArray, outgoing: Boolean, messageId: ByteArray): MessageEntity?

    @Query(
        "INSERT OR IGNORE INTO messages (peer_key, message_id, outgoing, body, sent_at_ms, delivered, " +
            "file_size, file_hash, mime_type, file_state) " +
            "VALUES (:peer, :messageId, 0, :name, :sentAtMs, 0, :size, :hash, :mimeType, :state)",
    )
    suspend fun addReceivedFile(
        peer: ByteArray,
        messageId: ByteArray,
        name: String,
        sentAtMs: Long,
        size: Long,
        hash: ByteArray,
        mimeType: String,
        state: Int,
    )

    /** True if the text is new, false if it was stored already. */
    @Transaction
    suspend fun addReceivedText(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long): Boolean {
        if (message(peer, outgoing = false, messageId = messageId) != null) return false
        addReceived(peer, messageId, body, sentAtMs)
        return true
    }

    @Query("SELECT auto_accept_files FROM peers WHERE public_key = :peer")
    suspend fun autoAcceptFiles(peer: ByteArray): Boolean?

    @Query("UPDATE peers SET auto_accept_files = :on WHERE public_key = :peer")
    suspend fun setAutoAcceptFiles(peer: ByteArray, on: Boolean)

    @Query("UPDATE peers SET stay_connected = :on WHERE public_key = :peer")
    suspend fun setStayConnected(peer: ByteArray, on: Boolean)

    @Query("SELECT allow_files_in FROM peers WHERE public_key = :peer")
    suspend fun allowFilesIn(peer: ByteArray): Boolean?

    @Query("UPDATE peers SET allow_files_in = :on WHERE public_key = :peer")
    suspend fun setAllowFilesIn(peer: ByteArray, on: Boolean)

    @Query("UPDATE peers SET refuses_files = :on WHERE public_key = :peer AND refuses_files != :on")
    suspend fun setRefusesFiles(peer: ByteArray, on: Boolean)

    @Query(
        "SELECT message_id FROM messages WHERE peer_key = :peer AND outgoing = 0 AND file_size IS NOT NULL " +
            "AND file_state IN (${FileState.PENDING}, ${FileState.FAILED})",
    )
    suspend fun unfinishedFiles(peer: ByteArray): List<ByteArray>

    @Query(
        "UPDATE messages SET file_error = :error, " +
            "file_state = CASE file_state WHEN ${FileState.AWAITING} THEN ${FileState.REFUSED} ELSE ${FileState.FAILED} END " +
            "WHERE peer_key = :peer AND outgoing = 0 AND file_size IS NOT NULL " +
            "AND file_state IN (${FileState.PENDING}, ${FileState.AWAITING})",
    )
    suspend fun stopIncomingFiles(peer: ByteArray, error: String)

    /** Take no more files from a peer; returns the IDs of those that may be here in part. */
    @Transaction
    suspend fun refuseFiles(peer: ByteArray, error: String): List<ByteArray> {
        setAllowFilesIn(peer, false)
        val unfinished = unfinishedFiles(peer)
        stopIncomingFiles(peer, error)
        return unfinished
    }

    @Query(
        "SELECT COUNT(*) FROM messages WHERE peer_key = :peer AND outgoing = 0 AND file_state = ${FileState.AWAITING}",
    )
    suspend fun awaitingFiles(peer: ByteArray): Int

    /** The user's answer to an incoming file; only a file still awaiting one changes. */
    @Query(
        "UPDATE messages SET file_state = :state, file_error = :error WHERE peer_key = :peer AND outgoing = 0 " +
            "AND message_id = :messageId AND file_state = ${FileState.AWAITING}",
    )
    suspend fun decideFile(peer: ByteArray, messageId: ByteArray, state: Int, error: String?): Int

    /** A file delivered already keeps its state, whatever the other phone says later. */
    @Query(
        "UPDATE messages SET file_state = :state, file_error = :error " +
            "WHERE peer_key = :peer AND outgoing = :outgoing AND message_id = :messageId AND file_size IS NOT NULL " +
            "AND file_state != ${FileState.DELETED} AND (outgoing = 0 OR delivered = 0)",
    )
    suspend fun setFileState(peer: ByteArray, outgoing: Boolean, messageId: ByteArray, state: Int, error: String?)

    /**
     * Store an incoming file's offer unless it is stored already: accepted if
     * the peer's files are auto-accepted, otherwise awaiting the user. A
     * failed one, which the user accepted before, starts again; one refused
     * while files were off is treated as new. Null, storing nothing, if the
     * peer's files are off, unless this one has its final answer already.
     */
    @Transaction
    suspend fun offeredFile(
        peer: ByteArray,
        messageId: ByteArray,
        name: String,
        sentAtMs: Long,
        size: Long,
        hash: ByteArray,
        mimeType: String,
    ): MessageEntity? {
        val known = message(peer, outgoing = false, messageId = messageId)
        val settled = known?.fileSize != null && known.fileState in FileState.SETTLED
        if (!settled && allowFilesIn(peer) != true) return null
        val state = if (autoAcceptFiles(peer) == true) FileState.PENDING else FileState.AWAITING
        addReceivedFile(peer, messageId, name, sentAtMs, size, hash, mimeType, state)
        val stored = message(peer, outgoing = false, messageId = messageId)!!
        if (stored.fileState == FileState.FAILED || stored.fileState == FileState.REFUSED) {
            val again = if (stored.fileState == FileState.FAILED) FileState.PENDING else state
            setFileState(peer, outgoing = false, messageId = messageId, state = again, error = null)
            return message(peer, outgoing = false, messageId = messageId)
        }
        return stored
    }

    @Query(
        "UPDATE messages SET file_state = ${FileState.DELETED}, file_error = NULL " +
            "WHERE peer_key = :peer AND outgoing = :outgoing AND message_id = :messageId AND file_size IS NOT NULL",
    )
    suspend fun deleteFile(peer: ByteArray, outgoing: Boolean, messageId: ByteArray): Int

    /** The sender deleted an incoming file; one already whole here is kept. */
    @Query(
        "UPDATE messages SET file_state = ${FileState.DELETED}, file_error = :reason " +
            "WHERE peer_key = :peer AND outgoing = 0 AND message_id = :messageId AND file_size IS NOT NULL " +
            "AND file_state IN (${FileState.PENDING}, ${FileState.AWAITING}, ${FileState.FAILED}, ${FileState.REFUSED})",
    )
    suspend fun withdrawFile(peer: ByteArray, messageId: ByteArray, reason: String): Int

    @Query(
        "UPDATE messages SET file_state = ${FileState.PENDING}, file_error = NULL " +
            "WHERE peer_key = :peer AND outgoing = 1 AND message_id = :messageId AND delivered = 0 " +
            "AND file_state = ${FileState.FAILED}",
    )
    suspend fun retryFile(peer: ByteArray, messageId: ByteArray): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun add(message: MessageEntity)

    @Query(
        "INSERT OR IGNORE INTO messages (peer_key, message_id, outgoing, body, sent_at_ms, delivered) " +
            "VALUES (:peer, :messageId, 0, :body, :sentAtMs, 0)",
    )
    suspend fun addReceived(peer: ByteArray, messageId: ByteArray, body: String, sentAtMs: Long)

    @Query("UPDATE messages SET delivered = 1 WHERE peer_key = :peer AND outgoing = 1 AND message_id = :messageId")
    suspend fun markDelivered(peer: ByteArray, messageId: ByteArray)
}

/**
 * Where a file stands. [PENDING]: accepted, moving or waiting to. An outgoing
 * file that arrived is also [MessageEntity.delivered]. [AWAITING] and
 * [DECLINED] are for incoming files the user must accept (version 4).
 * [DELETED]: its bytes are gone and the row stays, so a repeated offer is
 * refused; an outgoing one is [MessageEntity.delivered] once the other phone
 * has been told. [REFUSED]: an incoming one was awaiting the user when they
 * turned files from that peer off.
 */
object FileState {
    const val PENDING = 0
    const val DONE = 1
    const val FAILED = 2
    const val AWAITING = 3
    const val DECLINED = 4
    const val DELETED = 5
    const val REFUSED = 6

    /** Those of an incoming file that offering it again doesn't change. */
    internal val SETTLED = setOf(DONE, DECLINED, DELETED)
}

@Database(
    entities = [PeerEntity::class, MessageEntity::class],
    version = 8,
    autoMigrations = [
        AutoMigration(from = 1, to = 2, spec = MarkExistingRead::class),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
        AutoMigration(from = 7, to = 8),
    ],
)
internal abstract class PairlineDatabase : RoomDatabase() {
    abstract fun dao(): PairlineDao
}

/** Version 2 counts unread texts. Those from before it count as read. */
internal class MarkExistingRead : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(
            "UPDATE peers SET last_read_id = " +
                "COALESCE((SELECT MAX(id) FROM messages WHERE peer_key = peers.public_key), 0)",
        )
    }
}
