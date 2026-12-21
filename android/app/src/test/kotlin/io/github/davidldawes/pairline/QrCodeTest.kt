// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import com.google.zxing.common.BitMatrix
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeTest {
    private val key = "A".repeat(43)
    private val invite = "pairline://pair?v=1&a=192.168.1.20&p=40123&s=$key&k=$key&n=QW5uJ3MgUGl4ZWw"

    /** A camera frame showing [code] in low contrast, with noise and padded rows. */
    private fun frame(code: BitMatrix, width: Int, height: Int, stride: Int, module: Int): ByteArray {
        val random = Random(1)
        val left = (width - code.width * module) / 2
        val top = (height - code.height * module) / 2
        // Like a real buffer, the last row has no padding.
        return ByteArray(stride * (height - 1) + width) { i ->
            val x = Math.floorDiv(i % stride - left, module)
            val y = Math.floorDiv(i / stride - top, module)
            val dark = x in 0 until code.width && y in 0 until code.height && code[x, y]
            ((if (dark) 70 else 180) + random.nextInt(30)).toByte()
        }
    }

    @Test
    fun readsAnInviteFromANoisyFrame() {
        val luma = frame(encodeQr(invite), width = 640, height = 480, stride = 704, module = 5)
        assertEquals(invite, decodeQr(luma, rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun largestLikelyInviteFitsTheScannerResolution() {
        // Six IPv6 addresses and the longest name the app sends, in emoji.
        val addresses = List(6) { "2001:db8:1234:5678:abcd:ef01:2345:678$it" }.joinToString(",")
        val long = "pairline://pair?v=1&a=192.168.100.200,$addresses&p=40123&s=$key&k=$key&n=" + "8J-Y".repeat(27)
        val code = encodeQr(long)
        val module = 3
        assertTrue("${code.width} modules", (code.width + 2 * QUIET_ZONE) * module <= 720)
        val luma = frame(code, width = 1280, height = 960, stride = 1280, module = module)
        assertEquals(long, decodeQr(luma, rowStride = 1280, width = 1280, height = 960))
    }

    @Test
    fun aFrameWithoutACodeGivesNothing() {
        val blank = BitMatrix(1)
        assertNull(decodeQr(frame(blank, 640, 480, 640, 5), rowStride = 640, width = 640, height = 480))
    }
}
