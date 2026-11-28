package dev.brantley.agentbridge.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.brantley.agentbridge.R

/**
 * After a reboot, Arya listening is dead until the user taps once.
 *
 * Android 14+ forbids starting a microphone foreground service from
 * BOOT_COMPLETED, so this receiver does NOT start the service — it posts
 * a high-priority "Tap to resume Arya listening" notification. Tapping
 * it is a user interaction with the app's notification, which IS an
 * exemption, so the tap starts [VoiceService] via a foreground-service
 * PendingIntent.
 *
 * The same notification is the recovery path after an app update or a
 * force-stop: listening never restarts itself silently.
 */
class VoiceBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel =
            NotificationChannel(CHANNEL_ID, context.getString(R.string.voice_boot_channel), NotificationManager.IMPORTANCE_HIGH)
        channel.description = context.getString(R.string.voice_boot_channel_desc)
        manager.createNotificationChannel(channel)
        val resume =
            PendingIntent.getForegroundService(
                context,
                0,
                Intent(context, VoiceService::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(context.getString(R.string.voice_boot_title))
                .setContentText(context.getString(R.string.voice_boot_text))
                .setContentIntent(resume)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val CHANNEL_ID = "arya_voice_boot"
        private const val NOTIFICATION_ID = 43
    }
}
