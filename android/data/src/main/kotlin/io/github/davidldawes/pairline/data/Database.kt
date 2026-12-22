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
)

/** A text in either direction. [id] is the order it was stored on this phone. */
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
    val unread: Int,
)

internal class PeerSummary(
    @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
)

@Dao
internal interface PairlineDao {
    /** Without the secrets, which stay in the database until one is needed. */
    @Query("SELECT public_key, display_name FROM peers ORDER BY rowid")
    fun peers(): Flow<List<PeerSummary>>

    // Not REPLACE, which would delete the row and so its messages, and not
    // @Upsert, which would reset what the user has read.
    @Query(
        "INSERT INTO peers (public_key, pair_secret, display_name) VALUES (:publicKey, :pairSecret, :displayName) " +
            "ON CONFLICT (public_key) DO UPDATE SET pair_secret = excluded.pair_secret, display_name = excluded.display_name",
    )
    suspend fun savePeer(publicKey: ByteArray, pairSecret: ByteArray, displayName: String)

    /** Newest conversation first; peers with no texts last, oldest pairing first. */
    @Query(
        "SELECT p.public_key, p.display_name, m.body AS last_body, m.outgoing AS last_outgoing, " +
            "m.sent_at_ms AS last_at, (SELECT COUNT(*) FROM messages u WHERE u.peer_key = p.public_key " +
            "AND u.outgoing = 0 AND u.id > p.last_read_id) AS unread FROM peers p " +
            "LEFT JOIN messages m ON m.id = (SELECT MAX(id) FROM messages x WHERE x.peer_key = p.public_key) " +
            "ORDER BY m.id IS NULL, m.id DESC, p.rowid",
    )
    fun conversations(): Flow<List<ConversationRow>>

    @Query("SELECT * FROM (SELECT * FROM messages WHERE peer_key = :peer ORDER BY id DESC LIMIT :limit) ORDER BY id")
    fun messagesWith(peer: ByteArray, limit: Int): Flow<List<MessageEntity>>

    @Query("UPDATE peers SET last_read_id = :upTo WHERE public_key = :peer AND last_read_id < :upTo")
    suspend fun markRead(peer: ByteArray, upTo: Long)

    @Query("SELECT public_key, pair_secret FROM peers ORDER BY rowid")
    suspend fun peerSecrets(): List<PeerSecretRow>

    @Query("SELECT pair_secret FROM peers WHERE public_key = :publicKey")
    suspend fun pairSecret(publicKey: ByteArray): ByteArray?

    @Query("SELECT * FROM (SELECT * FROM messages ORDER BY id DESC LIMIT :limit) ORDER BY id")
    fun latestMessages(limit: Int): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE peer_key = :peer AND outgoing = 1 AND delivered = 0 ORDER BY id")
    fun outbox(peer: ByteArray): Flow<List<MessageEntity>>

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

@Database(
    entities = [PeerEntity::class, MessageEntity::class],
    version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2, spec = MarkExistingRead::class)],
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
