// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import android.util.AtomicFile
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.generateIdentity
import io.github.davidldawes.pairline.core.identityFromPrivateKey
import java.io.File
import java.io.IOException

/**
 * Loads this install's long-term identity, creating it on first launch.
 *
 * Only the private key is stored, as a [KeyWrapper] blob in app-private
 * storage (excluded from backup) and written atomically; the public key is
 * worked out from it.
 */
class IdentityStore(context: Context) {
    private val wrapper = KeyWrapper(context)
    private val dir = File(context.noBackupFilesDir, "identity").apply { mkdirs() }
    private val file = AtomicFile(File(dir, "static.key${KeyWrapper.FILE_SUFFIX}"))

    /**
     * The identity; wipe its private key after use. If it is missing while
     * [hasPairings], this throws instead of making a new one: every paired
     * phone knows this one by the old one, so none could connect.
     */
    @Synchronized
    fun loadOrCreate(hasPairings: () -> Boolean): Identity {
        if (file.baseFile.exists()) {
            val key = wrapper.unwrap(file.readFully())
            try {
                return identityFromPrivateKey(key)
            } finally {
                key.fill(0)
            }
        }
        if (hasPairings()) {
            throw IOException("this phone's identity is missing. Unpair every phone here, then pair again")
        }
        val identity = generateIdentity()
        val wrapped = wrapper.wrap(identity.privateKey)
        val stream = file.startWrite()
        try {
            stream.write(wrapped)
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
        // Written by earlier versions.
        File(dir, "static.pub").delete()
        return identity
    }
}
