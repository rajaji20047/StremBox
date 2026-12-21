package com.strembox.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlayerLogs.init(this)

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

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070708"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                // content:// aur file:// fetch app use hi nahi karta.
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
            }
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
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

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.evaluateJavascript("window.onAppResume&&window.onAppResume()", null)
        }
    }

    override fun onPause() {
        if (::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun openExternalUrl(rawUrl: String) {
        try {
            val uri = Uri.parse(rawUrl.trim())
            // Sirf web/magnet bahar khule; intent:// file:// wagera nahi.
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
            if (videoIntent.resolveActivity(packageManager) != null) {
                try {
                    startActivity(Intent.createChooser(videoIntent, "Open with player"))
                    return
                } catch (_: Throwable) {
                }
            }
            // 2) Any app that can open the link (browser, downloader...).
            val anyIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                putExtra("title", title)
            }
            if (anyIntent.resolveActivity(packageManager) != null) {
                try {
                    startActivity(Intent.createChooser(anyIntent, "Open with"))
                    return
                } catch (_: Throwable) {
                }
            }
            Toast.makeText(
                this,
                "No app found to play this link",
                Toast.LENGTH_LONG,
            ).show()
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

    inner class Bridge {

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
                PlayerPrefs.recordLaunch(this@MainActivity, key, title, poster, url)
                val epToken = if (episodesJson.isNotBlank()) {
                    PlayerActivity.storeLaunchEpisodes(key, episodesJson)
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
                    putExtra(PlayerActivity.EXTRA_RESUME_MS, resumeMs)
                    if (headersJson.isNotBlank()) putExtra(PlayerActivity.EXTRA_HEADERS, headersJson)
                    if (epToken.isNotBlank()) putExtra(PlayerActivity.EXTRA_EPISODES_TOKEN, epToken)
                }
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun openExternalVideo(url: String, title: String) {
            if (url.isBlank()) return
            runOnUiThread { openExternalVideo(url, title) }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            if (url.isBlank()) return
            runOnUiThread { openExternalUrl(url) }
        }

        @JavascriptInterface
        fun getPrefs(): String = PlayerPrefs.toJson(this@MainActivity)

        @JavascriptInterface
        fun savePrefs(json: String) {
            PlayerPrefs.updateFromJson(this@MainActivity, json)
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
        fun clearCache() {
            runOnUiThread {
                // Sirf WebView HTTP cache (disk + RAM); local storage,
                // addons, settings aur Continue Watching nahi udte.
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
    }
}
