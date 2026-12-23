// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTypesTest {
    private val types = mapOf("jpg" to "image/jpeg", "apk" to "application/vnd.android.package-archive")

    @Test
    fun typeFollowsTheLastExtension() {
        assertEquals("image/jpeg", typeByName("photo.jpg", types::get))
        assertEquals("image/jpeg", typeByName("PHOTO.JPG", types::get))
        assertEquals("application/vnd.android.package-archive", typeByName("photo.jpg.apk", types::get))
    }

    @Test
    fun unknownExtensionsAreGeneric() {
        for (name in listOf("photo", "photo.", "photo.xyz", "")) assertEquals(name, GENERIC_TYPE, typeByName(name, types::get))
    }
}
