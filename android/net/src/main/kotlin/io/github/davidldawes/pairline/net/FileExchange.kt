// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import io.github.davidldawes.pairline.core.FileHasher
import io.github.davidldawes.pairline.core.Incoming
import io.github.davidldawes.pairline.core.SecureSession
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

    /** Not stored: files from this peer are turned off, see [FileExchange.FILES_OFF]. */
    FILES_OFF,

    /** Not stored: too many files from this peer await an answer. */
    TOO_MANY,

    /** Not stored: this phone is nearly full. */
    NO_SPACE,
}

/** What the app has stored about an incoming file; [name] is the one it will look for. */
class StoredIncoming(
    val name: String,
    val size: Long,
    val hash: ByteArray,
    val status: OfferStatus,
    /** Wait this long before reading on from this peer, see [Allowance]. */
    val pauseMs: Long = 0,
) {
    companion object {
        /** The answer to an offer that wasn't stored. */
        fun refused(status: OfferStatus) = StoredIncoming("", -1, ByteArray(0), status)
    }
}

/** The app's record of files, in its database. The bytes live in a [FileSpool]. */
interface FileLedger {
    /**
     * Record an incoming offer unless one with its ID is stored; return what
     * is stored. A new one is accepted, awaits the user or is
     * [refused][StoredIncoming.refused], as the app decides. A failed one
     * starts again. The user's choices wait for this, so it must be quick.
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
class FileSpool(private val root: File, private val free: (File) -> Long = File::getUsableSpace) {
    /** Room set aside for the rest of a file being received: [bytes] of the file [id]. */
    internal class Reservation(val id: String, @Volatile var bytes: Long)

    /** Those of every connection. A file resuming on a new one may briefly have two. */
    private val reservations = HashSet<Reservation>()

    /**
     * Set room aside for [bytes] more of a file, keeping
     * [FileExchange.SPACE_MARGIN] free after it and everything else on its
     * way. Null if there isn't enough. [release] it at the end.
     */
    internal fun reserve(id: String, bytes: Long): Reservation? = synchronized(reservations) {
        val others = reservations.sumOf { if (it.id == id) 0 else it.bytes }
        if (usableSpace() - others - bytes < FileExchange.SPACE_MARGIN) return null
        Reservation(id, bytes).also(reservations::add)
    }

    internal fun release(reservation: Reservation) {
        synchronized(reservations) { reservations.remove(reservation) }
    }

    /** This phone's copy of a file it sends, made when the user picks it. */
    fun sent(id: ByteArray, name: String) = File(root, "sent/${id.toHex()}/${safeFileName(name)}")

    fun received(id: ByteArray, name: String) = File(root, "received/${id.toHex()}/${safeFileName(name)}")

    internal fun partial(id: ByteArray) = File(root, "partial/${id.toHex()}")

    /** Delete whatever is kept of the file [id]: sent, received or partly received. Blocks. */
    fun delete(id: ByteArray) {
        val hex = id.toHex()
        listOf("sent/$hex", "received/$hex", "partial/$hex").forEach { File(root, it).deleteRecursively() }
    }

    /** Delete what arrived of a file not yet whole. Blocks. */
    fun deletePartial(id: ByteArray) {
        partial(id).delete()
    }

    /** Bytes free where files go. */
    fun usableSpace(): Long = free(root.apply { mkdirs() })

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

    private inner class Receiving(val offer: FileOffer, var have: Long, val room: FileSpool.Reservation) {
        /** The partial file, open for appending while chunks arrive. */
        var output: FileOutputStream? = null

        /** [have] when the free space was last checked. */
        var checkedAt = have

        /** Checks the file once it is all here. */
        @Volatile var check: Job? = null

        fun finishWriting() {
            runCatching { output?.close() }
            output = null
        }

        fun close() {
            check?.cancel()
            finishWriting()
            spool.release(room)
        }
    }

    private val receiving = ConcurrentHashMap<String, Receiving>()
    private val awaiting = ConcurrentHashMap<String, FileOffer>()
    private val sending = ConcurrentHashMap<String, Job>()

    // Outgoing files to stop at the next chunk. Not by cancelling: a send
    // cancelled mid-frame closes the connection.
    private val halted = ConcurrentHashMap.newKeySet<String>()

    // Offers, chunks, the end check and the user's choices take turns, so a
    // file can't start or go on while it is dropped.
    private val incoming = Mutex()

    /** Set once, holding [receiving]'s monitor: nothing is received after it. */
    private var ended = false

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
    suspend fun approved(id: ByteArray) = inTurn {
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

    /**
     * Files from the other phone are now turned off: drop those on their way
     * or awaiting an answer, and say so. New offers are the ledger's to refuse.
     */
    suspend fun refuseFiles() {
        val ids = incoming.withLock {
            (awaiting.values.map { it.id } + receiving.values.map { it.offer.id }).onEach { drop(it) }
        }
        ids.forEach { reject(it, FILES_OFF) }
    }

    private fun halt(id: ByteArray) {
        val key = id.toHex()
        if (sending[key]?.isActive == true) halted.add(key)
    }

    /**
     * Do something with incoming files while nothing else does, then send the
     * reply it returns. Not during it: a phone that has stopped reading must
     * not hold up the user's choices.
     */
    private suspend fun inTurn(block: suspend () -> Reply?) {
        incoming.withLock { block() }?.let { connection.send(it) }
    }

    /** Forget an incoming file not yet whole, and what arrived of it. */
    private suspend fun dropIncoming(id: ByteArray) = incoming.withLock { drop(id) }

    /** [dropIncoming], with [incoming] held. */
    private suspend fun drop(id: ByteArray) {
        val key = id.toHex()
        awaiting.remove(key)
        val check = receiving[key]?.check
        stopReceiving(key)
        check?.join()
        withContext(Dispatchers.IO) { spool.deletePartial(id) }
    }

    private fun startReceiving(key: String, r: Receiving) = synchronized(receiving) {
        if (ended) return@synchronized r.close()
        receiving.put(key, r)?.close()
        onProgress(key, r.have)
    }

    private fun stopReceiving(key: String) {
        val r = receiving.remove(key) ?: return
        r.close()
        onProgress(key, null)
    }

    /** The connection has ended: report every transfer as stopped. */
    fun stopped() {
        awaiting.clear()
        synchronized(receiving) {
            ended = true
            receiving.keys.toList().forEach(::stopReceiving)
        }
        sending.keys.forEach { onProgress(it, null) }
        sending.values.forEach { it.cancel() }
    }

    // ---------- receiving ----------

    private suspend fun offered(m: Incoming.FileOffer) {
        if (m.size > Long.MAX_VALUE.toULong()) return reject(m.offerId, "the file is too large")
        val offer = FileOffer(m.offerId, safeFileName(m.name), m.size.toLong(), m.mimeType, m.blake3Hash, m.sentAtMs)
        var pauseMs = 0L
        inTurn {
            val stored = ledger.offered(peer, offer)
            pauseMs = stored.pauseMs
            answer(offer, stored)
        }
        delay(pauseMs)
    }

    private suspend fun answer(offered: FileOffer, stored: StoredIncoming): Reply? {
        // A repeat may come with another name, but the app looks for the first.
        val offer = FileOffer(offered.id, stored.name, offered.size, offered.mimeType, offered.hash, offered.sentAtMs)
        when (stored.status) {
            OfferStatus.FILES_OFF -> return refusal(offer.id, FILES_OFF)
            OfferStatus.TOO_MANY -> return refusal(offer.id, "too many files are waiting for an answer")
            OfferStatus.NO_SPACE -> return refusal(offer.id, NO_SPACE)
            else -> Unit
        }
        if (stored.size != offer.size || !stored.hash.contentEquals(offer.hash)) {
            return refusal(offer.id, "a different file was already sent with this ID")
        }
        return when (stored.status) {
            OfferStatus.COMPLETE -> ack(offer.id)
            OfferStatus.DECLINED -> refusal(offer.id, DECLINED)
            OfferStatus.DELETED -> refusal(offer.id, DELETED)
            OfferStatus.AWAITING -> {
                awaiting[offer.id.toHex()] = offer
                null
            }
            else -> accept(offer)
        }
    }

    /** Ask for the file from what is already here, if there is room for the rest. */
    private suspend fun accept(offer: FileOffer): Reply? {
        val key = offer.id.toHex()
        // Offered again while it is being checked, which will answer.
        if (receiving[key]?.check != null) return null
        val have = withContext(Dispatchers.IO) {
            val partial = spool.partial(offer.id)
            if (partial.length() > offer.size) partial.delete()
            val have = partial.length()
            // Nothing may suspend between these two, or being cancelled there would keep the room.
            spool.reserve(key, offer.size - have)?.let { startReceiving(key, Receiving(offer, have, it)) }
                ?: return@withContext null
            have
        }
        if (have == null) {
            ledger.failed(peer, offer.id, outgoing = false, reason = "not enough space")
            return refusal(offer.id, NO_SPACE)
        }
        return request(offer.id, have)
    }

    private suspend fun chunk(id: ByteArray, offset: ULong, data: ByteArray) = inTurn {
        val key = id.toHex()
        val r = receiving[key] ?: return@inTurn null
        // Out of place, perhaps from an earlier accept; FileDone sorts it out.
        if (offset != r.have.toULong() || r.check != null) return@inTurn null
        if (data.size > r.offer.size - r.have) {
            return@inTurn giveUp(id, "arrived damaged", "the file was longer than offered")
        }
        // Other apps use space too, so look again now and then.
        if (r.have - r.checkedAt >= RECHECK_BYTES) {
            r.checkedAt = r.have
            if (withContext(Dispatchers.IO) { spool.usableSpace() } < SPACE_MARGIN / 2) {
                return@inTurn giveUp(id, "not enough space", NO_SPACE)
            }
        }
        withContext(Dispatchers.IO) {
            val output = r.output ?: spool.partial(id).let {
                it.parentFile!!.mkdirs()
                FileOutputStream(it, true)
            }.also { r.output = it }
            output.write(data)
        }
        r.have += data.size
        r.room.bytes = r.offer.size - r.have
        onProgress(key, r.have)
        null
    }

    /** Stop receiving a file and delete what arrived; call with [incoming] held. */
    private suspend fun giveUp(id: ByteArray, reason: String, tellThem: String): Reply {
        stopReceiving(id.toHex())
        withContext(Dispatchers.IO) { spool.deletePartial(id) }
        ledger.failed(peer, id, outgoing = false, reason = reason)
        return refusal(id, tellThem)
    }

    private suspend fun done(id: ByteArray) = inTurn {
        val r = receiving[id.toHex()]
        when {
            r == null || r.check != null -> null
            // Some chunks went missing: ask for the rest.
            r.have != r.offer.size -> request(id, r.have)
            else -> {
                r.finishWriting()
                r.check = scope.launch { check(r) }
                null
            }
        }
    }

    /**
     * Check a file that is all here, and store it. This doesn't hold up
     * reading: a big file takes minutes, and the other phone would take this
     * one for dead.
     */
    private suspend fun check(r: Receiving) {
        val id = r.offer.id
        val key = id.toHex()
        val partial = spool.partial(id)
        val whole = withContext(Dispatchers.IO) {
            if (!partial.exists()) {
                partial.parentFile!!.mkdirs()
                partial.createNewFile()
            }
            hash(partial) { ensureActive() }.contentEquals(r.offer.hash)
        }
        inTurn {
            // Deleted, refused or cut short meanwhile.
            if (receiving[key] !== r) return@inTurn null
            r.check = null // Or dropping the file below would cancel this.
            if (!whole) return@inTurn giveUp(id, "arrived damaged", "the file arrived damaged")
            // Both or neither: one that is stored but not recorded would be sent again.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    val target = spool.received(id, r.offer.name)
                    target.parentFile!!.mkdirs()
                    if (!partial.renameTo(target)) throw IOException("could not store a received file")
                }
                ledger.arrived(peer, id)
            }
            stopReceiving(key)
            // Acknowledged only once stored, like a text.
            ack(id)
        }
    }

    private suspend fun reject(id: ByteArray, reason: String) = connection.send(refusal(id, reason))

    private fun refusal(id: ByteArray, reason: String): Reply = { it.sealFileReject(id, reason) }

    private fun request(id: ByteArray, from: Long): Reply = { it.sealFileAccept(id, from.toULong()) }

    private fun ack(id: ByteArray): Reply = { it.sealAck(listOf(id)) }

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

        /** Texts and offers still get in while this much is free, as they matter more and take less. */
        const val TEXT_SPACE_MARGIN = SPACE_MARGIN / 2

        /** Check the free space again after this many bytes of a file. */
        private const val RECHECK_BYTES = 4L * 1024 * 1024

        private const val NO_SPACE = "not enough space on the other phone"

        /** `FileReject` reasons that come from the other user's choice, so trying again won't help. */
        const val DECLINED = "declined"
        const val DELETED = "deleted on the other phone"

        /** `FileReject` reason while the other phone takes no files from this one. */
        const val FILES_OFF = "the other phone has file transfers turned off"

        /** Calls [goOn] between reads, which may throw to stop. */
        private fun hash(file: File, goOn: () -> Unit): ByteArray = FileHasher().use { hasher ->
            file.inputStream().use { input ->
                val buffer = ByteArray(FileSpool.CHUNK)
                while (true) {
                    goOn()
                    val n = input.read(buffer)
                    if (n < 0) break
                    hasher.update(buffer.copyOf(n))
                }
            }
            hasher.finish()
        }
    }
}

/** A message to seal and send. */
private typealias Reply = (SecureSession) -> ByteArray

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
