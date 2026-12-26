// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Write a file that doesn't exist yet: it appears whole or, if the app is
 * killed half way, not at all. Android's AtomicFile doesn't promise that for a
 * first write: Android 8's writes straight to the file.
 */
internal fun writeNew(file: File, bytes: ByteArray) {
    val part = File(file.path + ".new")
    try {
        FileOutputStream(part).use {
            it.write(bytes)
            it.fd.sync()
        }
        if (!part.renameTo(file)) throw IOException("could not store ${file.name}")
    } catch (e: IOException) {
        part.delete()
        throw e
    }
}
