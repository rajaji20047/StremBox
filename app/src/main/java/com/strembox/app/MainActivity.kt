package com.strembox.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var resumed = false
    private var homeRendererDead = false
    private var playerLaunching = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlayerLogs.init(this)
        // Why did the last process die? If playback auto-closed
        // and the app restarted, the system exit reason (low
        // memory / native crash / ANR) is evidence in Player
        // Logs instead of a guess (KING 2026-12-23).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE)
                    as android.app.ActivityManager
                val last = am.getHistoricalProcessExitReasons(
                    packageName, 0, 1,
                ).firstOrNull()
                if (last != null) {
                    PlayerLogs.log(
                        "APP",
                        "last exit reason=${last.reason} " +
                            "status=${last.status} " +
                            "desc=${last.description ?: "-"} process=${last.processName}",
                    )
                }
            } catch (_: Throwable) {}
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }

        webView = createWebView()
        setContentView(webView)
        // Background + notification permission (KING 2026-12-22):
        // poster notification on a new release.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
        }
        try {
            val req = androidx.work.PeriodicWorkRequestBuilder<ReleaseWorker>(
                6, java.util.concurrent.TimeUnit.HOURS,
            ).setConstraints(
                androidx.work.Constraints.Builder()
                    .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                    .build(),
            ).build()
            androidx.work.WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "strembox-releases",
                androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        } catch (_: Throwable) {}
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                // Predictive back (KING 2026-12-23): the gesture
                // progress used to go nowhere -- the screen sat
                // still through the whole swipe, then closed in
                // one jump at commit. Forward start/progress/
                // cancel into the page so the top layer (or home)
                // peeks with the finger and either completes or
                // settles back, like a normal app. Progress is
                // throttled: a JS eval per touch sample would
                // jank the very motion it drives.
                private var lastProgress = -1f
                // Coalesce progress evals (KING 2026-12-23:
                // gesture atak raha hai): a JS eval per touch
                // sample queues behind any busy JS and replays
                // stale positions, so the peek froze then
                // jumped. Only the latest progress is sent, at
                // most once per frame.
                private val progressHandler =
                    android.os.Handler(android.os.Looper.getMainLooper())
                private var pendingProgress: Runnable? = null

                private fun dropPendingProgress() {
                    pendingProgress?.let { progressHandler.removeCallbacks(it) }
                    pendingProgress = null
                }

                override fun handleOnBackStarted(backEvent: BackEventCompat) {
                    dropPendingProgress()
                    lastProgress = 0f
                    webView.evaluateJavascript(
                        "window.handleBackGestureStart&&" +
                            "window.handleBackGestureStart(${backEvent.swipeEdge})",
                        null,
                    )
                }

                override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                    val p = backEvent.progress
                    if (kotlin.math.abs(p - lastProgress) < 0.004f && p < 1f) return
                    lastProgress = p
                    val edge = backEvent.swipeEdge
                    dropPendingProgress()
                    val send = Runnable {
                        pendingProgress = null
                        webView.evaluateJavascript(
                            "window.handleBackGestureProgress&&" +
                                "window.handleBackGestureProgress($p,$edge)",
                            null,
                        )
                    }
                    pendingProgress = send
                    progressHandler.postDelayed(send, 16)
                }

                override fun handleOnBackCancelled() {
                    dropPendingProgress()
                    lastProgress = -1f
                    webView.evaluateJavascript(
                        "window.handleBackGestureCancel&&window.handleBackGestureCancel()",
                        null,
                    )
                }

                override fun handleOnBackPressed() {
                    dropPendingProgress()
                    webView.evaluateJavascript(
                        "(function(){return window.handleAndroidBack?window.handleAndroidBack():false;})()",
                    ) { res ->
                        if (res != "true") {
                            finish()
                        }
                    }
                }
            },
        )
    }

    private fun createWebView(): WebView {
        return WebView(this).apply {
                setBackgroundColor(Color.parseColor("#070708"))
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = true
                    // The app never fetches content:// or file://.
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    // HTTP cache on: posters/backgrounds reuse instead of
                    // re-downloading on slow mobile data every launch.
                    // Addon JSON stays fresh via fetch cache:'no-store'.
                    cacheMode = WebSettings.LOAD_DEFAULT
                    userAgentString = "$userAgentString StremBox/1.0"
                }
                addJavascriptInterface(Bridge(), "Native")
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        if (url.isNullOrBlank()) return false
                        return if (url.startsWith("file:///android_asset/")) {
                            false
                        } else {
                            openExternalUrl(url)
                            true
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: android.webkit.RenderProcessGoneDetail?,
                    ): Boolean {
                        // Playback is the memory peak (mpv cache +
                        // decoder + two WebViews): if the renderer
                        // is killed there and nobody handles it,
                        // Android kills the whole app process --
                        // play karte time auto close / app restart
                        // (KING 2026-12-23). The player overlay
                        // handled its side; this home WebView did
                        // not, and one unhandled WebView kills the
                        // process for both. Recreate and reload;
                        // state returns from localStorage and the
                        // native CS3 backup.
                        PlayerLogs.log(
                            "APP",
                            "home render gone crashed=${detail?.didCrash()}, recreating",
                        )
                        val dead = view ?: return true
                        dead.post {
                            if (isFinishing || isDestroyed) return@post
                            try {
                                (dead.parent as? android.view.ViewGroup)
                                    ?.removeView(dead)
                                dead.destroy()
                            } catch (_: Throwable) {}
                            if (webView !== dead) return@post
                            if (resumed) {
                                webView = createWebView()
                                setContentView(webView)
                                webView.loadUrl("file:///android_asset/index.html")
                            } else {
                                // Player is on top (the memory
                                // peak): do not reload the whole
                                // home page in the background and
                                // re-spend the memory the kill
                                // just freed. Recreate on return.
                                homeRendererDead = true
                            }
                        }
                        return true
                    }
                }
            }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (homeRendererDead) {
            homeRendererDead = false
            webView = createWebView()
            setContentView(webView)
            webView.loadUrl("file:///android_asset/index.html")
            return
        }
        if (::webView.isInitialized) {
            if (webView.parent == null) setContentView(webView)
            setRendererBound(true)
            webView.onResume()
            webView.evaluateJavascript("window.onAppResume&&window.onAppResume()", null)
        }
    }

    // While the player is on top, the home renderer (hundreds
    // of decoded posters) is the expendable process: waive
    // its priority so LMK takes it before the foreground
    // player process (third oom_kill, KING 2026-12-23: main
    // PSS stable 271-286MB, renderer/GPU memory is not in
    // that number). Bound again when home is visible.
    private fun setRendererBound(bound: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!::webView.isInitialized || homeRendererDead) return
        try {
            webView.setRendererPriorityPolicy(
                if (bound) WebView.RENDERER_PRIORITY_BOUND
                else WebView.RENDERER_PRIORITY_WAIVED,
                true,
            )
        } catch (_: Throwable) {}
    }

    override fun onPause() {
        resumed = false
        if (::webView.isInitialized && !homeRendererDead) {
            setRendererBound(false)
            webView.onPause()
            // Player on top = memory peak: drop the WebView
            // HTTP cache from RAM (disk cache stays, posters
            // reload from it on return).
            try { webView.clearCache(false) } catch (_: Throwable) {}
            // Detach from the window while covered: gfx was
            // 126MB of the 358MB PSS at the fourth oom_kill
            // (KING 2026-12-23 16:01 log, avail 1909MB,
            // lowMem=false -- vendor per-app cap). The home
            // page's GPU tiles/textures are the part of gfx
            // we can shed without losing page state; the
            // WebView object and its JS survive detached and
            // reattach on return.
            try {
                (webView.parent as? android.view.ViewGroup)
                    ?.removeView(webView)
            } catch (_: Throwable) {}
            if (playerLaunching) {
                // Detach was not enough: gfx stayed 96-110MB
                // through playback and the vendor killer
                // still landed at PSS 252-315MB with avail
                // ~2GB (KING log 2026-12-23 19:31/19:37,
                // two oom_kills). Destroy the home WebView
                // outright while the player is up -- its
                // tiles/textures are the biggest pool we can
                // shed -- and recreate on return through
                // the same path as a dead renderer; state
                // returns from localStorage and the native
                // CS3 backup, rows repaint from cache.
                playerLaunching = false
                homeRendererDead = true
                try { webView.destroy() } catch (_: Throwable) {}
                // In-flight CS3 catalog/search calls in this
                // process die with the home WebView: they held
                // sockets and pages through playback while the
                // killer counted the app (KING log 2026-12-23
                // 22:52, catalog op failing mid-playback).
                Cs3Host.cancelNetwork()
            }
        }
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // System says memory is tight: shed what can be
        // re-fetched before the low-memory killer takes the
        // whole process mid-playback (OOM kill, KING
        // 2026-12-23). JS drops its in-memory caches too.
        if (level >= TRIM_MEMORY_RUNNING_MODERATE && ::webView.isInitialized && !homeRendererDead) {
            PlayerLogs.log("APP", "trim memory level=$level")
            try { webView.clearCache(false) } catch (_: Throwable) {}
            webView.evaluateJavascript(
                "window.onTrimMemory&&window.onTrimMemory()", null,
            )
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized && !homeRendererDead) {
            try { webView.destroy() } catch (_: Throwable) {}
        }
        super.onDestroy()
    }

    private fun openExternalUrl(rawUrl: String) {
        try {
            val uri = Uri.parse(rawUrl.trim())
            // Only web/magnet links open externally; intent://, file://, etc. do not.
            if (uri.scheme?.lowercase() !in setOf("http", "https", "magnet")) {
                Toast.makeText(this, "No app available to open link", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "No app available to open link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openExternalVideo(rawUrl: String, title: String) {
        // Whole path guarded: a malformed stream URL or a chooser the
        // system rejects must toast, never crash the app.
        try {
            val uri = Uri.parse(rawUrl.trim())
            val isStream = rawUrl.startsWith("http://", true) ||
                rawUrl.startsWith("https://", true) ||
                rawUrl.startsWith("rtsp://", true)
            if (!isStream || uri.scheme.isNullOrBlank()) {
                openExternalUrl(rawUrl)
                return
            }
            // 1) Video players only (any playable app the system finds).
            val videoIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/*")
                putExtra("title", title)
            }
            try {
                startActivity(Intent.createChooser(videoIntent, "Open with player"))
                return
            } catch (_: Throwable) {
            }
            // 2) Any app that can open the link (browser, downloader...).
            val anyIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                putExtra("title", title)
            }
            try {
                startActivity(Intent.createChooser(anyIntent, "Open with"))
                return
            } catch (_: Throwable) {
            }
            // 3) Share sheet always works: send link to any app.
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, rawUrl.trim())
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
            startActivity(Intent.createChooser(shareIntent, "Open / share link"))
        } catch (_: Throwable) {
            try {
                Toast.makeText(
                    this,
                    "Could not open external player",
                    Toast.LENGTH_LONG,
                ).show()
            } catch (_: Throwable) {
            }
        }
    }

    // Details share: poster image + title name, no IMDb id
    // (KING 2026-12-22).
    private fun shareTitlePoster(title: String, posterUrl: String) {
        Thread {
            var file: File? = null
            try {
                if (posterUrl.startsWith("http")) {
                    val conn = URL(posterUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isNotEmpty()) {
                        val dir = File(cacheDir, "shared-posters").apply { mkdirs() }
                        file = File(dir, "poster.jpg").apply { writeBytes(bytes) }
                    }
                }
            } catch (_: Throwable) {}
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        putExtra(Intent.EXTRA_TEXT, title)
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        if (file != null) {
                            type = "image/*"
                            val uri = FileProvider.getUriForFile(
                                this@MainActivity, "$packageName.fileprovider", file)
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newUri(contentResolver, file.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } else {
                            type = "text/plain"
                        }
                    }
                    startActivity(Intent.createChooser(intent, "Share"))
                } catch (_: Throwable) {
                    Toast.makeText(this, "Could not share", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun sharePlayerLogsFile(text: String) {
        try {
            val dir = File(cacheDir, "shared-logs").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            dir.listFiles()?.forEach { old ->
                if (old.name.startsWith("strembox-player-logs-") &&
                    old.lastModified() < cutoff
                ) {
                    old.delete()
                }
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val file = File(dir, "strembox-player-logs-$stamp.txt")
            file.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "StremBox Player Logs")
                clipData = ClipData.newUri(contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share player logs .txt"))
        } catch (_: Throwable) {
            Toast.makeText(
                this,
                "Could not share player logs",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // Lowest-latency auto-play probe (KING 2026-12-21: pressing
    // Play plays the lowest-latency link). Each
    // candidate gets one small range GET in parallel; latency
    // is time to first byte. HTML answers (landing pages) and
    // HTTP errors are not playable, whatever their latency.
    private fun probeLinkLatency(url: String, headers: JSONObject?): JSONObject {
        val startedNs = System.nanoTime()
        var current = url.trim()
        var status = 0
        var contentType = ""
        try {
            repeat(6) {
                val uri = Uri.parse(current)
                if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) {
                    return JSONObject().put("ok", false).put("ms", -1)
                }
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3_000
                    readTimeout = 3_000
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("Range", "bytes=0-262143")
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
                    )
                    if (headers != null) {
                        val keys = headers.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                                .replace("\r", "").replace("\n", "").trim()
                            val v = headers.optString(k, "")
                                .replace("\r", "").replace("\n", "").trim()
                            if (k.isNotBlank() && v.isNotBlank() &&
                                k.lowercase(Locale.ROOT) !in setOf("range", "host", "content-length", "connection", "transfer-encoding")
                            ) {
                                setRequestProperty(k, v)
                            }
                        }
                    }
                }
                try {
                    status = conn.responseCode
                    contentType = conn.contentType.orEmpty()
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        val location = conn.getHeaderField("Location")
                        if (!location.isNullOrBlank()) {
                            current = URL(URL(current), location).toString()
                            return@repeat
                        }
                    }
                    if (status !in 200..299) {
                        return JSONObject()
                            .put("ok", false).put("ms", -1).put("status", status)
                    }
                    // Real total size for the 3GB cap / ranking:
                    // Content-Range total on 206, else length.
                    val totalSize = conn.getHeaderField("Content-Range")
                        ?.substringAfter('/', "")?.toLongOrNull()
                        ?: conn.contentLengthLong.takeIf { it > 0L } ?: 0L
                    if (contentType.contains("text/html", true)) {
                        return JSONObject()
                            .put("ok", false).put("ms", -1)
                            .put("status", status).put("ct", contentType)
                    }
                    // Latency = first byte; then read up to
                    // 512KB to measure real download speed, so
                    // ranking can pick least-buffering, not just
                    // fastest-answering (KING 2026-12-21).
                    var firstByteMs = -1L
                    var firstByteNs = 0L
                    var bytes = 0L
                    var looksHtml = false
                    conn.inputStream.use { input ->
                        val buf = ByteArray(32768)
                        while (bytes < 262144L) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (firstByteMs < 0L) {
                                firstByteNs = System.nanoTime()
                                firstByteMs = (firstByteNs - startedNs) / 1_000_000L
                                // HTML page served as octet-stream
                                // is a landing page, not media.
                                val head = String(buf, 0, minOf(n, 512),
                                    Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
                                looksHtml = head.startsWith("<!doctype") ||
                                    head.startsWith("<html")
                            }
                            bytes += n
                        }
                    }
                    if (looksHtml) {
                        return JSONObject().put("ok", false).put("ms", -1)
                            .put("status", status).put("ct", contentType)
                    }
                    // Speed after first byte only; TTFB is already
                    // counted as latency, not twice.
                    val readMs = if (firstByteNs > 0L)
                        ((System.nanoTime() - firstByteNs) / 1_000_000L).coerceAtLeast(1L) else 1L
                    val kbps = if (bytes > 0L) bytes * 8L / readMs else 0L
                    val totalMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                    return JSONObject()
                        .put("ok", true)
                        .put("ms", if (firstByteMs >= 0L) firstByteMs else totalMs)
                        .put("kbps", kbps).put("size", totalSize)
                        .put("status", status).put("ct", contentType)
                } finally {
                    try { conn.disconnect() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
        }
        return JSONObject().put("ok", false).put("ms", -1).put("status", status)
    }

    private fun probeLinks(requestId: String, json: String) {
        Thread {
            val results = JSONArray()
            try {
                val arr = JSONArray(json)
                val count = minOf(arr.length(), 20)
                if (count > 0) {
                    val pool = Executors.newFixedThreadPool(minOf(8, count))
                    val latch = CountDownLatch(count)
                    val slots = arrayOfNulls<JSONObject>(count)
                    for (n in 0 until count) {
                        val row = arr.optJSONObject(n)
                        pool.execute {
                            try {
                                if (row != null) {
                                    val r = probeLinkLatency(
                                        row.optString("url", ""),
                                        row.optJSONObject("headers"),
                                    )
                                    r.put("i", row.optInt("i", -1))
                                    slots[n] = r
                                }
                            } catch (_: Throwable) {
                            } finally {
                                latch.countDown()
                            }
                        }
                    }
                    latch.await(4, TimeUnit.SECONDS)
                    pool.shutdownNow()
                    for (slot in slots) {
                        if (slot != null) results.put(slot)
                    }
                }
            } catch (_: Throwable) {
            }
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.__probeLinksResult&&window.__probeLinksResult(" +
                            "${JSONObject.quote(requestId)}," +
                            "${JSONObject.quote(results.toString())})",
                        null,
                    )
                }
            }
        }.apply { isDaemon = true; start() }
    }

    inner class Bridge {

        // CS3 repo/plugin state is also saved natively: if the WebView
        // localStorage quota fills up, catalogs must not disappear
        // on restart (KING 2026-12-23).
        @JavascriptInterface
        fun setCs3State(json: String) {
            getSharedPreferences("cs3_state", MODE_PRIVATE).edit()
                .putString("state", json).apply()
        }

        @JavascriptInterface
        fun getCs3State(): String =
            getSharedPreferences("cs3_state", MODE_PRIVATE)
                .getString("state", "") ?: ""

        @JavascriptInterface
        fun cs3Call(requestId: String, json: String) {
            Cs3Host.attach(this@MainActivity)
            Cs3Host.call(this@MainActivity, requestId, json) { id, out ->
                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.__cs3Result&&window.__cs3Result(" +
                            JSONObject.quote(id) + "," + JSONObject.quote(out) + ")",
                        null,
                    )
                }
            }
        }

        @JavascriptInterface
        fun probeLinks(requestId: String, json: String) {
            this@MainActivity.probeLinks(requestId, json)
        }

        @JavascriptInterface
        fun playStream(
            key: String,
            isExternal: Boolean,
            url: String,
            title: String,
            sourcesJson: String,
            imdbId: String,
            episodesJson: String,
            poster: String,
            headersJson: String,
            logo: String,
        ) {
            if (url.isBlank()) return
            val scheme = Uri.parse(url.trim()).scheme?.lowercase()
            if (!isExternal && scheme !in setOf("http", "https", "rtsp")) return
            runOnUiThread {
                if (isExternal) {
                    openExternalVideo(url, title)
                    return@runOnUiThread
                }
                val resumeMs = PlayerPrefs.getPositionMs(this@MainActivity, key)
                // No url here: the last link is saved only when
                // a source actually starts in the player, so a
                // dead source is not remembered as the best.
                PlayerPrefs.recordLaunch(this@MainActivity, key, title, poster)
                val epToken = if (episodesJson.isNotBlank()) {
                    PlayerActivity.storeLaunchEpisodes(this@MainActivity, key, episodesJson)
                } else {
                    ""
                }
                val intent = Intent(this@MainActivity, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_KEY, key)
                    putExtra(PlayerActivity.EXTRA_URL, url)
                    putExtra(PlayerActivity.EXTRA_TITLE, title)
                    putExtra(PlayerActivity.EXTRA_SOURCES, sourcesJson)
                    putExtra(PlayerActivity.EXTRA_IMDB, imdbId)
                    putExtra(PlayerActivity.EXTRA_POSTER, poster)
                    putExtra(PlayerActivity.EXTRA_LOGO, logo)
                    putExtra(PlayerActivity.EXTRA_RESUME_MS, resumeMs)
                    if (headersJson.isNotBlank()) putExtra(PlayerActivity.EXTRA_HEADERS, headersJson)
                    if (epToken.isNotBlank()) putExtra(PlayerActivity.EXTRA_EPISODES_TOKEN, epToken)
                }
                // Playback is the memory peak (OOM kill,
                // KING 2026-12-23): home background work
                // (catalog refresh, metadata prefetch, logo
                // retries) stops while the player is open;
                // onAppResume restarts what was deferred.
                webView.evaluateJavascript(
                    "window.onPlayerOpen&&window.onPlayerOpen()", null,
                )
                playerLaunching = true
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun openExternalVideo(url: String, title: String) {
            if (url.isBlank()) return
            runOnUiThread {
                // List the phone's players directly (KING
                // 2026-12-22): query them and put an explicit option
                // for each player in the chooser.
                try {
                    val uri = Uri.parse(url.trim())
                    val view = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "video/*")
                        putExtra("title", title)
                    }
                    val players = packageManager.queryIntentActivities(view, 0)
                        .filter { it.activityInfo.packageName != packageName }
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url.trim())
                        putExtra(Intent.EXTRA_SUBJECT, title)
                    }
                    val chooser = Intent.createChooser(send, "Open with player")
                    if (players.isNotEmpty()) {
                        val initial = players.map { info ->
                            val explicit = Intent(view).apply {
                                setClassName(info.activityInfo.packageName, info.activityInfo.name)
                            }
                            android.content.pm.LabeledIntent(
                                explicit, info.activityInfo.packageName,
                                info.loadLabel(packageManager), info.iconResource,
                            )
                        }.toTypedArray()
                        chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, initial)
                    }
                    startActivity(chooser)
                } catch (_: Throwable) {
                    openExternalVideo(url, title)
                }
            }
        }

        @JavascriptInterface
        fun downloadUpdate(url: String) {
            runOnUiThread {
                try {
                    val req = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                        setTitle("StremBox update")
                        setDescription("Downloading update")
                        setNotificationVisibility(
                            android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(
                            android.os.Environment.DIRECTORY_DOWNLOADS, "StremBox-update.apk")
                        setMimeType("application/vnd.android.package-archive")
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Downloading update…", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                    openExternalUrl(url)
                }
            }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            if (url.isBlank()) return
            runOnUiThread { openExternalUrl(url) }
        }

        @JavascriptInterface
        fun getAllProgress(): String = PlayerPrefs.getAllProgressJson(this@MainActivity)

        @JavascriptInterface
        fun clearProgress(key: String) {
            PlayerPrefs.clearProgress(this@MainActivity, key)
        }

        @JavascriptInterface
        fun recordLaunch(key: String, title: String, poster: String, url: String, label: String) {
            PlayerPrefs.recordLaunch(this@MainActivity, key, title, poster, url, label)
        }

        @JavascriptInterface
        fun getLastLink(key: String): String = PlayerPrefs.getLastLinkJson(this@MainActivity, key)

        @JavascriptInterface
        fun getAllLastLinks(): String = PlayerPrefs.getAllLastLinksJson(this@MainActivity)

        @JavascriptInterface
        fun setLandscape(on: Boolean) {
            runOnUiThread {
                requestedOrientation = if (on) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }

        @JavascriptInterface
        fun clearCache() {
            runOnUiThread {
                // Only the WebView HTTP cache (disk + RAM); local storage,
                // addons, settings and Continue Watching are not wiped.
                webView.clearCache(true)
                Toast.makeText(this@MainActivity, "WebView cache cleared", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("StremBox", text))
            }
        }

        @JavascriptInterface
        fun getPlayerLogs(): String = PlayerLogs.read()

        @JavascriptInterface
        fun shareTitle(title: String, posterUrl: String) {
            runOnUiThread { shareTitlePoster(title, posterUrl) }
        }

        @JavascriptInterface
        fun sharePlayerLogs(): Boolean {
            val text = PlayerLogs.read()
            if (text.isBlank()) return false
            runOnUiThread { sharePlayerLogsFile(text) }
            return true
        }

        @JavascriptInterface
        fun clearPlayerLogs() {
            PlayerLogs.clear()
        }

        @JavascriptInterface
        fun getAppVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.3.9"
        } catch (_: Throwable) {
            "1.3.9"
        }

        @JavascriptInterface
        fun setHwDecodeMpv(on: Boolean) {
            PlayerPrefs.setHwDecodeMpv(this@MainActivity, on)
        }

        @JavascriptInterface
        fun getDecoderMode(): String = PlayerPrefs.getDecoderMode(this@MainActivity)

        @JavascriptInterface
        fun getTmdbKey(): String = try {
            val obf = BuildConfig.TMDB_API_KEY_OBF
            if (obf.isEmpty()) "" else {
                val bytes = android.util.Base64.decode(obf, android.util.Base64.DEFAULT)
                String(bytes.mapIndexed { i, b ->
                    (b.toInt() xor (0x5A + i * 7)).toByte()
                }.toByteArray())
            }
        } catch (_: Throwable) { "" }

        @JavascriptInterface
        fun getAppAbi(): String = try {
            when {
                android.os.Process.is64Bit() -> "ARM64"
                else -> "v7"
            }
        } catch (_: Throwable) {
            "ARM64"
        }
    }
}
