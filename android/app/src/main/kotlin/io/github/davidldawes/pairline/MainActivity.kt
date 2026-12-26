// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The one activity: Compose screens over [Messenger]. */
class MainActivity : ComponentActivity() {
    private val model by lazy { Messenger.get(this) }
    private var lanAllowed by mutableStateOf(false)
    private var pairing = false

    /** A chat to open, from a notification. */
    private var openPeer by mutableStateOf<String?>(null)

    private val askForLan = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onLanAllowed() else onRefused(LAN_PERMISSION)
    }

    // Nothing to do either way: without it, Pairline just can't notify.
    private val askForNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val askForCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.scan() else onRefused(Manifest.permission.CAMERA)
    }

    private val askForHotspot = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[HOTSPOT_PERMISSION] == true) model.hostOnHotspot() else onRefused(HOTSPOT_PERMISSION)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app only has a light theme, so always use dark system bar icons.
        val bars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars)
        // Not again after rotation, when the intent is the same.
        if (savedInstanceState == null) openPeer = intent.getStringExtra(EXTRA_PEER)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    PrivateKeyboard {
                        PairlineApp(
                            model, lanAllowed,
                            onAllowLan = { askForLan.launch(LAN_PERMISSION) },
                            onScan = ::startScan,
                            onHotspot = ::startHotspot,
                            onPairing = ::onPairing,
                            openPeer = openPeer,
                            onOpened = { openPeer = null },
                        )
                    }
                }
            }
        }
        lifecycleScope.launch {
            // Ask once there is someone to hear from (docs/design.md, "Permissions").
            model.state.first { it.peers.isNotEmpty() }
            askForNotificationsOnce()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_PEER)?.let { openPeer = it }
    }

    override fun onStart() {
        super.onStart()
        model.onScreen(true)
        if (hasLanAccess()) onLanAllowed() else lanAllowed = false
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.onScreen(false)
        // Listen only in the foreground. Rotation restarts it straight away.
        model.stopListening()
    }

    /**
     * The pairing screen shows secrets: the code, and a hotspot's password. So
     * keep it out of screenshots, recordings and casts. Debug builds don't, as
     * testing between emulators copies the code from a screenshot.
     */
    private fun onPairing(showing: Boolean) {
        pairing = showing
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        window.setFlags(if (showing && !debuggable) FLAG_SECURE else 0, FLAG_SECURE)
    }

    /**
     * Another app's window over the pairing screen could show one thing while
     * the user's tap says yes to another, so ignore such taps. Android 12 and
     * later block some of them, but not through a window that is partly
     * see-through.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val covered = event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0
        if (!pairing || !covered) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) model.onCovered()
        return true
    }

    /** Android 13 (API 33) added a runtime permission for notifications. Asked once; Settings after that. */
    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("prompts", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit { putBoolean("asked_notifications", true) }
        askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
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

    private fun startHotspot() {
        if (checkSelfPermission(HOTSPOT_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            model.hostOnHotspot()
        } else if (Build.VERSION.SDK_INT >= 33) {
            askForHotspot.launch(arrayOf(HOTSPOT_PERMISSION))
        } else {
            // Android 12 ignores a request for precise location alone.
            askForHotspot.launch(arrayOf(HOTSPOT_PERMISSION, Manifest.permission.ACCESS_COARSE_LOCATION))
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

    companion object {
        /** A peer's public key in hex: open its chat. */
        const val EXTRA_PEER = "io.github.davidldawes.pairline.PEER"
        private const val LAN_PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK

        /** Before Android 13 (API 33), starting a hotspot counts as using location. */
        private val HOTSPOT_PERMISSION =
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    }
}
