package dev.brantley.agentbridge.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.brantley.agentbridge.BridgeApp
import dev.brantley.agentbridge.R
import dev.brantley.agentbridge.ui.MainActivity

/**
 * Thin foreground wrapper around [VoiceController].
 *
 * The service exists for one reason: keep the process (and the mic)
 * alive while the phone is locked, asleep or in Doze. All the logic
 * lives in the controller; this class only owns the foreground
 * notification, the microphone foreground-service type, and the partial
 * wakelock that keeps the CPU (and therefore the mic) running with the
 * screen off.
 *
 * Android 14+ requires FOREGROUND_SERVICE_TYPE_MICROPHONE for a service
 * that records audio, and RECORD_AUDIO must be granted or starting it
 * throws. If the permission is missing the service stops itself and the
 * controller reports the error — it never pretends to listen.
 *
 * REBOOT GAP (platform limit, not a bug): a microphone foreground
 * service cannot be started from BOOT_COMPLETED on Android 14+. After
 * a reboot the user must open the app or tap the "Resume listening"
 * notification once — see [VoiceBootReceiver].
 */
class VoiceService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                (application as BridgeApp).voice.stop()
                releaseWakeLock()
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startInForeground()
                acquireWakeLock()
                (application as BridgeApp).voice.start()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        runCatching { (application as BridgeApp).voice.stop() }
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * Partial wakelock: keeps the CPU running (and the mic open) with
     * the screen off. This is the single biggest battery cost in the
     * design — it is held only while the voice layer is on, and the
     * battery-optimisation exemption is what stops Doze from releasing
     * it. Never a full/screen wakelock.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agentbridge:arya").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun startInForeground() {
        ensureChannel()
        val type =
            if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    private fun buildNotification(): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stop =
            PendingIntent.getService(
                this,
                1,
                Intent(this, VoiceService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(getString(R.string.voice_notif_title))
            .setContentText(getString(R.string.voice_notif_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.voice_notif_stop), stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel =
            NotificationChannel(CHANNEL_ID, getString(R.string.voice_notif_channel), NotificationManager.IMPORTANCE_LOW)
        channel.description = getString(R.string.voice_notif_channel_desc)
        manager.createNotificationChannel(channel)
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "arya_voice"
        private const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "dev.brantley.agentbridge.VOICE_STOP"

        fun start(context: android.content.Context) {
            ContextCompat.startForegroundService(context, Intent(context, VoiceService::class.java))
        }

        fun stop(context: android.content.Context) {
            context.startService(Intent(context, VoiceService::class.java).setAction(ACTION_STOP))
        }
    }
}
