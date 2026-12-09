// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import io.github.davidldawes.pairline.core.Identity
import io.github.davidldawes.pairline.core.generateIdentity
import java.io.File

/**
 * Loads this install's long-term identity, creating it on first launch.
 *
 * The private key is stored only as a [KeyWrapper] blob in app-private
 * storage (excluded from backup). The public key is stored in the clear.
 */
class IdentityStore(context: Context) {
    private val wrapper = KeyWrapper(context)
    private val dir = File(context.noBackupFilesDir, "identity").apply { mkdirs() }
    private val publicFile = File(dir, "static.pub")
    private val privateFile = File(dir, "static.key.wrapped")

    @Synchronized
    fun loadOrCreate(): Identity {
        if (publicFile.exists() && privateFile.exists()) {
            return Identity(
                publicKey = publicFile.readBytes(),
                privateKey = wrapper.unwrap(privateFile.readBytes()),
            )
        }
        val identity = generateIdentity()
        privateFile.writeBytes(wrapper.wrap(identity.privateKey))
        publicFile.writeBytes(identity.publicKey)
        return identity
    }
}
