// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps Pairline running while any paired phone is connected, so that chats
 * and file transfers carry on, and texts still arrive, with the app in the
 * background, and keeps the phone awake for them when [Messenger.keepAwake]
 * says so. [Messenger] starts it while the app is on screen; it stops
 * itself when the last connection closes. Its notification says who is
 * connected and can disconnect them all.
 */
class MessagingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Pairline:connected")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val messenger = Messenger.get(this)
        val notifications = messenger.notifications
        // Every start must reach startForeground, even one that only disconnects.
        ServiceCompat.startForeground(this, Notifications.SERVICE_ID, notifications.connection(describe(messenger.state.value)), TYPE)
        if (intent?.action == ACTION_DISCONNECT) messenger.disconnectAll()
        if (watching == null) {
            scope.launch { messenger.keepAwake.collect(::stayAwake) }
            watching = scope.launch {
                messenger.state.map { if (it.connected.isEmpty()) null else describe(it) }.distinctUntilChanged().collect { text ->
                    if (text == null) {
                        ServiceCompat.stopForeground(this@MessagingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        ServiceCompat.startForeground(
                            this@MessagingService, Notifications.SERVICE_ID, notifications.connection(text), TYPE,
                        )
                    }
                }
            }
        }
        // Connections don't survive the process, so there is nothing to restart for.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stayAwake(false)
        super.onDestroy()
    }

    // No timeout: it lasts as long as the connection, which keep-alives end
    // soon after the other phone goes, and Android drops it with the process.
    // Lint can't see that onDestroy releases it.
    @SuppressLint("WakelockTimeout", "Wakelock")
    private fun stayAwake(on: Boolean) {
        if (on) wakeLock.acquire() else if (wakeLock.isHeld) wakeLock.release()
    }

    private fun describe(state: UiState): String {
        val names = state.peers.filter { it.key in state.connected }.map { it.name }
        return when (names.size) {
            0 -> "Connecting"
            1 -> "Connected to ${names[0]}"
            else -> "Connected to ${names.size} phones"
        }
    }

    companion object {
        const val ACTION_DISCONNECT = "io.github.davidldawes.pairline.DISCONNECT"

        /** Remote messaging: texts and files between this phone and another. Android 14 added the type. */
        private val TYPE = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0

        /** Call only while the app is on screen: Android doesn't let a background app start one. */
        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, MessagingService::class.java))
    }
}
