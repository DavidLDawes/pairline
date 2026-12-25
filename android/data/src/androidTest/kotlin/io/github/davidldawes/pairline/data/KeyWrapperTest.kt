// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Needs a device: the real Keystore. Deleting the key stands in for a Keystore
 * that wrongly answers that there is none.
 */
@RunWith(AndroidJUnit4::class)
class KeyWrapperTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val file = File(context.noBackupFilesDir, "keys/test.key.wrapped")
    private val secret = ByteArray(32) { it.toByte() }

    @Before
    @After
    fun wipe() {
        keys.deleteEntry(ALIAS)
        file.delete()
    }

    @Test
    fun theFirstUseMakesTheKey() {
        val blob = KeyWrapper(context, ALIAS) { false }.wrap(secret)
        assertTrue(keys.containsAlias(ALIAS))
        assertArrayEquals(secret, KeyWrapper(context, ALIAS).unwrap(blob))
    }

    @Test
    fun readingNeverMakesAKey() {
        val wrapper = KeyWrapper(context, ALIAS) { false }
        val blob = wrapper.wrap(secret)
        keys.deleteEntry(ALIAS)
        assertThrows(GeneralSecurityException::class.java) { wrapper.unwrap(blob) }
        assertFalse(keys.containsAlias(ALIAS))
    }

    /** The identity and the database share the key: storing one must not cost the other. */
    @Test
    fun noKeyIsMadeWhileAStoredFileNeedsTheOldOne() {
        file.parentFile!!.mkdirs()
        file.writeBytes(KeyWrapper(context, ALIAS) { false }.wrap(secret))
        assertArrayEquals(secret, KeyWrapper(context, ALIAS).unwrap(file.readBytes()))
        KeyWrapper(context, ALIAS).wrap(secret) // The key is there, so this is fine.
        keys.deleteEntry(ALIAS)
        assertThrows(GeneralSecurityException::class.java) { KeyWrapper(context, ALIAS).wrap(secret) }
        assertFalse(keys.containsAlias(ALIAS))
    }

    private companion object {
        const val ALIAS = "pairline-test-wrapper"
    }
}
