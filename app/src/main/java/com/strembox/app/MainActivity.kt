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
import android.os.PowerManager
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var rootLayout: FrameLayout? = null
    private var splashOverlay: PulseSplashOverlay? = null
    private var pageReady = false
    private var notifPrompted = false
    private var notifPromptInFlight = false
    private var notifPending = false

    private fun scheduleNotificationPrompt(delayMs: Long) {
        if (notifPrompted || isFinishing || isDestroyed) return
        notifPending = true
        val target = rootLayout ?: return
        target.postDelayed({ maybeRequestNotifications() }, delayMs)
    }

    private fun maybeRequestNotifications() {
        if (notifPrompted || isFinishing || isDestroyed) return
        if (!resumed || splashOverlay != null || playerLaunching) return
        if (Build.VERSION.SDK_INT < 33) {
            notifPrompted = true
            notifPending = false
            scheduleBatteryExemptionPrompt(600L)
            return
        }
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifPrompted = true
            notifPending = false
            scheduleBatteryExemptionPrompt(600L)
            return
        }
        notifPrompted = true
        notifPending = false
        notifPromptInFlight = true
        val ok = runCatching {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
        }.isSuccess
        if (!ok) notifPromptInFlight = false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41) {
            notifPromptInFlight = false
            scheduleBatteryExemptionPrompt(600L)
        }
    }

    // No battery restrictions (KING 2026-12-27): the
    // kill-session diag log showed batteryExempt=false
    // while everything else was foreground/active, so
    // ask for the exemption once per launch, after the
    // notification prompt, home visible. State logged
    // so the next diag line proves it took.
    private var batteryPrompted = false

    private fun batteryPrefs() = getSharedPreferences("strembox_prefs", MODE_PRIVATE)

    private fun batteryExempt(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .isIgnoringBatteryOptimizations(packageName)
    } catch (_: Throwable) {
        false
    }

    private fun scheduleBatteryExemptionPrompt(delayMs: Long) {
        if (batteryPrompted || isFinishing || isDestroyed) return
        val target = rootLayout
            ?: if (::webView.isInitialized) webView else return
        target.postDelayed({ maybeRequestBatteryExemption() }, delayMs)
    }

    private fun maybeRequestBatteryExemption() {
        if (batteryPrompted || isFinishing || isDestroyed) return
        if (!resumed || splashOverlay != null || playerLaunching) return
        val exempt = batteryExempt()
        AppLogs.log("APP", "batteryExempt=$exempt")
        batteryPrompted = true
        if (exempt) {
            batteryPrefs().edit().putBoolean("battery_prompted", true).apply()
            return
        }
        if (batteryPrefs().getBoolean("battery_prompted", false)) return
        batteryPrefs().edit().putBoolean("battery_prompted", true).apply()
        val ok = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.isSuccess
        if (!ok) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                )
            }
        }
    }
    // In-flight JS fetch calls (DNS bridge), by request id,
    // so an AbortSignal in the page cancels the real call.
    private val httpFetchCalls =
        java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()
    // Prefetch can fail the same host for many titles at
    // once: one NET line a minute per host/status, not spam.
    private val netLogAt =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun logNetOnce(key: String, message: String) {
        val now = System.currentTimeMillis()
        if (now - (netLogAt[key] ?: 0L) < 60_000L) return
        netLogAt[key] = now
        AppLogs.log("NET", message)
    }
    private var resumed = false
    private var homeRendererDead = false
    private var playerLaunching = false
    // Predictive-back progress coalescing: only the latest
    // value is kept, flushed once per frame.
    private var backProgressValue = 0f
    private var backSwipeEdge = 0
    private var backFrameScheduled = false
    private val backFrameCallback = Choreographer.FrameCallback {
        backFrameScheduled = false
        if (!::webView.isInitialized || homeRendererDead) return@FrameCallback
        val p = String.format(Locale.US, "%.4f", backProgressValue)
        webView.evaluateJavascript(
            "window.handleAndroidBackProgress&&" +
                "window.handleAndroidBackProgress($p,$backSwipeEdge)",
            null,
        )
    }

    private fun clearPendingBackProgress() {
        if (backFrameScheduled) {
            Choreographer.getInstance()
                .removeFrameCallback(backFrameCallback)
            backFrameScheduled = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlayerLogs.init(this)
        AppLogs.init(this)
        AppLogs.log("APP", "app start version=" +
            (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Throwable) { "?" }))
        // Why did the last process die? If playback auto-closed
        // and the app restarted, the system exit reason (low
        // memory / native crash / ANR) is evidence instead of
        // a guess (KING 2026-12-23). Player process exit goes
        // to Player Logs, everything else to App Logs (KING
        // 2026-12-24: Player Logs only player).
        // Kill/restart vs normal cold start (KING
        // 2026-12-25): straight to home on any launch. If the last main process was
        // killed (system low-memory/signal/crash/ANR, or
        // the task was removed) the launch is flagged
        // #kill so home lands settled, no intro replay.
        // savedInstanceState means the task survived a
        // process death: also a kill restart.
        var killRestart = savedInstanceState != null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE)
                    as android.app.ActivityManager
                val exits = am.getHistoricalProcessExitReasons(
                    packageName, 0, 5,
                )
                val last = exits.firstOrNull()
                if (last != null) {
                    // Diagnostic only (KING 2026-12-27):
                    // timestamp/importance/pss/rss say when
                    // the process died and whether the
                    // system still counted it foreground
                    // (100) / foreground-service (125) or
                    // had demoted it to cached (400) --
                    // evidence for the kill, no behaviour
                    // change.
                    val msg = "last exit reason=${last.reason} " +
                        "status=${last.status} " +
                        "desc=${last.description ?: "-"} process=${last.processName} " +
                        "exitTs=${last.timestamp} " +
                        "importance=${last.importance} " +
                        "pssKb=${last.pss} rssKb=${last.rss}"
                    if (last.processName.endsWith(":player")) {
                        PlayerLogs.log("APP", msg)
                    } else {
                        AppLogs.log("APP", msg)
                    }
                }
                val mainExit = exits.firstOrNull {
                    it.processName == packageName
                }
                if (mainExit != null) {
                    killRestart = killRestart || mainExit.reason in setOf(
                        android.app.ApplicationExitInfo.REASON_SIGNALED,
                        android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                        android.app.ApplicationExitInfo.REASON_CRASH,
                        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE,
                        android.app.ApplicationExitInfo.REASON_ANR,
                        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                        // REASON_USER_REQUESTED is NOT here:
                        // recents swipe / force stop / update
                        // install is the user closing the app
                        // himself, so the next launch is a
                        // normal cold start, not a kill.
                        // Only system kills count.
                        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED,
                    )
                }
            } catch (_: Throwable) {}
        }
        AppLogs.log("APP", "launch " +
            if (killRestart) "kill-restart"
            else "cold start")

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                splashScreen.setOnExitAnimationListener { splashView ->
                    splashView.remove()
                }
            } catch (_: Throwable) {}
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
        }
        rootLayout = root
        setContentView(root)
        if (!killRestart) {
            val splash = PulseSplashOverlay(this) {
                splashOverlay = null
                notifPending = true
                if (pageReady) {
                    scheduleNotificationPrompt(250L)
                } else {
                    // Fallback so the prompt still runs if splashReady is slow,
                    // while preferring to wait for the visible home screen.
                    scheduleNotificationPrompt(1500L)
                }
            }
            splashOverlay = splash
            root.addView(
                splash,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            splash.start()
        }

        webView = createWebView()
        root.addView(
            webView,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // Ask for notification permission once the current screen is visible
        // (after splash and initial page paint, never over a blank black view).
        if (splashOverlay == null) {
            notifPending = true
            root.postDelayed({
                if (!notifPrompted && pageReady) maybeRequestNotifications()
                else if (!notifPrompted) scheduleNotificationPrompt(1500L)
            }, 600L)
        }
        // Defer WorkManager scheduling off the cold-start splash window so
        // its SQLite/IPC setup never steals opening animation frames.
        root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            try {
                val req = androidx.work.PeriodicWorkRequestBuilder<ReleaseWorker>(
                    12, java.util.concurrent.TimeUnit.HOURS,
                ).setConstraints(
                    androidx.work.Constraints.Builder()
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                ).build()
                androidx.work.WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
                    "strembox-releases",
                    androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
                    req,
                )
            } catch (_: Throwable) {}
        }, 2500L)
        if (killRestart) {
            webView.loadUrl("file:///android_asset/index.html#kill")
        } else {
            // Let the splash draw its opening pulse frames before WebView
            // starts heavy HTML/CSS/JS parsing and blur shader compilation.
            root.postDelayed({
                if (!isFinishing && !isDestroyed && !homeRendererDead) {
                    webView.loadUrl("file:///android_asset/index.html")
                }
            }, 140L)
        }

        // Predictive back, second attempt (KING 2026-12-24),
        // optimized for this app on his phone: progress is
        // coalesced to the LATEST value once per display
        // frame (Choreographer), never queued -- a stale
        // position replaying after the finger moved on was
        // one of the first attempt's stutters. The page
        // moves only the top layer/sheet with a transform;
        // commit/cancel clear any pending frame first so a
        // late progress can never land after the settle.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackStarted(backEvent: BackEventCompat) {
                    clearPendingBackProgress()
                    webView.evaluateJavascript(
                        "window.handleAndroidBackStart&&" +
                            "window.handleAndroidBackStart(${backEvent.swipeEdge})",
                        null,
                    )
                }

                override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                    backProgressValue = backEvent.progress
                    backSwipeEdge = backEvent.swipeEdge
                    if (!backFrameScheduled) {
                        backFrameScheduled = true
                        Choreographer.getInstance()
                            .postFrameCallback(backFrameCallback)
                    }
                }

                override fun handleOnBackCancelled() {
                    clearPendingBackProgress()
                    webView.evaluateJavascript(
                        "window.handleAndroidBackCancel&&" +
                            "window.handleAndroidBackCancel()",
                        null,
                    )
                }

                override fun handleOnBackPressed() {
                    clearPendingBackProgress()
                    // No result round-trip: the page finishes the
                    // activity itself at the root via the bridge
                    // (fast back, KING 2026-12-24). Page not
                    // loaded yet also finishes, as before.
                    webView.evaluateJavascript(
                        "if(window.handleAndroidBack){window.handleAndroidBack()}else{Native.finishApp()}",
                        null,
                    )
                }
            },
        )
    }

    private fun createWebView(): WebView {
        return WebView(this).apply {
                setBackgroundColor(Color.parseColor("#000000"))
                overScrollMode = View.OVER_SCROLL_NEVER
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

                    // Poster/logo images through the app DNS
                    // system (KING 2026-12-23): WebView loads
                    // <img> with system DNS, so art on a
                    // blocked host died even when the catalog
                    // itself came through DoH. Only image GETs
                    // are intercepted; any failure returns
                    // null and WebView retries on system DNS,
                    // so this can only help, never break art
                    // that loaded before. System DNS pick =
                    // no intercept at all.
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val req = request ?: return null
                        if (!req.method.equals("GET", true)) return null
                        val url = req.url?.toString() ?: return null
                        if (!url.startsWith("http://", true) &&
                            !url.startsWith("https://", true)
                        ) return null
                        val accept = req.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals("Accept", true) }
                            ?.value.orEmpty()
                        if (!accept.contains("image/", true)) return null
                        if (DnsSettings.currentId(this@MainActivity) ==
                            "system"
                        ) return null
                        return try {
                            val builder = okhttp3.Request.Builder().url(url)
                            req.requestHeaders?.forEach { (k, v) ->
                                if (!k.equals("Host", true) &&
                                    !k.equals("Connection", true)
                                ) {
                                    runCatching { builder.header(k, v) }
                                }
                            }
                            val response = DnsSettings.client(this@MainActivity)
                                .newCall(builder.build()).execute()
                            val body = response.body
                            if (body == null) {
                                response.close()
                                return null
                            }
                            val contentType = body.contentType()
                            val mime = contentType?.let {
                                "${it.type}/${it.subtype}"
                            } ?: "application/octet-stream"
                            val headers = mutableMapOf<String, String>()
                            for (name in response.headers.names()) {
                                response.header(name)?.let { headers[name] = it }
                            }
                            WebResourceResponse(
                                mime,
                                contentType?.charset()?.name(),
                                response.code,
                                response.message.ifBlank { "OK" },
                                headers,
                                body.byteStream(),
                            )
                        } catch (_: Throwable) {
                            null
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
                        AppLogs.log(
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
                                rootLayout = null
                                setContentView(webView)
                                // Renderer was killed: home
                                // directly.
                                webView.loadUrl("file:///android_asset/index.html#kill")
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
        notifPromptInFlight = false
        AppLogs.log("APP", "resume homeRendererDead=" + homeRendererDead)
        if (batteryPrompted) {
            AppLogs.log("APP", "batteryExempt=" + batteryExempt())
        }
        if (homeRendererDead) {
            homeRendererDead = false
            webView = createWebView()
            rootLayout = null
            setContentView(webView)
            // Return from the player (KING 2026-12-25):
            // cached home/details paint directly, no logo.
            // The home WebView was destroyed for playback
            // (or its renderer killed); recreate here.
            webView.loadUrl("file:///android_asset/index.html#return")
            return
        }
        if (::webView.isInitialized) {
            if (webView.parent == null) {
                val root = rootLayout
                if (root != null) {
                    root.addView(
                        webView,
                        0,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                } else {
                    setContentView(webView)
                }
            }
            setRendererBound(true)
            webView.onResume()
            webView.evaluateJavascript("window.onAppResume&&window.onAppResume()", null)
        }
        if (notifPending && !notifPrompted && pageReady && splashOverlay == null && !playerLaunching) {
            scheduleNotificationPrompt(300L)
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
        AppLogs.log("APP", "pause playerLaunching=" + playerLaunching +
            " notifInFlight=" + notifPromptInFlight)
        resumed = false
        if (::webView.isInitialized && !homeRendererDead) {
            if (playerLaunching) {
                setRendererBound(false)
                webView.onPause()
                try { webView.clearCache(false) } catch (_: Throwable) {}
                try {
                    (webView.parent as? android.view.ViewGroup)
                        ?.removeView(webView)
                } catch (_: Throwable) {}
                // Destroy the home WebView outright while the
                // player is up. Keeping the page shell alive
                // light (2026-12-25) brought the crash back:
                // KING log 2026-12-25 18:18-19:26, the waived
                // home renderer was killed ~20s into every
                // playback and the vendor killer then took
                // the player process (oom_kill at player PSS
                // 131MB in PiP and 225MB, avail ~2GB) and
                // once the home process itself -- the
                // resident shell + JS heap counted against
                // the app through playback. Destroy sheds
                // renderer, tiles and JS heap together;
                // return recreates through homeRendererDead
                // and paints cached home/details directly
                // (#return, no logo splash).
                playerLaunching = false
                homeRendererDead = true
                // Stop in-flight art loads and blank the page
                // before destroy: destroy alone left the
                // compositor textures resident in this
                // process through playback (KING log
                // 2026-12-27: gfx 58MB first launch, 126MB
                // second, same stream). Return recreates
                // the WebView through #return either way.
                try { webView.stopLoading() } catch (_: Throwable) {}
                try { webView.loadUrl("about:blank") } catch (_: Throwable) {}
                try { webView.destroy() } catch (_: Throwable) {}
                AppLogs.log("APP", "home shed for playback (destroy)")
                // In-flight CS3 catalog/search calls in this
                // process held sockets and pages through
                // playback while the killer counted the app
                // (KING log 2026-12-23 22:52, catalog op
                // failing mid-playback). Cancel them; the
                // deferred catalog load runs on return.
                Cs3Host.cancelNetwork()
            } else if (!notifPromptInFlight) {
                // Keep WebView attached during onPause so translucent
                // permission popups and dialogs appear directly over the
                // current screen instead of a black root background.
                // Full background detach happens in onStop().
                webView.onPause()
            }
        }
        super.onPause()
    }

    override fun onStop() {
        if (::webView.isInitialized && !homeRendererDead &&
            !playerLaunching && !isChangingConfigurations
        ) {
            setRendererBound(false)
            webView.onPause()
            try { webView.clearCache(false) } catch (_: Throwable) {}
            try {
                (webView.parent as? android.view.ViewGroup)
                    ?.removeView(webView)
            } catch (_: Throwable) {}
            DnsSettings.evictIdleConnections()
        }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // System says memory is tight: shed what can be
        // re-fetched before the low-memory killer takes the
        // whole process mid-playback (OOM kill, KING
        // 2026-12-23). JS drops its in-memory caches too.
        if (level >= TRIM_MEMORY_RUNNING_MODERATE && ::webView.isInitialized && !homeRendererDead) {
            AppLogs.log("APP", "trim memory level=$level")
            try { webView.clearCache(false) } catch (_: Throwable) {}
            DnsSettings.evictIdleConnections()
            webView.evaluateJavascript(
                "window.onTrimMemory&&window.onTrimMemory()", null,
            )
        }
    }

    override fun onDestroy() {
        splashOverlay?.cancel()
        splashOverlay = null
        clearPendingBackProgress()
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
                AppLogs.log("APP", "external open blocked scheme=" + uri.scheme)
                Toast.makeText(this, "No app available to open link", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            AppLogs.log("APP", "external open " + uri.scheme + "://" + (uri.host ?: ""))
        } catch (t: Throwable) {
            AppLogs.log("APP", "external open fail " + (t.message ?: t.javaClass.simpleName))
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
        AppLogs.log("APP", "share title \"" + title.take(60) + "\" poster=" +
            posterUrl.startsWith("http"))
        Thread {
            var file: File? = null
            try {
                if (posterUrl.startsWith("http")) {
                    val client = DnsSettings.client(this).newBuilder()
                        .connectTimeout(8, TimeUnit.SECONDS)
                        .readTimeout(8, TimeUnit.SECONDS)
                        .build()
                    val request = okhttp3.Request.Builder()
                        .url(posterUrl)
                        .header("User-Agent", "Mozilla/5.0")
                        .build()
                    val bytes = client.newCall(request).execute().use { response ->
                        response.body?.bytes() ?: ByteArray(0)
                    }
                    if (bytes.isNotEmpty()) {
                        val dir = File(cacheDir, "shared-posters").apply { mkdirs() }
                        file = File(dir, "poster.jpg").apply { writeBytes(bytes) }
                    }
                }
            } catch (t: Throwable) {
                AppLogs.log("APP", "share poster fetch fail " +
                    (t.message ?: t.javaClass.simpleName))
            }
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

    private fun sharePlayerLogsFile(text: String) =
        shareLogsFile(text, "strembox-player-logs-", "StremBox Player Logs", "Share player logs .txt")

    private fun shareLogsFile(text: String, prefix: String, subject: String, chooser: String) {
        try {
            val dir = File(cacheDir, "shared-logs").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            dir.listFiles()?.forEach { old ->
                if (old.name.startsWith(prefix) &&
                    old.lastModified() < cutoff
                ) {
                    old.delete()
                }
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val file = File(dir, "$prefix$stamp.txt")
            file.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subject)
                clipData = ClipData.newUri(contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, chooser))
        } catch (_: Throwable) {
            Toast.makeText(
                this,
                "Could not share logs",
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
        // Probe through the app DNS system (KING 2026-12-23):
        // a link whose host the carrier DNS intercepts probed
        // dead and lost the auto-play pick even though the
        // stream itself was up. No cache: latency must be the
        // network, not a stored response.
        val client = DnsSettings.client(this).newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cache(null)
            .build()
        try {
            var hops = 0
            while (hops < 6) {
                hops++
                val uri = Uri.parse(current)
                if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) {
                    return JSONObject().put("ok", false).put("ms", -1)
                }
                val builder = okhttp3.Request.Builder()
                    .url(current)
                    .header("Range", "bytes=0-262143")
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Cache-Control", "no-store")
                    .header(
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
                            runCatching { builder.header(k, v) }
                        }
                    }
                }
                var redirectTo: String? = null
                client.newCall(builder.build()).execute().use { response ->
                    status = response.code
                    contentType = response.body?.contentType()?.toString().orEmpty()
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        val location = response.header("Location")
                        if (!location.isNullOrBlank()) {
                            redirectTo = URL(URL(current), location).toString()
                            return@use
                        }
                    }
                    if (status !in 200..299) {
                        return JSONObject()
                            .put("ok", false).put("ms", -1).put("status", status)
                    }
                    // Real total size for the 3GB cap / ranking:
                    // Content-Range total on 206, else length.
                    val totalSize = response.header("Content-Range")
                        ?.substringAfter('/', "")?.toLongOrNull()
                        ?: (response.body?.contentLength() ?: -1L)
                            .takeIf { it > 0L } ?: 0L
                    if (contentType.contains("text/html", true)) {
                        return JSONObject()
                            .put("ok", false).put("ms", -1)
                            .put("status", status).put("ct", contentType)
                    }
                    // Latency = first byte; then read up to
                    // 256KB to measure real download speed, so
                    // ranking can pick least-buffering, not just
                    // fastest-answering (KING 2026-12-21).
                    var firstByteMs = -1L
                    var firstByteNs = 0L
                    var bytes = 0L
                    var looksHtml = false
                    response.body?.byteStream()?.use { input ->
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
                }
                val next = redirectTo ?: break
                current = next
            }
        } catch (_: Throwable) {
        }
        return JSONObject().put("ok", false).put("ms", -1).put("status", status)
    }

    private fun probeLinks(requestId: String, json: String) {
        Thread {
            val probeStartedAt = System.currentTimeMillis()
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
                    latch.await(2200, TimeUnit.MILLISECONDS)
                    pool.shutdownNow()
                    for (slot in slots) {
                        if (slot != null) results.put(slot)
                    }
                }
            } catch (t: Throwable) {
                AppLogs.log("LINKS", "probe fail " +
                    (t.message ?: t.javaClass.simpleName))
            }
            var probeOk = 0
            for (i in 0 until results.length()) {
                if (results.optJSONObject(i)?.optBoolean("ok") == true) probeOk++
            }
            AppLogs.log("LINKS", "probe done ok=" + probeOk + "/" +
                results.length() + " ms=" +
                (System.currentTimeMillis() - probeStartedAt))
            runOnUiThread {
                if (!isDestroyed && ::webView.isInitialized && !homeRendererDead) {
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

    // JS fetch through the app DNS system (KING 2026-12-23):
    // WebView fetch resolves with system/carrier DNS, so
    // Stremio addon + TMDB/Cinemeta metadata hosts the
    // carrier intercepts died even after CS3 moved to DoH.
    // dns-fetch.js routes every http(s) fetch here; OkHttp
    // resolves through the picked unfiltered DoH provider.
    // Text/JSON only (every app fetch is JSON), body capped,
    // URLs never logged (metadata URLs carry the TMDB key).
    private fun httpFetch(requestId: String, json: String) {
        fun reply(out: JSONObject) {
            httpFetchCalls.remove(requestId)
            runOnUiThread {
                if (::webView.isInitialized && !homeRendererDead) {
                    webView.evaluateJavascript(
                        "window.__httpFetchResult&&window.__httpFetchResult(" +
                            JSONObject.quote(requestId) + "," +
                            JSONObject.quote(out.toString()) + ")",
                        null,
                    )
                }
            }
        }
        val fetchStartedAt = System.currentTimeMillis()
        val req = runCatching { JSONObject(json) }.getOrNull()
        val url = req?.optString("url", "").orEmpty().trim()
        val fetchHost = runCatching { Uri.parse(url).host ?: "" }.getOrDefault("")
        if (req == null ||
            (!url.startsWith("http://", true) && !url.startsWith("https://", true))
        ) {
            reply(JSONObject().put("error", "bad url"))
            return
        }
        val method = req.optString("method", "GET").uppercase(Locale.ROOT)
            .ifBlank { "GET" }
        val timeoutMs = req.optLong("timeoutMs", 30_000L)
            .coerceIn(1_000L, 60_000L)
        val builder = okhttp3.Request.Builder().url(url)
        val headers = req.optJSONObject("headers")
        if (headers != null) {
            val keys = headers.keys()
            while (keys.hasNext()) {
                val k = keys.next().replace("\r", "").replace("\n", "").trim()
                val v = headers.optString(k, "")
                    .replace("\r", "").replace("\n", "").trim()
                if (k.isNotBlank() && v.isNotBlank() &&
                    k.lowercase(Locale.ROOT) !in
                    setOf("host", "content-length", "connection", "transfer-encoding")
                ) {
                    runCatching { builder.header(k, v) }
                }
            }
        }
        // fetch cache:'no-store' (addon JSON) must stay fresh:
        // bypass the shared OkHttp cache for those calls.
        val cacheMode = req.optString("cache", "")
        if (cacheMode in setOf("no-store", "no-cache", "reload")) {
            builder.header("Cache-Control", "no-cache")
        }
        val bodyText = req.optString("body", "")
        val requestBody = if (method in setOf("POST", "PUT", "PATCH")) {
            var contentType: String? = null
            if (headers != null) {
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.equals("Content-Type", true)) {
                        contentType = headers.optString(k, "")
                    }
                }
            }
            bodyText.toRequestBody(
                contentType?.takeIf { it.isNotBlank() }?.toMediaTypeOrNull(),
            )
        } else {
            null
        }
        builder.method(method, requestBody)
        val client = DnsSettings.client(this).newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val call = client.newCall(builder.build())
        httpFetchCalls[requestId] = call
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                logNetOnce("fail|" + fetchHost,
                    "fetch fail " + fetchHost + " ms=" +
                        (System.currentTimeMillis() - fetchStartedAt) + " " +
                        (e.message ?: "network"))
                reply(JSONObject().put("error", e.message ?: "network"))
            }

            override fun onResponse(
                call: okhttp3.Call,
                response: okhttp3.Response,
            ) {
                response.use {
                    val bytes = try {
                        val stream = it.body?.byteStream()
                        if (stream == null) {
                            ByteArray(0)
                        } else {
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(32768)
                            var total = 0
                            while (true) {
                                val n = stream.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > 8 * 1024 * 1024) {
                                    reply(JSONObject().put("error", "too large"))
                                    return
                                }
                                out.write(buf, 0, n)
                            }
                            out.toByteArray()
                        }
                    } catch (e: Throwable) {
                        reply(JSONObject().put("error", e.message ?: "read"))
                        return
                    }
                    val charset = it.body?.contentType()?.charset()
                        ?: Charsets.UTF_8
                    val outHeaders = JSONObject()
                    for (name in it.headers.names()) {
                        it.header(name)?.let { v ->
                            outHeaders.put(name.lowercase(Locale.ROOT), v)
                        }
                    }
                    if (!outHeaders.has("content-length")) {
                        outHeaders.put("content-length", bytes.size.toString())
                    }
                    if (it.code >= 400) {
                        logNetOnce("http|" + it.code + "|" + fetchHost,
                            "fetch HTTP " + it.code + " " + fetchHost +
                                " ms=" +
                                (System.currentTimeMillis() - fetchStartedAt))
                    }
                    reply(
                        JSONObject()
                            .put("status", it.code)
                            .put("headers", outHeaders)
                            .put("body", String(bytes, charset)),
                    )
                }
            }
        })
    }

    inner class Bridge {

        @JavascriptInterface
        fun finishApp() {
            AppLogs.log("APP", "finish requested")
            runOnUiThread { finish() }
        }

        @JavascriptInterface
        fun splashReady(immediate: Boolean) {
            runOnUiThread {
                pageReady = true
                splashOverlay?.markReady(immediate)
                if (notifPending && !notifPrompted && splashOverlay == null && resumed) {
                    scheduleNotificationPrompt(300L)
                }
            }
        }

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

        // Return-to-details snapshot (KING 2026-12-26):
        // the home WebView is destroyed during playback
        // and WebView localStorage commits are async, so the
        // detail key + item + last episode/season the
        // return page needs are stored natively with a
        // synchronous commit before the player launches.
        // Boot consumes it once and reopens the same
        // details page; the localStorage flag stays as
        // the fallback it already was.
        @JavascriptInterface
        fun setReturnDetail(json: String): Boolean =
            getSharedPreferences("return_state", MODE_PRIVATE).edit()
                .putString("detail_snapshot", json).commit()

        @JavascriptInterface
        fun consumeReturnDetail(): String {
            val prefs = getSharedPreferences("return_state", MODE_PRIVATE)
            val raw = prefs.getString("detail_snapshot", "") ?: ""
            if (raw.isNotEmpty()) {
                prefs.edit().remove("detail_snapshot").commit()
            }
            return raw
        }

        @JavascriptInterface
        fun clearReturnDetail() {
            getSharedPreferences("return_state", MODE_PRIVATE).edit()
                .remove("detail_snapshot").commit()
        }

        @JavascriptInterface
        fun cs3Call(requestId: String, json: String) {
            Cs3Host.attach(this@MainActivity)
            Cs3Host.call(this@MainActivity, requestId, json) { id, out ->
                runOnUiThread {
                    if (!isDestroyed && ::webView.isInitialized && !homeRendererDead) {
                        webView.evaluateJavascript(
                            "window.__cs3Result&&window.__cs3Result(" +
                                JSONObject.quote(id) + "," + JSONObject.quote(out) + ")",
                            null,
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun probeLinks(requestId: String, json: String) {
            this@MainActivity.probeLinks(requestId, json)
        }

        @JavascriptInterface
        fun httpFetch(requestId: String, json: String) {
            this@MainActivity.httpFetch(requestId, json)
        }

        @JavascriptInterface
        fun cancelHttpFetch(requestId: String) {
            httpFetchCalls.remove(requestId)?.cancel()
        }

        // DNS system (KING 2026-12-23): Settings picker reads
        // the unfiltered provider list from native (single
        // source) and a pick applies live everywhere -- CS3
        // client rebuilt here, JS fetch/probe/images read the
        // pick per call, no restart.
        @JavascriptInterface
        fun getDnsOptions(): String = DnsSettings.optionsJson(this@MainActivity)

        // Live ping in the DNS picker: JS kicks a round,
        // polls the results, re-kicks while sheet is open.
        @JavascriptInterface
        fun startDnsPing() = DnsSettings.startPing()

        @JavascriptInterface
        fun getDnsPings(): String = DnsSettings.pingsJson()

        // Adult content toggle (KING 2026-12-25): drives
        // the CS3 plugin NSFW gate, default off.
        @JavascriptInterface
        fun getAdultContent(): Boolean =
            Cs3Host.adultEnabled(this@MainActivity)

        @JavascriptInterface
        fun setAdultContent(on: Boolean): Boolean {
            Cs3Host.setAdultEnabled(this@MainActivity, on)
            return true
        }

        @JavascriptInterface
        fun setDnsProvider(id: String): Boolean {
            val ok = DnsSettings.set(this@MainActivity, id)
            AppLogs.log("DNS", "pick " + id + " ok=" + ok)
            if (ok) Cs3Host.refreshDns(this@MainActivity)
            return ok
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
            if (!isExternal && scheme !in setOf("http", "https", "rtsp", "magnet")) {
                AppLogs.log("LINKS", "launch blocked scheme=" + scheme +
                    " title=\"" + title.take(60) + "\"")
                return
            }
            AppLogs.log("LINKS", "launch " +
                (if (isExternal) "external" else "player") + " " + scheme +
                "://" + (Uri.parse(url.trim()).host ?: "") +
                " title=\"" + title.take(60) + "\"")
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
                // Loading screen into player (KING
                // 2026-12-24): fast crossfade instead of the
                // default window transition; the JS
                // play-loading poster stays up behind it.
                if (Build.VERSION.SDK_INT >= 34) {
                    overrideActivityTransition(
                        android.app.Activity.OVERRIDE_TRANSITION_OPEN,
                        R.anim.player_fade_in,
                        R.anim.player_fade_out,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    overridePendingTransition(
                        R.anim.player_fade_in,
                        R.anim.player_fade_out,
                    )
                }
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
                    AppLogs.log("UPDATE", "download queued")
                    Toast.makeText(this@MainActivity, "Downloading update…", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    AppLogs.log("UPDATE", "download fail, external fallback " +
                        (t.message ?: t.javaClass.simpleName))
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
            AppLogs.log("CW", "progress cleared")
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
            AppLogs.log("SETTINGS", "clear webview cache")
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
        fun logApp(tag: String, message: String) {
            AppLogs.log(tag.take(16), message)
        }

        @JavascriptInterface
        fun getAppLogs(): String = AppLogs.read()

        @JavascriptInterface
        fun shareAppLogs(): Boolean {
            val text = AppLogs.read()
            if (text.isBlank()) return false
            runOnUiThread {
                shareLogsFile(
                    text, "strembox-app-logs-",
                    "StremBox App Logs", "Share app logs .txt",
                )
            }
            return true
        }

        @JavascriptInterface
        fun clearAppLogs() {
            AppLogs.clear()
        }

        @JavascriptInterface
        fun getAppVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.3.9"
        } catch (_: Throwable) {
            "1.3.9"
        }

        @JavascriptInterface
        fun setHwDecodeMpv(on: Boolean) {
            AppLogs.log("SETTINGS", "decoder=" + if (on) "auto" else "sw")
            PlayerPrefs.setHwDecodeMpv(this@MainActivity, on)
        }

        @JavascriptInterface
        fun getDecoderMode(): String = PlayerPrefs.getDecoderMode(this@MainActivity)

        @JavascriptInterface
        fun getPlayerEngine(): String = PlayerPrefs.getPlayerEngine(this@MainActivity)

        @JavascriptInterface
        fun setPlayerEngine(engine: String) {
            AppLogs.log("SETTINGS", "playerEngine=" + engine)
            PlayerPrefs.setPlayerEngine(this@MainActivity, engine)
        }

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
