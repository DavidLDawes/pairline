// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.FileHasher
import io.github.davidldawes.pairline.core.Incoming
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A file on offer. [id] is its 16-byte offer ID, also its message ID; [hash] is BLAKE3-256. */
class FileOffer(
    val id: ByteArray,
    val name: String,
    val size: Long,
    val mimeType: String,
    val hash: ByteArray,
    val sentAtMs: Long,
)

/** Where an incoming file stands with the app. */
enum class OfferStatus {
    /** Accepted: take it, or the rest of it. */
    ACCEPTED,

    /** Stored whole already. */
    COMPLETE,

    /** The user hasn't answered yet; see [FileExchange.approved]. */
    AWAITING,
    DECLINED,

    /** The user deleted it here. */
    DELETED,
}

/** What the app has stored about an incoming file. */
class StoredIncoming(val size: Long, val hash: ByteArray, val status: OfferStatus)

/** The app's record of files, in its database. The bytes live in a [FileSpool]. */
interface FileLedger {
    /**
     * Record an incoming offer unless one with its ID is stored; return what
     * is stored. A new one is accepted or awaits the user, as the app decides.
     * A failed one starts again.
     */
    suspend fun offered(peer: ByteArray, offer: FileOffer): StoredIncoming

    /** An incoming file is complete and checked. */
    suspend fun arrived(peer: ByteArray, id: ByteArray)

    /** A file in either direction can't be transferred; [reason] is for the user. */
    suspend fun failed(peer: ByteArray, id: ByteArray, outgoing: Boolean, reason: String)

    /** An outgoing file not yet delivered, failed or deleted, or null. */
    suspend fun outgoing(peer: ByteArray, id: ByteArray): FileOffer?

    /** The sender deleted an incoming file before it was whole here. */
    suspend fun withdrawn(peer: ByteArray, id: ByteArray)
}

/**
 * App-private folders for file bytes, one folder per file named by its ID.
 * Names from the other phone go through [safeFileName] before use.
 */
class FileSpool(private val root: File) {
    /** This phone's copy of a file it sends, made when the user picks it. */
    fun sent(id: ByteArray, name: String) = File(root, "sent/${id.toHex()}/${safeFileName(name)}")

    fun received(id: ByteArray, name: String) = File(root, "received/${id.toHex()}/${safeFileName(name)}")

    internal fun partial(id: ByteArray) = File(root, "partial/${id.toHex()}")

    /** Delete whatever is kept of the file [id]: sent, received or partly received. Blocks. */
    fun delete(id: ByteArray) {
        val hex = id.toHex()
        listOf("sent/$hex", "received/$hex", "partial/$hex").forEach { File(root, it).deleteRecursively() }
    }

    /** Bytes free where files go. */
    fun usableSpace(): Long = root.apply { mkdirs() }.usableSpace

    /**
     * Copy [input] into this phone's copy of an outgoing file, hashing it on
     * the way. Returns the size and the hash. A failed copy leaves nothing.
     */
    fun import(input: InputStream, id: ByteArray, name: String): Pair<Long, ByteArray> {
        val target = sent(id, name)
        target.parentFile!!.mkdirs()
        try {
            val hasher = FileHasher()
            var size = 0L
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    hasher.update(buffer.copyOf(n))
                    size += n
                }
            }
            return size to hasher.use { it.finish() }
        } catch (e: IOException) {
            target.parentFile!!.deleteRecursively()
            throw e
        }
    }

    companion object {
        /** Bytes per chunk, the most a `FileChunk` may carry. */
        const val CHUNK = 60 * 1024
    }
}

/**
 * Sends and receives files over one connection (see docs/protocol.md,
 * "Files"). Make one per connection, pass it the connection's
 * [PeerEvent.File] events, and launch it in a scope that ends with the
 * connection. A transfer cut short resumes on the next connection, when the
 * sender offers the file again.
 */
class FileExchange(
    private val connection: PeerConnection,
    private val spool: FileSpool,
    private val ledger: FileLedger,
    private val scope: CoroutineScope,
    /** Bytes so far of a file moving either way, by hex ID; null once it stops. */
    private val onProgress: (id: String, bytes: Long?) -> Unit = { _, _ -> },
) {
    private val peer = connection.peerStatic

    private class Receiving(val offer: FileOffer, var have: Long) {
        /** The partial file, open for appending while chunks arrive. */
        var output: FileOutputStream? = null

        fun close() {
            runCatching { output?.close() }
            output = null
        }
    }

    private val receiving = ConcurrentHashMap<String, Receiving>()
    private val awaiting = ConcurrentHashMap<String, FileOffer>()
    private val sending = ConcurrentHashMap<String, Job>()

    // Outgoing files to stop at the next chunk. Not by cancelling: a send
    // cancelled mid-frame closes the connection.
    private val halted = ConcurrentHashMap.newKeySet<String>()

    // Chunks, the end check and the user deleting a file take turns, so a file
    // isn't written to while it is dropped.
    private val incoming = Mutex()

    // One outgoing file at a time; texts still go out between its chunks.
    private val streaming = Mutex()

    /** Offer a file. The other phone answers with where to start, or a reason it won't take it. */
    suspend fun offer(offer: FileOffer) = connection.send {
        it.sealFileOffer(offer.id, offer.name, offer.size.toULong(), offer.mimeType, offer.hash, offer.sentAtMs)
    }

    suspend fun handle(event: PeerEvent.File) {
        when (val m = event.message) {
            is Incoming.FileOffer -> offered(m)
            is Incoming.FileChunk -> chunk(m.offerId, m.offset, m.data)
            is Incoming.FileDone -> done(m.offerId)
            is Incoming.FileAccept -> accepted(m.offerId, m.resumeOffset)
            // From the receiver: it won't take the file. From the sender: it
            // deleted the file. The offer ID says which, as only one side has it.
            is Incoming.FileReject -> {
                halt(m.offerId)
                ledger.failed(peer, m.offerId, outgoing = true, reason = m.reason)
                dropIncoming(m.offerId)
                ledger.withdrawn(peer, m.offerId)
            }
            else -> Unit
        }
    }

    /** The user accepted a file offered on this connection: ask for it. */
    suspend fun approved(id: ByteArray) {
        awaiting.remove(id.toHex())?.let { accept(it) }
    }

    /** The user declined a file offered on this connection. */
    suspend fun declined(id: ByteArray) {
        if (awaiting.remove(id.toHex()) != null) reject(id, DECLINED)
    }

    /**
     * The user deleted a file here: stop sending or receiving it, and tell the
     * other phone. For an incoming file only while it isn't whole yet; once it
     * is, the other phone has nothing left to stop.
     */
    suspend fun withdraw(id: ByteArray) {
        halt(id)
        dropIncoming(id)
        connection.send { it.sealFileReject(id, DELETED) }
    }

    private fun halt(id: ByteArray) {
        val key = id.toHex()
        if (sending[key]?.isActive == true) halted.add(key)
    }

    /** Forget an incoming file not yet whole, and what arrived of it. */
    private suspend fun dropIncoming(id: ByteArray) = incoming.withLock {
        val key = id.toHex()
        awaiting.remove(key)
        receiving.remove(key)?.let {
            it.close()
            onProgress(key, null)
        }
        withContext(Dispatchers.IO) { spool.partial(id).delete() }
    }

    /** The connection has ended: report every transfer as stopped. */
    fun stopped() {
        awaiting.clear()
        (receiving.keys + sending.keys).forEach { onProgress(it, null) }
        receiving.values.forEach { it.close() }
        receiving.clear()
        sending.values.forEach { it.cancel() }
    }

    // ---------- receiving ----------

    private suspend fun offered(m: Incoming.FileOffer) {
        if (m.size > Long.MAX_VALUE.toULong()) return reject(m.offerId, "the file is too large")
        val offer = FileOffer(m.offerId, safeFileName(m.name), m.size.toLong(), m.mimeType, m.blake3Hash, m.sentAtMs)
        val stored = ledger.offered(peer, offer)
        if (stored.size != offer.size || !stored.hash.contentEquals(offer.hash)) {
            return reject(offer.id, "a different file was already sent with this ID")
        }
        when (stored.status) {
            OfferStatus.COMPLETE -> connection.send { it.sealAck(listOf(offer.id)) }
            OfferStatus.DECLINED -> reject(offer.id, DECLINED)
            OfferStatus.DELETED -> reject(offer.id, DELETED)
            OfferStatus.AWAITING -> awaiting[offer.id.toHex()] = offer
            OfferStatus.ACCEPTED -> accept(offer)
        }
    }

    /** Ask for the file from what is already here, if there is room for the rest. */
    private suspend fun accept(offer: FileOffer) {
        val (have, free) = withContext(Dispatchers.IO) {
            val partial = spool.partial(offer.id)
            if (partial.length() > offer.size) partial.delete()
            partial.length() to spool.usableSpace()
        }
        if (free - (offer.size - have) < SPACE_MARGIN) {
            ledger.failed(peer, offer.id, outgoing = false, reason = "not enough space")
            return reject(offer.id, "not enough space on the other phone")
        }
        receiving.put(offer.id.toHex(), Receiving(offer, have))?.close()
        onProgress(offer.id.toHex(), have)
        connection.send { it.sealFileAccept(offer.id, have.toULong()) }
    }

    private suspend fun chunk(id: ByteArray, offset: ULong, data: ByteArray) = incoming.withLock {
        val key = id.toHex()
        val r = receiving[key] ?: return@withLock
        // Out of place, perhaps from an earlier accept; FileDone sorts it out.
        if (offset != r.have.toULong()) return@withLock
        if (data.size > r.offer.size - r.have) {
            receiving.remove(key)
            r.close()
            onProgress(key, null)
            withContext(Dispatchers.IO) { spool.partial(id).delete() }
            ledger.failed(peer, id, outgoing = false, reason = "arrived damaged")
            return@withLock reject(id, "the file was longer than offered")
        }
        withContext(Dispatchers.IO) {
            val output = r.output ?: spool.partial(id).let {
                it.parentFile!!.mkdirs()
                FileOutputStream(it, true)
            }.also { r.output = it }
            output.write(data)
        }
        r.have += data.size
        onProgress(key, r.have)
    }

    private suspend fun done(id: ByteArray) = incoming.withLock {
        val key = id.toHex()
        val r = receiving[key] ?: return@withLock
        if (r.have != r.offer.size) {
            // Some chunks went missing: ask for the rest.
            return@withLock connection.send { it.sealFileAccept(id, r.have.toULong()) }
        }
        receiving.remove(key)
        r.close()
        onProgress(key, null)
        val ok = withContext(Dispatchers.IO) {
            val partial = spool.partial(id)
            if (!partial.exists()) {
                partial.parentFile!!.mkdirs()
                partial.createNewFile()
            }
            if (!hash(partial).contentEquals(r.offer.hash)) {
                partial.delete()
                return@withContext false
            }
            val target = spool.received(id, r.offer.name)
            target.parentFile!!.mkdirs()
            if (!partial.renameTo(target)) throw IOException("could not store a received file")
            true
        }
        if (ok) {
            // Acknowledged only once stored, like a text.
            ledger.arrived(peer, id)
            connection.send { it.sealAck(listOf(id)) }
        } else {
            ledger.failed(peer, id, outgoing = false, reason = "arrived damaged")
            reject(id, "the file arrived damaged")
        }
    }

    private suspend fun reject(id: ByteArray, reason: String) = connection.send { it.sealFileReject(id, reason) }

    // ---------- sending ----------

    private suspend fun accepted(id: ByteArray, from: ULong) {
        val key = id.toHex()
        if (sending[key]?.isActive == true) return
        val offer = ledger.outgoing(peer, id) ?: return
        if (from > offer.size.toULong()) return
        val file = spool.sent(id, offer.name)
        if (withContext(Dispatchers.IO) { !file.isFile || file.length() != offer.size }) {
            return ledger.failed(peer, id, outgoing = true, reason = "the file is no longer on this phone")
        }
        sending[key] = scope.launch {
            try {
                streaming.withLock { stream(offer, file, from.toLong()) }
            } finally {
                sending.remove(key)
                halted.remove(key)
                onProgress(key, null)
            }
        }
    }

    private suspend fun stream(offer: FileOffer, file: File, from: Long) {
        val key = offer.id.toHex()
        RandomAccessFile(file, "r").use { input ->
            var at = from
            val buffer = ByteArray(FileSpool.CHUNK)
            while (at < offer.size) {
                if (key in halted) return
                val n = withContext(Dispatchers.IO) {
                    input.seek(at)
                    input.read(buffer, 0, minOf(buffer.size.toLong(), offer.size - at).toInt())
                }
                if (n <= 0) throw IOException("the file got shorter while it was being sent")
                val data = buffer.copyOf(n)
                val offset = at.toULong()
                connection.send { it.sealFileChunk(offer.id, offset, data) }
                at += n
                onProgress(key, at)
            }
        }
        if (key in halted) return
        connection.send { it.sealFileDone(offer.id) }
    }

    companion object {
        /** Keep this much free on the receiving phone. */
        const val SPACE_MARGIN = 64L * 1024 * 1024

        /** `FileReject` reasons that come from the other user's choice, so trying again won't help. */
        const val DECLINED = "declined"
        const val DELETED = "deleted on the other phone"

        private fun hash(file: File): ByteArray = FileHasher().use { hasher ->
            file.inputStream().use { input ->
                val buffer = ByteArray(FileSpool.CHUNK)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hasher.update(buffer.copyOf(n))
                }
            }
            hasher.finish()
        }
    }
}

/**
 * A file name from anywhere, made safe to show and to use as one path
 * segment: no separators, control or direction-changing characters, or
 * leading dots, at most [MAX_NAME_BYTES] in UTF-8 with the extension kept.
 */
fun safeFileName(name: String): String {
    val cleaned = name
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .map { if (it in "/\\:*?\"<>|") '_' else it }
        .joinToString("")
        .trim()
        .trimStart('.')
    val dot = cleaned.lastIndexOf('.')
    val ext = if (dot > 0 && cleaned.length - dot <= 16) cleaned.substring(dot) else ""
    var stem = cleaned.removeSuffix(ext)
    while ((stem + ext).encodeToByteArray().size > MAX_NAME_BYTES) {
        stem = stem.dropLast(1)
        if (stem.lastOrNull()?.isHighSurrogate() == true) stem = stem.dropLast(1)
    }
    return (stem.trimEnd() + ext).ifBlank { "file" }
}

private const val MAX_NAME_BYTES = 200
