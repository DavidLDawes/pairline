// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import io.github.davidldawes.pairline.core.PeerStore
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** A paired device, without its secret. */
class PairedPeer(val publicKey: ByteArray, val displayName: String)

/**
 * The paired devices and their pair secrets, in one small [KeyWrapper] blob.
 *
 * A stopgap until the SQLCipher database arrives. Secrets are decrypted only
 * when asked for. Methods do file and Keystore work, so call them off the main
 * thread.
 */
class PeerTable(context: Context) : PeerStore {
    private class Row(val publicKey: ByteArray, val pairSecret: ByteArray, val displayName: String)

    private val wrapper = KeyWrapper(context)
    private val file = AtomicFile(
        File(File(context.noBackupFilesDir, "peers").apply { mkdirs() }, "peers.wrapped"),
    )

    fun list(): List<PairedPeer> = withRows { rows -> rows.map { PairedPeer(it.publicKey, it.displayName) } }

    /** Add a peer, replacing any earlier pairing with the same device. */
    fun save(publicKey: ByteArray, pairSecret: ByteArray, displayName: String) = withRows { rows ->
        require(publicKey.size == KEY_LEN && pairSecret.size == KEY_LEN) { "keys must be $KEY_LEN bytes" }
        val others = rows.filterNot { it.publicKey.contentEquals(publicKey) }
        write(others + Row(publicKey, pairSecret, displayName))
    }

    /** Called by the Rust core when a peer connects. Must not throw. */
    override fun pairSecret(peerStatic: ByteArray): ByteArray? = try {
        withRows { rows -> rows.find { it.publicKey.contentEquals(peerStatic) }?.pairSecret?.copyOf() }
    } catch (e: Exception) {
        Log.w("PeerTable", "could not read the paired devices", e)
        null
    }

    @Synchronized
    private fun <T> withRows(block: (List<Row>) -> T): T {
        val rows = read()
        try {
            return block(rows)
        } finally {
            rows.forEach { it.pairSecret.fill(0) }
        }
    }

    private fun read(): List<Row> {
        if (!file.baseFile.exists()) return emptyList()
        val plain = wrapper.unwrap(file.readFully())
        try {
            val input = DataInputStream(ByteArrayInputStream(plain))
            check(input.readInt() == FORMAT) { "unknown peer table format" }
            return List(input.readInt()) {
                Row(
                    publicKey = ByteArray(KEY_LEN).also(input::readFully),
                    pairSecret = ByteArray(KEY_LEN).also(input::readFully),
                    displayName = input.readUTF(),
                )
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun write(rows: List<Row>) {
        val bytes = WipingOutput()
        val blob = try {
            val output = DataOutputStream(bytes)
            output.writeInt(FORMAT)
            output.writeInt(rows.size)
            for (row in rows) {
                output.write(row.publicKey)
                output.write(row.pairSecret)
                output.writeUTF(row.displayName)
            }
            val plain = bytes.toByteArray()
            try {
                wrapper.wrap(plain)
            } finally {
                plain.fill(0)
            }
        } finally {
            bytes.wipe()
        }
        val stream = file.startWrite()
        try {
            stream.write(blob)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    /** Sized up front so it rarely has to grow, which would leave copies. */
    private class WipingOutput : ByteArrayOutputStream(16 * 1024) {
        fun wipe() = buf.fill(0)
    }

    private companion object {
        const val FORMAT = 1
        const val KEY_LEN = 32
    }
}
