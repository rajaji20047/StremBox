package com.strembox.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Background release check (KING 2026-12-22): notify with a
// poster when a new movie/series is released.
class ReleaseWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        AppLogs.init(applicationContext)
        val startedAt = System.currentTimeMillis()
        return try {
            val key = tmdbKey()
            if (key.isEmpty()) {
                AppLogs.log("UPDATE", "release check skipped: no TMDB key")
                return Result.success()
            }
            val prefs = applicationContext.getSharedPreferences("strembox_releases", Context.MODE_PRIVATE)
            val seen = prefs.getStringSet("seen", emptySet())?.toMutableSet() ?: mutableSetOf()
            val firstRun = seen.isEmpty()
            var notified = 0
            for (path in listOf(
                "/movie/now_playing?region=IN",
                "/tv/on_the_air",
                "/trending/all/day",
            )) {
                val data = fetchJson("https://api.themoviedb.org/3$path" +
                    (if (path.contains('?')) "&" else "?") + "api_key=$key") ?: continue
                val results = data.optJSONArray("results") ?: continue
                for (i in 0 until minOf(results.length(), 10)) {
                    val item = results.optJSONObject(i) ?: continue
                    val id = item.optInt("id")
                    if (id == 0) continue
                    val title = item.optString("title").ifBlank { item.optString("name") }
                    if (title.isBlank()) continue
                    val tag = "$path:$id"
                    if (tag in seen) continue
                    seen.add(tag)
                    if (!firstRun && notified < 3) {
                        notifyRelease(title, item.optString("poster_path"))
                        notified++
                    }
                }
            }
            while (seen.size > 400) seen.remove(seen.first())
            prefs.edit().putStringSet("seen", seen).apply()
            AppLogs.log("UPDATE", "release check done notified=" + notified +
                " firstRun=" + firstRun + " ms=" +
                (System.currentTimeMillis() - startedAt))
            Result.success()
        } catch (t: Throwable) {
            AppLogs.log("UPDATE", "release check fail " +
                (t.message ?: t.javaClass.simpleName))
            Result.retry()
        }
    }

    private fun tmdbKey(): String = try {
        val obf = BuildConfig.TMDB_API_KEY_OBF
        if (obf.isEmpty()) "" else {
            val bytes = android.util.Base64.decode(obf, android.util.Base64.DEFAULT)
            String(bytes.mapIndexed { i, b ->
                (b.toInt() xor (0x5A + i * 7)).toByte()
            }.toByteArray())
        }
    } catch (_: Throwable) { "" }

    // Through the app DNS system (KING 2026-12-23), like
    // every other TMDB/metadata call.
    private fun fetchJson(url: String): JSONObject? = try {
        val client = DnsSettings.client(applicationContext).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val request = okhttp3.Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) null else JSONObject(text)
        }
    } catch (_: Throwable) { null }

    private fun notifyRelease(title: String, posterPath: String) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("releases", "New releases", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "New movie/series releases" },
            )
        }
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            ctx, title.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(ctx, "releases")
            .setSmallIcon(R.drawable.ic_stat_strembox)
            .setColor(0xFFE50914.toInt())
            .setContentTitle("New release: $title")
            .setContentText("Now available in StremBox")
            .setContentIntent(pending)
            .setAutoCancel(true)
        if (posterPath.isNotBlank()) {
            try {
                val client = DnsSettings.client(applicationContext).newBuilder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS)
                    .build()
                val request = okhttp3.Request.Builder()
                    .url("https://image.tmdb.org/t/p/w500$posterPath")
                    .build()
                val bmp = client.newCall(request).execute().use { response ->
                    response.body?.byteStream()?.let {
                        BitmapFactory.decodeStream(it)
                    }
                }
                if (bmp != null) {
                    builder.setLargeIcon(bmp)
                        .setStyle(NotificationCompat.BigPictureStyle().bigPicture(bmp))
                }
            } catch (_: Throwable) {}
        }
        try {
            NotificationManagerCompat.from(ctx).notify(title.hashCode(), builder.build())
        } catch (_: SecurityException) {}
    }
}
