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
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
 *
 * MediaStyle + session token + transport actions and
 * partial wake / Wi-Fi locks (KING 2026-12-27): the
 * kill evidence showed importance=100, battery
 * exempt, gfx cut -- still oom_kill. The notification
 * was a generic FGS one, never tied to the
 * MediaSession, and no wake lock was ever acquired
 * (permission declared, grep zero). A normal player
 * gives the system both signals; now this does too.
 * Locks are held while playing/buffering and
 * released on pause and on player close.
 */
class PlayerKeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Notification transport action: forward to the
        // player, then refresh the foreground
        // notification below with the current state.
        intent?.getStringExtra(EXTRA_MEDIA_ACTION)?.let { action ->
            try {
                actionHandler?.invoke(action)
            } catch (_: Throwable) {
            }
        }
        intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let {
            lastTitle = it
        }
        if (intent?.hasExtra(EXTRA_PLAYING) == true) {
            lastPlaying = intent.getBooleanExtra(EXTRA_PLAYING, true)
        }
        val notif = buildNotification(this, lastTitle, lastPlaying)
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
            running = true
            syncLocks(this, lastPlaying)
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
        releaseLocks()
        stopForegroundSafe()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        releaseLocks()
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
            runCatching { nm.deleteNotificationChannel(NORMAL_CHANNEL_ID) }
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            // IMPORTANCE_MIN keeps the mediaPlayback foreground service alive
            // while hiding the status-bar icon and keeping the notification quiet.
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Video Playback",
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = "Keeps active video playback running"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(ch)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val OLD_CHANNEL_ID = "strembox_playback"
        private const val MIN_CHANNEL_ID = "strembox_playback_min"
        private const val LOW_CHANNEL_ID = "strembox_playback_low"
        private const val NORMAL_CHANNEL_ID = "strembox_playback_normal"
        private const val CHANNEL_ID = "strembox_playback_quiet"
        private const val NOTIF_ID = 4201
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PLAYING = "playing"
        private const val EXTRA_MEDIA_ACTION = "media_action"
        private const val ACTION_MEDIA = "com.strembox.app.action.MEDIA"

        // Same process as the player, so the session
        // token and the transport-action callback are
        // handed over directly (no IPC/broadcast).
        @Volatile var sessionToken: MediaSession.Token? = null
        @Volatile var actionHandler: ((String) -> Unit)? = null

        @Volatile private var running = false
        @Volatile private var lastTitle = "StremBox"
        @Volatile private var lastPlaying = true

        private var wakeLock: PowerManager.WakeLock? = null
        private var wifiLock: WifiManager.WifiLock? = null

        fun start(context: Context, title: String, playing: Boolean = true) {
            lastTitle = title.take(80).ifBlank { "StremBox" }
            lastPlaying = playing
            try {
                val intent = Intent(context, PlayerKeepAliveService::class.java).apply {
                    putExtra(EXTRA_TITLE, lastTitle)
                    putExtra(EXTRA_PLAYING, playing)
                }
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                PlayerLogs.log("APP", "fgs launch failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        // Play/pause/title change while the service is
        // already foreground: repost the same
        // notification id in place (no FGS restart, so
        // no background-start restriction) and sync the
        // locks with the playing state.
        fun update(context: Context, title: String, playing: Boolean) {
            if (!running) return
            lastTitle = title.take(80).ifBlank { "StremBox" }
            lastPlaying = playing
            syncLocks(context, playing)
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                    as? NotificationManager ?: return
                nm.notify(NOTIF_ID, buildNotification(context, lastTitle, playing))
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            releaseLocks()
            try {
                context.stopService(Intent(context, PlayerKeepAliveService::class.java))
            } catch (_: Throwable) {
            }
        }

        private fun syncLocks(context: Context, playing: Boolean) {
            if (playing) acquireLocks(context) else releaseLocks()
        }

        @Suppress("DEPRECATION")
        private fun acquireLocks(context: Context) {
            var wake = false
            var wifi = false
            try {
                if (wakeLock == null) {
                    val pm = context.applicationContext
                        .getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "StremBox:playback",
                    )?.apply { setReferenceCounted(false) }
                }
                wakeLock?.let {
                    if (!it.isHeld) it.acquire()
                    wake = it.isHeld
                }
            } catch (_: Throwable) {
            }
            try {
                if (wifiLock == null) {
                    val wm = context.applicationContext
                        .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "StremBox:playback")
                        ?.apply { setReferenceCounted(false) }
                }
                wifiLock?.let {
                    if (!it.isHeld) it.acquire()
                    wifi = it.isHeld
                }
            } catch (_: Throwable) {
            }
            PlayerLogs.log("APP", "locks acquired wake=$wake wifi=$wifi")
        }

        private fun releaseLocks() {
            var held = false
            try {
                wakeLock?.let {
                    if (it.isHeld) {
                        held = true
                        it.release()
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                wifiLock?.let {
                    if (it.isHeld) {
                        held = true
                        it.release()
                    }
                }
            } catch (_: Throwable) {
            }
            if (held) PlayerLogs.log("APP", "locks released")
        }

        private fun actionIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, PlayerKeepAliveService::class.java).apply {
                this.action = ACTION_MEDIA
                putExtra(EXTRA_MEDIA_ACTION, action)
            }
            return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun mediaAction(
            context: Context,
            iconRes: Int,
            label: String,
            action: String,
            requestCode: Int,
        ): Notification.Action =
            Notification.Action.Builder(
                Icon.createWithResource(context, iconRes),
                label,
                actionIntent(context, action, requestCode),
            ).build()

        private fun buildNotification(
            context: Context,
            title: String,
            playing: Boolean,
        ): Notification {
            val openIntent = Intent(context, PlayerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val style = Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2)
            sessionToken?.let { style.setMediaSession(it) }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_strembox)
                .setContentTitle(title)
                .setContentText(if (playing) "Playing" else "Paused")
                .setContentIntent(pi)
                .setStyle(style)
                .addAction(
                    mediaAction(
                        context,
                        android.R.drawable.ic_media_previous,
                        "Previous",
                        "previous",
                        11,
                    ),
                )
                .addAction(
                    if (playing) {
                        mediaAction(
                            context,
                            android.R.drawable.ic_media_pause,
                            "Pause",
                            "pause",
                            12,
                        )
                    } else {
                        mediaAction(
                            context,
                            android.R.drawable.ic_media_play,
                            "Play",
                            "play",
                            12,
                        )
                    },
                )
                .addAction(
                    mediaAction(
                        context,
                        android.R.drawable.ic_media_next,
                        "Next",
                        "next",
                        13,
                    ),
                )
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setPriority(Notification.PRIORITY_MIN)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .build()
        }
    }
}
