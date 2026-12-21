// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.util.Size
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Camera preview that reports every QR code it reads, repeatedly while one is
 * in view. Frames stay in memory on this phone. Needs the CAMERA permission.
 */
@Composable
fun QrScanner(onScanned: (String) -> Unit, onUnavailable: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scanned by rememberUpdatedState(onScanned)
    val unavailable by rememberUpdatedState(onUnavailable)
    val camera = remember {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            // An invite is a dense code; the default 640x480 leaves it few
            // pixels per module. Phones with 720p screens get no more than this.
            imageAnalysisResolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                )
                .build()
        }
    }
    DisposableEffect(camera, owner) {
        val decoder = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        camera.setImageAnalysisAnalyzer(decoder) { frame ->
            val text = frame.use(::readQr)
            if (text != null) main.execute { scanned(text) }
        }
        camera.initializationFuture.addListener({
            try {
                camera.initializationFuture.get()
            } catch (_: ExecutionException) {
                unavailable()
            }
        }, main)
        camera.bindToLifecycle(owner)
        onDispose {
            camera.unbind()
            camera.clearImageAnalysisAnalyzer()
            decoder.shutdown()
        }
    }
    AndroidView(
        factory = {
            PreviewView(it).apply {
                // A TextureView, which clips and scrolls with the rest of the screen.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                controller = camera
            }
        },
        // The preview fills its box by overflowing it.
        modifier = modifier.clipToBounds(),
    )
}

private fun readQr(frame: ImageProxy): String? {
    val plane = frame.planes[0]
    val luma = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return decodeQr(luma, plane.rowStride, frame.width, frame.height)
}
