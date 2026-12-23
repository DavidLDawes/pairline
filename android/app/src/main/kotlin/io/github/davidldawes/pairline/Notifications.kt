// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.davidldawes.pairline.core.deviceId

/**
 * Pairline's notifications: one per peer for texts and files that arrive
 * while its chat isn't on screen, and the one [MessagingService] shows while
 * connections are open. Message notifications follow Android's lock-screen
 * setting: a locked phone that hides sensitive content shows only that a
 * message arrived.
 */
class Notifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    /** The last few lines shown for each peer, cleared when its chat opens. */
    private val lines = mutableMapOf<String, MutableList<String>>()

    init {
        val system = context.getSystemService(NotificationManager::class.java)
        system.createNotificationChannel(
            NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Texts and files from paired phones"
            },
        )
        system.createNotificationChannel(
            NotificationChannel(CONNECTIONS, "Connections", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Pairline keeps connections open"
            },
        )
    }

    /** Show [line] from [peer], named [name]. */
    fun message(peer: String, name: String, line: String) {
        val shown = lines.getOrPut(peer) { mutableListOf() }.apply {
            add(line)
            while (size > MAX_LINES) removeAt(0)
        }
        val style = NotificationCompat.InboxStyle().also { inbox -> shown.forEach(inbox::addLine) }
        val hidden = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Pairline")
            .setContentText("New message")
            .build()
        val notification = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name)
            .setContentText(line)
            .setStyle(style)
            .setNumber(shown.size)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(openChat(peer))
            .setAutoCancel(true)
            .build()
        post(peer, notification)
    }

    /** The chat is on screen: its notification has nothing left to say. */
    fun clear(peer: String) {
        lines.remove(peer)
        manager.cancel(tagFor(peer), MESSAGE_ID)
    }

    /** [MessagingService]'s notification. */
    fun connection(text: String): Notification {
        val disconnect = PendingIntent.getService(
            context, 0,
            Intent(context, MessagingService::class.java).setAction(MessagingService.ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CONNECTIONS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Pairline")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openApp(null))
            .addAction(0, "Disconnect", disconnect)
            .build()
    }

    private fun post(peer: String, notification: Notification) {
        val allowed = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed && manager.areNotificationsEnabled()) manager.notify(tagFor(peer), MESSAGE_ID, notification)
    }

    private fun openChat(peer: String) = openApp(peer)

    private fun openApp(peer: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (peer != null) {
            intent.putExtra(MainActivity.EXTRA_PEER, peer)
            // Android takes intents that differ only in extras for the same
            // one. This keeps each peer's apart, so it opens its own chat.
            intent.setData(Uri.fromParts("pairline-chat", tagFor(peer), null))
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val SERVICE_ID = 1
        private const val MESSAGES = "messages"
        private const val CONNECTIONS = "connections"
        private const val MAX_LINES = 5

        /** For every peer's, told apart by tag. Not [SERVICE_ID]. */
        private const val MESSAGE_ID = 2

        /**
         * The peer's device ID: a hash too long to find another key for.
         * Not the key itself, since Android may log tags.
         */
        private fun tagFor(peer: String) = deviceId(peer.hexToBytes()).toHex()
    }
}
