package com.strembox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Normal background-playback notification (KING
 * 2026-12-27): a regular ongoing mediaPlayback
 * foreground-service notification that stays active
 * for the whole playback -- foreground, PiP and
 * background alike -- and only goes away when the
 * player closes. Player and home share one process
 * now, so this also holds the whole app at
 * foreground-service priority while playing.
 */
class PlayerKeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "StremBox" }
        val notif = buildNotification(title)
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
            // Success evidence (KING log 2026-12-26): only
            // failure logged, so an oom_kill at PSS 141MB
            // could not tell whether the FGS ever ran.
            PlayerLogs.log("APP", "fgs started type=$fgsType")
            logDiagnosticState()
        } catch (t: Throwable) {
            PlayerLogs.log("APP", "fgs start failed: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopForegroundSafe()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopForegroundSafe()
        super.onDestroy()
    }

    private fun stopForegroundSafe() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    // Diagnostic only (KING 2026-12-27): standby bucket,
    // battery-optimization exemption and the playback
    // channel's actual (possibly user-lowered) importance
    // at playback start -- evidence for the kill, no
    // behaviour change. -1/null means unavailable.
    private fun logDiagnosticState() {
        try {
            val standby = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                (getSystemService(Context.USAGE_STATS_SERVICE)
                    as? UsageStatsManager)?.appStandbyBucket
            } else {
                null
            }
            val batteryExempt = try {
                (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Throwable) {
                null
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager
            val channelImportance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm?.getNotificationChannel(CHANNEL_ID)?.importance
            } else {
                null
            }
            PlayerLogs.log(
                "APP",
                "diag standbyBucket=$standby batteryExempt=$batteryExempt " +
                    "channelImportance=$channelImportance " +
                    "notifEnabled=${nm?.areNotificationsEnabled()}",
            )
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.deleteNotificationChannel(OLD_CHANNEL_ID) }
            runCatching { nm.deleteNotificationChannel(MIN_CHANNEL_ID) }
            runCatching { nm.deleteNotificationChannel(LOW_CHANNEL_ID) }
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            // IMPORTANCE_DEFAULT: a normal playback
            // notification, visible in the shade like any
            // other player's, not a demoted MIN/LOW one
            // (KING 2026-12-27). Silent channel (no sound/
            // vibration below), so normal importance does
            // not alert. Channel importance is immutable
            // once created, hence the new id.
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Video Playback",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Keeps active video playback running"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(title: String): Notification {
        val openIntent = Intent(this, PlayerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_strembox)
            .setContentTitle(title)
            .setContentText("Playing")
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    companion object {
        private const val OLD_CHANNEL_ID = "strembox_playback"
        private const val MIN_CHANNEL_ID = "strembox_playback_min"
        private const val LOW_CHANNEL_ID = "strembox_playback_low"
        private const val CHANNEL_ID = "strembox_playback_normal"
        private const val NOTIF_ID = 4201
        private const val EXTRA_TITLE = "title"

        fun start(context: Context, title: String) {
            try {
                val intent = Intent(context, PlayerKeepAliveService::class.java).apply {
                    putExtra(EXTRA_TITLE, title.take(80))
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                PlayerLogs.log("APP", "fgs launch failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, PlayerKeepAliveService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
