// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/** Phase 1: pair two phones by QR code and connect them by typed address. */
class MainActivity : ComponentActivity() {
    private val model: PairlineViewModel by viewModels()
    private var lanAllowed by mutableStateOf(false)

    private val askForLan = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onLanAllowed() else onRefused(LAN_PERMISSION)
    }

    private val askForCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.scan() else onRefused(Manifest.permission.CAMERA)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app only has a light theme, so always use dark system bar icons.
        val bars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val state by model.state.collectAsState()
                    HomeScreen(
                        state, model, lanAllowed,
                        onAllowLan = { askForLan.launch(LAN_PERMISSION) },
                        onScan = ::startScan,
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasLanAccess()) onLanAllowed() else lanAllowed = false
    }

    override fun onStop() {
        super.onStop()
        // Listen only in the foreground. Rotation restarts it straight away.
        model.stopListening()
    }

    private fun onLanAllowed() {
        lanAllowed = true
        model.startListening()
    }

    private fun startScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            model.scan()
        } else {
            askForCamera.launch(Manifest.permission.CAMERA)
        }
    }

    /** Once Android won't show the prompt again, Settings is the only way. */
    private fun onRefused(permission: String) {
        if (shouldShowRequestPermissionRationale(permission)) return
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
        )
    }

    /** Android 17 (API 37) added a runtime permission for LAN traffic. */
    private fun hasLanAccess(): Boolean = Build.VERSION.SDK_INT < 37 ||
        checkSelfPermission(LAN_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val LAN_PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK
    }
}
