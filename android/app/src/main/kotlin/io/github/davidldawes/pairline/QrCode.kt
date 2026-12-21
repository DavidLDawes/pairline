// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Blank modules the QR standard wants around a code. */
internal const val QUIET_ZONE = 4

/** [text] as a QR code, one cell per module and no quiet zone. */
internal fun encodeQr(text: String): BitMatrix = QRCodeWriter().encode(
    text, BarcodeFormat.QR_CODE, 0, 0,
    mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0),
)

/** Read a QR code from a camera frame's brightness plane; null if there is none. */
internal fun decodeQr(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
    val source = PlanarYUVLuminanceSource(luma, rowStride, height, 0, 0, width, height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
    } catch (_: ReaderException) {
        null
    }
}

/** Always black on white, whatever the theme, so every scanner can read it. */
@Composable
fun QrImage(text: String, description: String, modifier: Modifier = Modifier) {
    val code = remember(text) { encodeQr(text) }
    Canvas(modifier.aspectRatio(1f).semantics { contentDescription = description }) {
        drawRect(Color.White)
        // Whole pixels per module, so no hairlines show between them.
        val module = (size.minDimension / (code.width + 2 * QUIET_ZONE)).toInt().coerceAtLeast(1)
        val origin = ((size.minDimension - module * code.width) / 2).toInt()
        for (y in 0 until code.height) {
            for (x in 0 until code.width) {
                if (code[x, y]) {
                    drawRect(
                        Color.Black,
                        Offset((origin + x * module).toFloat(), (origin + y * module).toFloat()),
                        Size(module.toFloat(), module.toFloat()),
                    )
                }
            }
        }
    }
}
