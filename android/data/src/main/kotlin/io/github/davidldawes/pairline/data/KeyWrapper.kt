// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.pm.PackageManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps small secrets (the identity private key, the SQLCipher passphrase)
 * with a non-exportable AES-256-GCM key in the Android Keystore.
 *
 * The Keystore key lives in StrongBox when the phone has one, otherwise in
 * the TEE. Wrapped blobs are `iv (12 bytes) || ciphertext+tag` and are safe to
 * store in app-private files; they are useless on any other device. Every
 * Keystore failure is a [GeneralSecurityException]; Android also throws some
 * as [ProviderException], which nothing would expect.
 *
 * All blobs depend on the one key, and generating it again would replace it.
 * So only [wrap] generates it, and only while not [inUse]: Android can answer
 * that there is no key when the Keystore merely failed.
 */
class KeyWrapper(
    private val context: Context,
    private val alias: String = DEFAULT_ALIAS,
    /** Whether anything wrapped with the key is stored. */
    private val inUse: () -> Boolean = { hasWrappedFiles(context) },
) {
    fun wrap(plaintext: ByteArray): ByteArray = guarded {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(mayGenerate = true))
        cipher.iv + cipher.doFinal(plaintext)
    }

    fun unwrap(blob: ByteArray): ByteArray = guarded {
        if (blob.size <= IV_LEN) throw GeneralSecurityException("wrapped blob too short")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(mayGenerate = false), GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN))
        cipher.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: ProviderException) {
        throw GeneralSecurityException("the Keystore failed", e)
    }

    /**
     * One at a time across all instances: two first uses at once would each
     * generate a key, and the second would replace the one the first used.
     */
    private fun key(mayGenerate: Boolean): SecretKey = synchronized(KeyWrapper::class.java) {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        // Not getEntry, which returns null for any failure. Since Android 12
        // getKey does so only if there is no key.
        ks.getKey(alias, null)?.let { return it as SecretKey }
        if (!mayGenerate || inUse()) throw UnrecoverableKeyException("the Keystore has no key for what is stored")
        if (hasStrongBox()) {
            try {
                return generate(strongBox = true)
            } catch (_: ProviderException) {
                // StrongBoxUnavailableException, which Android 8 doesn't have.
            }
        }
        generate(strongBox = false)
    }

    private fun hasStrongBox(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .apply { if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true) }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    companion object {
        const val DEFAULT_ALIAS = "pairline-wrap-v1"

        /** How the name of every file holding a wrapped blob must end, under `noBackupFilesDir`. */
        const val FILE_SUFFIX = ".wrapped"

        private fun hasWrappedFiles(context: Context): Boolean =
            context.noBackupFilesDir.walk().any { it.name.endsWith(FILE_SUFFIX) }

        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val TAG_BITS = 128
    }
}
