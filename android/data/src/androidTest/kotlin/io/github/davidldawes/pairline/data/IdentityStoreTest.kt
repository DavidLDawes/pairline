// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Needs a device: the real Keystore. */
@RunWith(AndroidJUnit4::class)
class IdentityStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(context.noBackupFilesDir, "identity")
    private val key = File(dir, "static.key.wrapped")
    private val oldPublic = File(dir, "static.pub")

    @Before
    @After
    fun wipe() {
        dir.deleteRecursively()
    }

    private fun load(paired: Boolean = false) = IdentityStore(context).loadOrCreate { paired }

    @Test
    fun theSameIdentityEveryTime() {
        val first = load()
        val again = load(paired = true)
        assertArrayEquals(first.publicKey, again.publicKey)
        assertArrayEquals(first.privateKey, again.privateKey)
    }

    @Test
    fun aDamagedPublicKeyFromAnEarlierVersionDoesNotMatter() {
        val first = load()
        oldPublic.writeBytes(ByteArray(0))
        assertArrayEquals(first.publicKey, load(paired = true).publicKey)
    }

    @Test
    fun aLostIdentityIsReplacedOnlyWithoutPairings() {
        val first = load()
        key.delete()
        assertThrows(IOException::class.java) { load(paired = true) }
        assertFalse(key.exists())
        assertFalse(first.publicKey.contentEquals(load().publicKey))
    }

    @Test
    fun aDamagedKeyIsAnErrorTheAppHandles() {
        load()
        key.writeBytes(ByteArray(3))
        assertThrows(GeneralSecurityException::class.java) { load() }
    }
}
