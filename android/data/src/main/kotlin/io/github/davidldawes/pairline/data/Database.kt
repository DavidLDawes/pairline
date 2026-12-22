// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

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
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "peers")
internal class PeerEntity(
    @PrimaryKey @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "pair_secret") val pairSecret: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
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

internal class PeerSummary(
    @ColumnInfo(name = "public_key") val publicKey: ByteArray,
    @ColumnInfo(name = "display_name") val displayName: String,
)

@Dao
internal interface PairlineDao {
    /** Without the secrets, which stay in the database until one is needed. */
    @Query("SELECT public_key, display_name FROM peers ORDER BY rowid")
    fun peers(): Flow<List<PeerSummary>>

    // Upsert, not replace: replacing would delete the row, and its messages.
    @Upsert
    suspend fun savePeer(peer: PeerEntity)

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

@Database(entities = [PeerEntity::class, MessageEntity::class], version = 1)
internal abstract class PairlineDatabase : RoomDatabase() {
    abstract fun dao(): PairlineDao
}
