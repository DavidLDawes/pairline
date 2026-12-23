// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException

/**
 * Small pictures of image files for the chat, kept in memory while the app
 * runs. Images can come from the other phone, so their size is checked before
 * any pixels are decoded.
 */
object Thumbnails {
    /** Larger files get no preview. */
    const val MAX_BYTES = 50L * 1024 * 1024

    /** Images claiming more pixels than this get no preview. */
    private const val MAX_PIXELS = 100_000_000L

    // Sized in kilobytes; previews are at most a few hundred kilobytes each.
    private val cache = object : LruCache<String, ImageBitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4 / 1024
    }

    private fun key(file: File, maxPx: Int) = "${file.path}|$maxPx"

    fun cached(file: File, maxPx: Int): ImageBitmap? = cache.get(key(file, maxPx))

    /** Decode [file] at most [maxPx] on its longer side, upright. Null if it isn't an image Android can read. Blocks. */
    fun load(file: File, maxPx: Int): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val (w, h) = bounds.outWidth to bounds.outHeight
        if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PIXELS) return null
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= maxPx) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val scale = minOf(1f, maxPx.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = Matrix().apply {
            postScale(scale, scale)
            orientation(file)?.let(::postConcat)
        }
        val shown = if (matrix.isIdentity) {
            decoded
        } else {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        }
        return shown.asImageBitmap().also { cache.put(key(file, maxPx), it) }
    }

    /** The turn or mirror a camera recorded in EXIF, or null if there is none. */
    private fun orientation(file: File): Matrix? {
        val value = try {
            ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) {
            return null
        }
        return Matrix().apply {
            when (value) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
                else -> return null
            }
        }
    }
}
