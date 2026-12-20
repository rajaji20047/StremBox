package com.strembox.app

import android.app.PictureInPictureParams
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KEY = "key"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SOURCES = "sources"
        const val EXTRA_ENGINE = "engine"
        const val EXTRA_IMDB = "imdb"
        const val EXTRA_POSTER = "poster"
        const val EXTRA_HEADERS = "headers"
        const val EXTRA_EPISODES_TOKEN = "episodes_token"

        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val launchEpisodesCache = LinkedHashMap<String, String>()

        fun storeLaunchEpisodes(key: String, json: String): String {
            synchronized(launchEpisodesCache) {
                if (launchEpisodesCache.size >= 4) {
                    val oldest = launchEpisodesCache.keys.firstOrNull()
                    if (oldest != null) launchEpisodesCache.remove(oldest)
                }
                val token = "${System.currentTimeMillis()}_${key.hashCode()}"
                launchEpisodesCache[token] = json
                return token
            }
        }

        private fun getLaunchEpisodes(token: String): String {
            if (token.isBlank()) return ""
            return synchronized(launchEpisodesCache) { launchEpisodesCache[token].orEmpty() }
        }

        private const val ENGINE_AUTO = "auto"
        private const val ENGINE_EXO = "next"
        private const val ENGINE_MPV = "mpv"
        private const val ENGINE_VLC = "vlc"
    }

    private lateinit var root: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var exoTexture: TextureView
    private lateinit var mpvSurface: SurfaceView
    private lateinit var vlcLayout: VLCVideoLayout
    private lateinit var freezeView: ImageView
    private lateinit var overlay: WebView

    // Last captured video frame, shown under the buffering ring whenever
    // loading/buffering starts so the screen never goes black mid-playback
    // (KING's order 2026-12-20). Captured periodically while playing.
    private var freezeBitmap: Bitmap? = null
    private var lastFreezeCaptureAtMs = 0L
    private var freezeCaptureInFlight = false
    private var controlsVisible = true

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null

    private var streamKey = ""
    private var streamUrl = ""
    private var streamTitle = ""
    private var sourcesJson = "[]"
    private var imdbId = ""
    private var streamPoster = ""
    private var streamHeadersJson = ""
    private var vlcTriedSwFallback = false
    private var vlcForceSwActive = false
    private var seriesId = ""
    private var seriesName = ""
    private var curSeason = 0
    private var curEpisode = 0
    private var curEpId = ""
    private var episodesArray = JSONArray()
    private var streamAddons = JSONArray()
    private var episodeFetchGen = 0

    private var activeEngine = ENGINE_EXO
    private var autoEngineMode = true
    private var engineGeneration = 0
    private val failedEngines = mutableSetOf<String>()
    private var userPaused = false
    private var wasPlayingBeforePause = false
    private var lastProgressSaveAtMs = 0L
    private var mpvRetryCount = 0
    private var mpvRetryAtPosMs = -1L
    private var overlayReady = false
    private var formatMode = 0
    private var exoVideoW = 0
    private var exoVideoH = 0
    private var exoMuted = false
    private var currentSpeed = 1.0f
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var isBuffering = true
    private var hasReportedStart = false
    private var pendingResumeMs = 0L
    private var panelOpen = false
    private lateinit var backCallback: OnBackPressedCallback
    private var destroyed = false

    private var exoPlayer: ExoPlayer? = null
    // LibMPV (mpv-android-lib, same library Nuvio Android uses). One MPV
    // instance per player screen; every call into it is serialized on this
    // single-thread executor, like Nuvio, so surface attach/detach, loadfile
    // and property writes can never race each other.
    private val mpvExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StremBoxLibmpv").apply { isDaemon = true }
    }
    @Volatile private var mpv: MPV? = null
    @Volatile private var mpvActive = false
    @Volatile private var mpvActiveGen = -1
    @Volatile private var mpvSurfaceReady = false
    @Volatile private var mpvSurfaceAttached = false
    @Volatile private var mpvPaused = false
    @Volatile private var mpvFileLoaded = false
    @Volatile private var mpvPendingSeekMs = 0L
    @Volatile private var mpvStartTimeApplied = false
    private var vlcPendingSeekMs = 0L
    private var vlcLastSeenPosMs = -1L
    private var engineStartedAtMs = 0L
    @Volatile private var mpvHwdecCurrent: String? = null
    private var vlcPosStuckSinceMs = 0L
    @Volatile private var mpvPendingUrl = ""
    // Nuvio renders libmpv into a SurfaceControl child layer of the
    // SurfaceView (API 29+), not the holder surface directly.
    private var mpvLayer: SurfaceControl? = null
    private var mpvLayerSurface: Surface? = null
    // Last useful libmpv log lines, for the failure toast (Nuvio MpvErrorLog).
    @Volatile private var mpvLastErrorLog: String? = null

    private fun mpvExec(block: (MPV) -> Unit) {
        try {
            mpvExecutor.execute {
                val m = mpv ?: return@execute
                try {
                    block(m)
                } catch (t: Throwable) {
                    android.util.Log.w("StremBoxMPV", "libmpv operation failed", t)
                }
            }
        } catch (_: Throwable) {
        }
    }
    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null

    private var exoAudioChoices: List<ExoTrackChoice> = emptyList()
    private var exoSubChoices: List<ExoTrackChoice> = emptyList()
    private var mpvAudioTracks: List<MpvTrackChoice> = emptyList()
    private var mpvSubTracks: List<MpvTrackChoice> = emptyList()
    private var vlcAudioIds: List<Int> = emptyList()
    private var vlcSubIds: List<Int> = emptyList()

    private data class ExoTrackChoice(
        val label: String,
        val group: Tracks.Group,
        val trackIndex: Int,
        val selected: Boolean,
    )

    private data class MpvTrackChoice(
        val id: Int,
        val label: String,
        val selected: Boolean,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must run BEFORE super.onCreate()/setContentView() so Android 11-15 & ColorOS/RealmeUI
        // render video edge-to-edge behind the camera cutout / notification side (no black bar!).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                @Suppress("DEPRECATION")
                window.isStatusBarContrastEnforced = false
            }
            window.isNavigationBarContrastEnforced = false
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )

        super.onCreate(savedInstanceState)

        streamKey = intent.getStringExtra(EXTRA_KEY).orEmpty()
        streamUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        streamTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        sourcesJson = intent.getStringExtra(EXTRA_SOURCES).orEmpty().ifBlank { "[]" }
        imdbId = intent.getStringExtra(EXTRA_IMDB).orEmpty()
        streamPoster = intent.getStringExtra(EXTRA_POSTER).orEmpty()
        streamHeadersJson = intent.getStringExtra(EXTRA_HEADERS).orEmpty()
        parseEpisodesData(getLaunchEpisodes(intent.getStringExtra(EXTRA_EPISODES_TOKEN).orEmpty()))

        if (streamUrl.isBlank()) {
            finish()
            return
        }

        val reqEngine = intent.getStringExtra(EXTRA_ENGINE).orEmpty().trim().lowercase()
        val savedEngine = PlayerPrefs.getEngine(this)
        val reqClean = if (reqEngine == "exo") ENGINE_EXO else reqEngine
        val wanted = if (reqClean in listOf(ENGINE_AUTO, ENGINE_EXO, ENGINE_MPV, ENGINE_VLC)) reqClean else savedEngine
        autoEngineMode = wanted == ENGINE_AUTO
        activeEngine = when (wanted) {
            ENGINE_MPV -> ENGINE_MPV
            ENGINE_VLC -> ENGINE_VLC
            ENGINE_EXO -> ENGINE_EXO
            else -> resolveAutoEngine(streamUrl, streamTitle)
        }
        pendingResumeMs = PlayerPrefs.getPositionMs(this, streamKey)

        buildViews()
        applyImmersive()
        startEngine(activeEngine, pendingResumeMs)
        startTicker()

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (overlayReady && panelOpen) {
                    evalJs("UI.back&&UI.back()")
                } else {
                    saveProgressAndFinish()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    private fun buildViews() {
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = false
            setOnApplyWindowInsetsListener { v, insets ->
                v.setPadding(0, 0, 0, 0)
                insets
            }
        }
        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = false
        }
        exoTexture = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        mpvSurface = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        mpvSurfaceReady = true
                        val output = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val frame = holder.surfaceFrame
                            val layer = SurfaceControl.Builder()
                                .setName("MPV video")
                                .setParent(surfaceControl)
                                .setBufferSize(frame.width(), frame.height())
                                .build()
                            val surf = Surface(layer)
                            SurfaceControl.Transaction().use {
                                it.setLayer(layer, 1).setVisibility(layer, true).apply()
                            }
                            mpvLayer = layer
                            mpvLayerSurface = surf
                            surf
                        } else {
                            holder.surface
                        }
                        if (mpvActive && activeEngine == ENGINE_MPV && output?.isValid == true) {
                            attachMpvSurfaceAndLoad(output, width, height)
                        }
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            mpvLayer?.let { layer ->
                                SurfaceControl.Transaction().use { it.setBufferSize(layer, width, height).apply() }
                            }
                        }
                        if (mpvActive && activeEngine == ENGINE_MPV && mpvSurfaceAttached && width > 0 && height > 0) {
                            mpvExec { it.setPropertyString("android-surface-size", "${width}x${height}") }
                            applyMpvAspect()
                        }
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        mpvSurfaceReady = false
                        val oldLayer = mpvLayer
                        val oldSurface = mpvLayerSurface
                        mpvLayer = null
                        mpvLayerSurface = null
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && oldLayer != null) {
                            SurfaceControl.Transaction().use { it.reparent(oldLayer, null).apply() }
                        }
                        // Nuvio order: vo=null + force-window=no, then detach;
                        // the layer/surface are released only after detach.
                        mpvExec { m ->
                            try {
                                if (mpvSurfaceAttached) {
                                    mpvSurfaceAttached = false
                                    try {
                                        if (mpvActive) m.setPropertyBoolean("pause", true)
                                        m.setPropertyString("vo", "null")
                                        m.setPropertyString("force-window", "no")
                                    } finally {
                                        m.detachSurface()
                                    }
                                }
                            } finally {
                                oldSurface?.release()
                                oldLayer?.release()
                            }
                        }
                    }
                },
            )
        }
        vlcLayout = VLCVideoLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        videoContainer.addView(exoTexture)
        videoContainer.addView(mpvSurface)
        videoContainer.addView(vlcLayout)
        videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (activeEngine == ENGINE_EXO) applyExoAspect()
        }

        overlay = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            }
            addJavascriptInterface(DeckBridge(), "Deck")
            webViewClient = WebViewClient()
        }

        // Freeze frame sits above the video but below the overlay WebView,
        // so the buffering ring and controls always draw over it.
        freezeView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        root.addView(
            videoContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(freezeView)
        root.addView(overlay)
        setContentView(root)
        overlay.loadUrl("file:///android_asset/player.html")
    }

    private fun applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            window.insetsController?.let { ctl ->
                ctl.hide(WindowInsets.Type.systemBars())
                ctl.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // ------------------------------------------------------------------
    // Engine Lifecycle (ExoPlayer <-> LibMPV <-> LibVLC)
    // ------------------------------------------------------------------
    private fun engineDisplayName(engine: String): String = when (engine) {
        ENGINE_MPV -> "MPV"
        ENGINE_VLC -> "VLC"
        else -> "NEXT"
    }

    private fun nextEngineName(current: String): String = when (current) {
        ENGINE_EXO -> ENGINE_MPV
        ENGINE_MPV -> ENGINE_VLC
        else -> ENGINE_EXO
    }

    private fun captureCurrentPosition(): Long {
        try {
            when (activeEngine) {
                ENGINE_EXO -> {
                    exoPlayer?.let { p ->
                        if (p.currentPosition > 0L) lastPositionMs = p.currentPosition
                        if (p.duration > 0L && p.duration != C.TIME_UNSET) lastDurationMs = p.duration
                    }
                }
                ENGINE_MPV -> {
                    // Position/duration come from the observed time-pos and
                    // duration properties; no synchronous mpv call here, so
                    // this can never block or race the mpv executor thread.
                }
                ENGINE_VLC -> {
                    vlcPlayer?.let { vp ->
                        if (vp.time > 0L) lastPositionMs = vp.time
                        if (vp.length > 0L) lastDurationMs = vp.length
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return lastPositionMs
    }

    // Auto rule: adaptive streams go to ExoPlayer; containers/codecs ExoPlayer
    // commonly chokes on (MKV/HEVC/DTS/TrueHD...) go straight to LibMPV.
    // Everything else starts on ExoPlayer, with fallback behind it.
    private fun resolveAutoEngine(url: String, label: String): String {
        val u = url.lowercase().substringBefore('?')
        val t = (url + " " + label).lowercase()
        if (u.endsWith(".m3u8") || u.endsWith(".mpd") || ".m3u8" in t || ".mpd" in t) return ENGINE_EXO
        val mpvFirst = listOf(
            ".mkv", ".avi", ".wmv", ".flv", ".ts", ".m2ts", ".vob", ".rmvb",
            "hevc", "x265", "h265", "10bit", "10-bit", "dts", "truehd", "atmos",
            "eac3", "e-ac3", "ddp", "ac3", "flac", "opus", "ass", "ssa",
        ).any { it in t }
        return if (mpvFirst) ENGINE_MPV else ENGINE_EXO
    }

    private fun tryAutoFallback(failed: String, resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != engineGeneration) return false
        if (!PlayerPrefs.isAutoFallback(this)) return false
        failedEngines.add(failed)
        // Fall forward from the failed engine, never back into one that
        // already failed on this source.
        val order = when (failed) {
            ENGINE_EXO -> listOf(ENGINE_MPV, ENGINE_VLC)
            ENGINE_MPV -> listOf(ENGINE_VLC, ENGINE_EXO)
            else -> listOf(ENGINE_MPV, ENGINE_EXO)
        }
        val candidates = order.filter { it !in failedEngines }
        val next = candidates.firstOrNull() ?: return false
        handler.post {
            if (destroyed || gen != engineGeneration) return@post
            evalJs("window._showToast&&window._showToast('Switching to ${engineDisplayName(next)}…')")
            startEngine(next, resumeMs)
        }
        return true
    }

    private fun startEngine(engine: String, seekToMs: Long) {
        val safeSeek = if (lastDurationMs > 0L && seekToMs > lastDurationMs - 2000L) 0L else max(0L, seekToMs)
        stopEngines()
        val gen = engineGeneration
        activeEngine = engine
        // Seek bar must show the resume point we are connecting at, not
        // the previous engine's stale position (full bar + 00:00 bug).
        lastPositionMs = safeSeek
        userPaused = false
        isBuffering = true
        hasReportedStart = false
        engineStartedAtMs = System.currentTimeMillis()
        evalJs("window._setEngine&&window._setEngine('$engine')")
        evalJs("UI.buffering(true)")
        showFreezeFrame()

        when (engine) {
            ENGINE_MPV -> startMpv(safeSeek, gen)
            ENGINE_VLC -> startVlc(safeSeek, gen, forceSw = vlcForceSwActive)
            else -> startExo(safeSeek, gen)
        }
        sendState()
    }

    private fun stopEngines() {
        engineGeneration++
        captureCurrentPosition()
        // Views are about to go alpha=0/GONE; keep the last frame up so
        // the switch never flashes black. No-op before the first frame
        // and in onDestroy (destroyed is already true there).
        showFreezeFrame()

        val exo = exoPlayer
        exoPlayer = null
        if (exo != null) {
            try { exo.release() } catch (_: Throwable) {}
        }

        val hadMpv = mpvActive
        mpvActive = false
        mpvActiveGen = -1
        mpvFileLoaded = false
        mpvPendingUrl = ""
        mpvPendingSeekMs = 0L
        mpvStartTimeApplied = false
        mpvHwdecCurrent = null
        mpvPaused = false
        if (hadMpv) {
            // Same order as Nuvio: stop, vo=null + force-window=no, detach
            // once. The MPV instance itself stays alive for the next engine
            // switch (idle=yes) and is only closed in onDestroy.
            mpvExec { m ->
                m.command("stop")
                if (mpvSurfaceAttached) {
                    mpvSurfaceAttached = false
                    try {
                        m.setPropertyString("vo", "null")
                        m.setPropertyString("force-window", "no")
                    } finally {
                        m.detachSurface()
                    }
                }
            }
        }

        exoTexture.alpha = 0f
        vlcLayout.animate().cancel()
        vlcLayout.alpha = 0f

        val vp = vlcPlayer
        vlcPlayer = null
        if (vp != null) {
            try { vp.setEventListener(null) } catch (_: Throwable) {}
            try { vp.stop() } catch (_: Throwable) {}
            try { vp.detachViews() } catch (_: Throwable) {}
            try { vp.release() } catch (_: Throwable) {}
        }

        val vlc = libVlc
        libVlc = null
        if (vlc != null) {
            try { vlc.release() } catch (_: Throwable) {}
        }

        exoAudioChoices = emptyList()
        exoSubChoices = emptyList()
        mpvAudioTracks = emptyList()
        mpvSubTracks = emptyList()
        vlcAudioIds = emptyList()
        vlcSubIds = emptyList()
    }

    private fun handleStreamEnd(engine: String, gen: Int, eofReached: Boolean = false) {
        if (destroyed || gen != engineGeneration) return
        // Do NOT capture position here: at END_FILE mpv reports time-pos as
        // the full duration even when the stream died mid-playback, which
        // made a mid-stream drop look like a finished title and closed the
        // player to home with no toast. Trust only the last tracked
        // position, and for mpv the eof-reached flag.
        // An end event in the first seconds after a switch/seek is a
        // stale position/duration mismatch, not a finished title --
        // VLC auto-closed to home on it. Real end needs real play time.
        val realEnd = hasReportedStart && lastDurationMs > 60_000L &&
            System.currentTimeMillis() - engineStartedAtMs > 10_000L &&
            (eofReached || lastPositionMs >= lastDurationMs - 3_000L) &&
            lastPositionMs >= lastDurationMs - 30_000L
        if (realEnd) {
            saveProgressAndFinish()
        } else if ((engine == ENGINE_MPV || engine == ENGINE_VLC) && mpvRetryCount < 5) {
            // Stream dropped mid-playback: reload the same file on LibMPV at
            // the same position instead of stopping. Only after 5 failed
            // reconnects does the engine fallback take over.
            mpvRetryCount++
            mpvRetryAtPosMs = lastPositionMs
            isBuffering = true
            evalJs("UI.buffering(true)")
            showFreezeFrame()
            evalJs("window._showToast&&window._showToast('Reconnecting…')")
            val resume = lastPositionMs
            handler.postDelayed({
                if (!destroyed && gen == engineGeneration) startEngine(engine, resume)
            }, 1500L * mpvRetryCount)
        } else if (!tryAutoFallback(engine, lastPositionMs, gen)) {
            isBuffering = false
            evalJs("UI.buffering(false)")
            hideFreezeFrame()
            val why = if (engine == ENGINE_MPV) {
                mpvLastErrorLog?.replace("'", "")?.take(90)?.let { ": $it" } ?: ""
            } else {
                ""
            }
            evalJs("window._showToast&&window._showToast('${engineDisplayName(engine)} stopped$why — try switching Engine or Source')")
        }
    }

    private fun applyLivePreferences() {
        when (activeEngine) {
            ENGINE_EXO -> exoPlayer?.let {
                it.setPlaybackSpeed(currentSpeed)
                it.volume = if (exoMuted) 0f else 1f
                applyExoAspect()
            }
            ENGINE_MPV -> if (mpvActive) {
                val speed = currentSpeed.toDouble()
                val muted = exoMuted
                mpvExec { m ->
                    m.setPropertyDouble("speed", speed)
                    m.setPropertyBoolean("mute", muted)
                }
                applyMpvAspect()
            }
            else -> vlcPlayer?.let {
                try { it.rate = currentSpeed } catch (_: Throwable) {}
                try { it.volume = if (exoMuted) 0 else 100 } catch (_: Throwable) {}
                applyVlcAspect()
            }
        }
    }

    private fun onPlaybackReadyCommon(gen: Int) {
        if (destroyed || gen != engineGeneration) return
        hasReportedStart = true
        if (!isBuffering) hideFreezeFrame()
        applyLivePreferences()
        sendState()
    }

    private fun parseStreamHeaders(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun startExo(seekToMs: Long, gen: Int) {
        exoTexture.alpha = 0f
        exoTexture.visibility = View.VISIBLE
        mpvSurface.visibility = View.GONE
        vlcLayout.visibility = View.GONE

        // Deep buffer for smooth playback: keep minutes ahead, start once a
        // solid chunk is in, and after a rebuffer wait for a bigger chunk
        // instead of stuttering. No time limit on loading/buffering.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                50_000,  // minBufferMs
                180_000, // maxBufferMs
                2_500,   // bufferForPlaybackMs
                5_000,   // bufferForPlaybackAfterRebufferMs
            )
            .setBackBuffer(30_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val hdrs = parseStreamHeaders(streamHeadersJson)
        val ua = hdrs.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: DEFAULT_UA
        val extraHdrs = hdrs.filterKeys { !it.equals("user-agent", true) }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(60_000)
            .setUserAgent(ua)
        if (extraHdrs.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(extraHdrs)
        }

        val dsFactory = DefaultDataSource.Factory(this, httpFactory)
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(dsFactory, extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(10))
        // NEXT = plain Media3 hardware decoding, decoder fallback on.
        // No FFmpeg extension renderer: nextlib's native FFmpeg libs
        // collide with LibMPV's same-named, incompatible-major libs
        // and broke MPV at dlopen. Unsupported codecs fall back to MPV.
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setAllowedVideoJoiningTimeMs(5_000)

        val player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()

        exoPlayer = player
        player.setVideoTextureView(exoTexture)
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        // WAKE_LOCK permission: CPU + Wi-Fi stay awake while playing/PiP.
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.setPlaybackSpeed(currentSpeed)
        player.volume = if (exoMuted) 0f else 1f

        player.addListener(
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (destroyed || gen != engineGeneration) return
                    isBuffering = playbackState == Player.STATE_BUFFERING
                    if (isBuffering) showFreezeFrame()
                    if (playbackState == Player.STATE_READY) {
                        exoTexture.alpha = 1f
                        hideFreezeFrame()
                        refreshExoTracks()
                        onPlaybackReadyCommon(gen)
                    }
                    if (playbackState == Player.STATE_ENDED) {
                        handleStreamEnd(ENGINE_EXO, gen)
                        return
                    }
                    evalJs("UI.buffering($isBuffering)")
                    sendState()
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (destroyed || gen != engineGeneration) return
                    exoVideoW = videoSize.width
                    exoVideoH = videoSize.height
                    applyExoAspect()
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (destroyed || gen != engineGeneration) return
                    // Video track exists but no decoder supports it: black
                    // screen with audio. Hand over to LibMPV instead.
                    val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    // Without nextlib FFmpeg, AC3/DTS-only audio is
                    // unsupported here too: hand over to MPV instead of
                    // playing silent video.
                    if ((videoGroups.isNotEmpty() && videoGroups.none { it.isSupported }) ||
                        (audioGroups.isNotEmpty() && audioGroups.none { it.isSupported })
                    ) {
                        if (tryAutoFallback(ENGINE_EXO, max(lastPositionMs, player.currentPosition), gen)) return
                    }
                    refreshExoTracks()
                    sendState()
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (destroyed || gen != engineGeneration) return
                    if (reason == Player.DISCONTINUITY_REASON_SEEK && player.playbackState == Player.STATE_READY && isBuffering) {
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                        sendState()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (destroyed || gen != engineGeneration) return
                    val resume = max(lastPositionMs, player.currentPosition)
                    if (!tryAutoFallback(ENGINE_EXO, resume, gen)) {
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                        evalJs("window._showToast&&window._showToast('Playback error — try switching Engine or Source')")
                    }
                }
            },
        )

        val item = MediaItem.Builder()
            .setUri(Uri.parse(streamUrl))
            .build()
        if (seekToMs > 1000L) {
            player.setMediaItem(item, seekToMs)
        } else {
            player.setMediaItem(item)
        }
        player.prepare()
        player.playWhenReady = true
    }

    // Creates the MPV instance on the mpv executor thread on first use.
    // Runs inside mpvExecutor only.
    private fun ensureMpvLocked(): MPV {
        mpv?.let { return it }
        // Copies cacert.pem + fonts.conf into filesDir (library asset).
        Utils.copyAssets(applicationContext)
        val m = MPV(applicationContext)
        m.setConfigDir(filesDir.path)
        m.setCacheDir(cacheDir.path)
        m.setOptionString("vo", "gpu-next")
        m.setOptionString("force-window", "no")
        // Keep libmpv alive after an end-file error so reconnect/fallback
        // retries can loadfile again on the same instance.
        m.setOptionString("idle", "yes")
        m.command("apply-profile", "fast")
        // mpvEx hwdec chain: HW+ -> HW(copy) -> SW, all codecs.
        m.setOptionString(
            "hwdec",
            if (PlayerPrefs.isMpvHwDecode(this)) "mediacodec,mediacodec-copy,no" else "no",
        )
        m.setOptionString("hwdec-codecs", "all")
        // mpvEx precise seeking.
        m.setOptionString("hr-seek", "yes")
        m.setOptionString("hr-seek-framedrop", "no")
        m.setOptionString("msg-level", "all=warn")
        m.setOptionString("ytdl", "no")
        // Real CA bundle ships in the library, so TLS verify can stay on.
        m.setOptionString("tls-verify", "yes")
        m.setOptionString("tls-ca-file", "${filesDir.path}/cacert.pem")
        // Cache exactly like Nuvio: demuxer byte caps only, no cache /
        // cache-secs / readahead / cache-pause options. Those extra
        // options made MPV stall and rebuffer on device even though the
        // same stream played fine in EXO (phone-proven 2026-12-20).
        // Forward cap is Nuvio's exact 64 MiB: the bigger 256 MiB cap
        // made MPV rebuffer on device (memory/readahead pressure) even
        // though EXO played the same stream fine. 32 MiB back is about
        // 10 seconds. A 20 GB remux still streams: cache size is not a
        // file-size limit, range requests feed it continuously.
        m.setOptionString("demuxer-lavf-o", "protocol_whitelist=[file,crypto,data,http,https,tcp,tls]")
        m.setOptionString("demuxer-max-bytes", "64MiB")
        m.setOptionString("demuxer-max-back-bytes", "32MiB")
        m.setOptionString("user-agent", DEFAULT_UA)
        // Remaining Nuvio initOptions (initOptions in PlayerEngine.android.kt).
        m.setOptionString("vd-lavc-film-grain", "cpu")
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "no")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        m.setOptionString("sub-ass-override", "no")
        m.setOptionString("volume-max", "200")
        m.setPropertyBoolean("keep-open", true)
        m.setPropertyBoolean("input-default-bindings", true)
        m.setPropertyBoolean("audio-fallback-to-null", true)
        // Nuvio observeProperties, minus the subtitle-overlay ones
        // (sid/sub-text feed its Compose overlay, which StremBox lacks).
        val props = mapOf(
            "pause" to MPV.mpvFormat.MPV_FORMAT_FLAG,
            "paused-for-cache" to MPV.mpvFormat.MPV_FORMAT_FLAG,
            "core-idle" to MPV.mpvFormat.MPV_FORMAT_FLAG,
            "eof-reached" to MPV.mpvFormat.MPV_FORMAT_FLAG,
            "seeking" to MPV.mpvFormat.MPV_FORMAT_FLAG,
            "cache-buffering-state" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "duration" to MPV.mpvFormat.MPV_FORMAT_DOUBLE,
            "time-pos" to MPV.mpvFormat.MPV_FORMAT_DOUBLE,
            "demuxer-cache-time" to MPV.mpvFormat.MPV_FORMAT_DOUBLE,
            "speed" to MPV.mpvFormat.MPV_FORMAT_DOUBLE,
            "video-params/w" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "video-params/h" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "video-out-params/w" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "video-out-params/h" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "track-list" to MPV.mpvFormat.MPV_FORMAT_NODE,
            "video-codec" to MPV.mpvFormat.MPV_FORMAT_STRING,
            "audio-codec" to MPV.mpvFormat.MPV_FORMAT_STRING,
            "hwdec-current" to MPV.mpvFormat.MPV_FORMAT_STRING,
            "video-params" to MPV.mpvFormat.MPV_FORMAT_NODE,
            "audio-params" to MPV.mpvFormat.MPV_FORMAT_NODE,
        )
        props.forEach { (name, format) -> m.observeProperty(name, format) }
        m.addObserver(mpvObserver)
        m.addLogObserver(mpvLogObserver)
        mpv = m
        return m
    }

    // Nuvio MpvErrorLog, trimmed: keep the last error/warning lines that
    // name a cause, so a failed load can say why instead of just "stopped".
    private val mpvLogObserver = object : MPV.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level > MPV.mpvLogLevel.MPV_LOG_LEVEL_WARN) return
            val body = text.replace(Regex("https?://\\S+"), "").trim().take(200)
            if (body.isEmpty() || body.contains("ytdl_hook", ignoreCase = true)) return
            mpvLastErrorLog = if (prefix.isBlank()) body else "[${prefix.trim()}] $body"
            android.util.Log.w("StremBoxMPV", "mpv_log level=$level prefix=$prefix $body")
        }
    }

    private val mpvObserver = object : MPV.EventObserver {
        override fun eventProperty(property: String) {}
        override fun eventProperty(property: String, value: Long) {}
        override fun eventProperty(property: String, value: String) {
            if (property == "video-codec" || property == "audio-codec" || property == "hwdec-current") {
                android.util.Log.i("StremBoxMPV", "$property=$value")
            }
            if (property == "hwdec-current") {
                mpvHwdecCurrent = value
                handler.post { sendState() }
            }
        }
        override fun eventProperty(property: String, value: MPVNode) {
            // Track list can change after FILE_LOADED (late audio/subtitle
            // tracks); Nuvio refreshes its lists from this property.
            if (property == "track-list" && mpvActive && mpvFileLoaded) refreshMpvTracks()
        }

        override fun event(eventId: Int, data: MPVNode) {
            val gen = mpvActiveGen
            if (destroyed || !mpvActive || gen != engineGeneration) return
            when (eventId) {
                MPV.mpvEvent.MPV_EVENT_START_FILE -> {
                    mpvLastErrorLog = null
                    isBuffering = true
                    handler.post {
                        if (!destroyed && gen == engineGeneration) {
                            evalJs("UI.buffering(true)")
                            showFreezeFrame()
                        }
                    }
                }
                MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
                    mpvFileLoaded = true
                    hasReportedStart = true
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != engineGeneration) return@mpvExec
                        var didFallbackSeek = false
                        if (mpvPendingSeekMs > 1000L) {
                            val target = mpvPendingSeekMs
                            mpvPendingSeekMs = 0L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = mpvStartTimeApplied && curMs >= (target - 8000L).coerceAtLeast(1000L)
                            if (alreadyAtTarget) {
                                lastPositionMs = curMs.coerceAtLeast(target)
                            } else {
                                didFallbackSeek = true
                                m.command("seek", (target / 1000.0).toString(), "absolute")
                            }
                        }
                        if (currentSpeed != 1.0f) m.setPropertyDouble("speed", currentSpeed.toDouble())
                        m.setPropertyBoolean("mute", exoMuted)
                        val stillCaching = m.getPropertyBoolean("paused-for-cache") == true
                        val tracks = readMpvTracksLocked(m)
                        handler.post {
                            if (destroyed || !mpvActive || gen != engineGeneration) return@post
                            mpvAudioTracks = tracks.first
                            mpvSubTracks = tracks.second
                            isBuffering = didFallbackSeek || stillCaching
                            evalJs("UI.buffering($isBuffering)")
                            syncFreezeFrame()
                            onPlaybackReadyCommon(gen)
                        }
                    }
                }
                MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != engineGeneration) return@mpvExec
                        if (mpvPendingSeekMs > 1000L) {
                            val target = mpvPendingSeekMs
                            mpvPendingSeekMs = 0L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = mpvStartTimeApplied && curMs >= (target - 8000L).coerceAtLeast(1000L)
                            if (!alreadyAtTarget) {
                                m.command("seek", (target / 1000.0).toString(), "absolute")
                                handler.post {
                                    if (!destroyed && gen == engineGeneration) {
                                        isBuffering = true
                                        evalJs("UI.buffering(true)")
                                        showFreezeFrame()
                                    }
                                }
                                return@mpvExec
                            }
                        }
                        val stillCaching = m.getPropertyBoolean("paused-for-cache") == true
                        val tracks = readMpvTracksLocked(m)
                        handler.post {
                            if (destroyed || !mpvActive || gen != engineGeneration) return@post
                            mpvAudioTracks = tracks.first
                            mpvSubTracks = tracks.second
                            isBuffering = stillCaching
                            applyLivePreferences()
                            evalJs("UI.buffering($stillCaching)")
                            syncFreezeFrame()
                            sendState()
                        }
                    }
                }
                MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                    // Nuvio reads reason/file_error out of the END_FILE node.
                    val endReason = runCatching { data["reason"]?.asString() }.getOrNull()
                    val fileError = runCatching { data["file_error"]?.asString() }.getOrNull()
                    if (endReason.equals("error", ignoreCase = true) && !fileError.isNullOrBlank()) {
                        mpvLastErrorLog = fileError
                    }
                    android.util.Log.w("StremBoxMPV", "END_FILE reason=$endReason fileError=$fileError log=$mpvLastErrorLog")
                    mpvExec { m ->
                        val eof = m.getPropertyBoolean("eof-reached") == true
                        handler.post { handleStreamEnd(ENGINE_MPV, gen, eof) }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: Double) {
            if (destroyed || !mpvActive || mpvActiveGen != engineGeneration) return
            when (property) {
                "time-pos" -> if (value >= 0.0 && mpvFileLoaded) {
                    // Position moving is not buffering-complete;
                    // paused-for-cache alone decides the ring.
                    lastPositionMs = (value * 1000.0).toLong()
                    if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                        lastPositionMs > mpvRetryAtPosMs + 30_000L
                    ) {
                        mpvRetryCount = 0
                        mpvRetryAtPosMs = -1L
                    }
                }
                "duration" -> if (value > 0.0) lastDurationMs = (value * 1000.0).toLong()
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (destroyed || !mpvActive || mpvActiveGen != engineGeneration) return
            when (property) {
                "pause" -> mpvPaused = value
                "paused-for-cache" -> {
                    isBuffering = value
                    handler.post {
                        if (!destroyed && mpvActiveGen == engineGeneration) {
                            evalJs("UI.buffering(${value && !userPaused})")
                            syncFreezeFrame()
                        }
                    }
                }
            }
        }
    }

    // Runs inside mpvExecutor only.
    private fun applyMpvHeadersLocked(m: MPV) {
        // Nuvio applyRequestHeadersNow: only User-Agent is split out into
        // its dedicated property; everything else (Referer included) goes
        // sorted into http-header-fields with backslash/comma escaped.
        val hdrs = parseStreamHeaders(streamHeadersJson)
        var ua: String? = null
        val other = LinkedHashMap<String, String>()
        hdrs.forEach { (rawKey, rawValue) ->
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (key.isEmpty() || value.isEmpty()) return@forEach
            if (key.equals("User-Agent", ignoreCase = true)) ua = value else other[key] = value
        }
        m.setPropertyString("user-agent", ua ?: DEFAULT_UA)
        val fields = other.entries
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(",") { (key, value) ->
                "$key: $value".replace("\\", "\\\\").replace(",", "\\,")
            }
        m.setPropertyString("http-header-fields", fields)
    }

    // Nuvio toMpvSource: file: URIs become plain paths for libmpv.
    private fun String.toMpvSource(): String =
        if (!startsWith("file:", ignoreCase = true)) {
            this
        } else {
            runCatching { java.io.File(java.net.URI(this)).absolutePath }.getOrDefault(this)
        }

    private fun attachMpvSurfaceAndLoad(surface: android.view.Surface, w: Int, h: Int) {
        val gen = engineGeneration
        try {
            mpvExecutor.execute {
                if (destroyed || !mpvActive || gen != engineGeneration || activeEngine != ENGINE_MPV) return@execute
                try {
                    val m = ensureMpvLocked()
                    if (!mpvSurfaceAttached && surface.isValid) {
                        m.attachSurface(surface)
                        mpvSurfaceAttached = true
                        m.setPropertyString("force-window", "yes")
                        m.setPropertyString("vo", "gpu-next")
                    }
                    if (mpvSurfaceAttached) {
                        if (w > 0 && h > 0) m.setPropertyString("android-surface-size", "${w}x${h}")
                        if (mpvPendingUrl.isNotBlank()) {
                            val u = mpvPendingUrl
                            mpvPendingUrl = ""
                            applyMpvHeadersLocked(m)
                            m.setPropertyString("hwdec", if (PlayerPrefs.isMpvHwDecode(this@PlayerActivity)) "mediacodec,mediacodec-copy,no" else "no")
                            m.setPropertyBoolean("pause", false)
                            m.setPropertyBoolean("mute", exoMuted)
                            m.setPropertyString("aid", "auto")
                            // Jump straight to resume position via HTTP range
                            // request instead of downloading from 0:00.
                            val startSec = if (mpvPendingSeekMs > 2000L) mpvPendingSeekMs / 1000.0 else 0.0
                            mpvStartTimeApplied = startSec > 0.0
                            if (startSec > 0.0) {
                                val startOption = String.format(Locale.US, "start=+%.3f", startSec)
                                m.command("loadfile", u.toMpvSource(), "replace", "-1", startOption)
                            } else {
                                m.command("loadfile", u.toMpvSource(), "replace")
                            }
                            // Nuvio sets pause on both sides of loadfile:
                            // the library constructor starts paused, and a
                            // load can re-apply that state.
                            m.setPropertyBoolean("pause", false)
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("StremBoxMPV", "LibMPV init/play failed", t)
                    val reason = (t.message ?: t.javaClass.simpleName).replace("'", "").take(48)
                    handler.post {
                        if (destroyed || gen != engineGeneration) return@post
                        // Always show why LibMPV failed, even when the
                        // fallback engine takes over silently.
                        evalJs("window._showToast&&window._showToast('MPV: $reason')")
                        if (!tryAutoFallback(ENGINE_MPV, mpvPendingSeekMs, gen)) {
                            isBuffering = false
                            evalJs("UI.buffering(false)")
                            hideFreezeFrame()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startMpv(seekToMs: Long, gen: Int) {
        exoTexture.visibility = View.GONE
        mpvSurface.visibility = View.VISIBLE
        vlcLayout.visibility = View.GONE

        mpvPaused = false
        mpvFileLoaded = false
        mpvPendingSeekMs = seekToMs
        mpvStartTimeApplied = false
        mpvHwdecCurrent = null
        mpvPendingUrl = streamUrl
        mpvActive = true
        mpvActiveGen = gen

        val output = mpvLayerSurface ?: mpvSurface.holder.surface
        if (mpvSurfaceReady && output?.isValid == true) {
            attachMpvSurfaceAndLoad(output, mpvSurface.width, mpvSurface.height)
        }
        // If the surface is not ready yet, surfaceCreated attaches and loads.
    }

    // Runs inside mpvExecutor only.
    private fun readMpvTracksLocked(m: MPV): Pair<List<MpvTrackChoice>, List<MpvTrackChoice>> {
        val count = m.getPropertyInt("track-list/count") ?: 0
        val audio = mutableListOf<MpvTrackChoice>()
        val subs = mutableListOf<MpvTrackChoice>()
        for (i in 0 until count) {
            val type = m.getPropertyString("track-list/$i/type").orEmpty()
            val id = m.getPropertyInt("track-list/$i/id") ?: continue
            val selected = m.getPropertyBoolean("track-list/$i/selected") ?: false
            val title = m.getPropertyString("track-list/$i/title").orEmpty()
            val lang = m.getPropertyString("track-list/$i/lang").orEmpty().uppercase()
            val label = when {
                title.isNotBlank() && lang.isNotBlank() -> "$title ($lang)"
                title.isNotBlank() -> title
                lang.isNotBlank() -> lang
                type == "audio" -> "Track $id"
                else -> "Subtitle $id"
            }
            when (type) {
                "audio" -> audio.add(MpvTrackChoice(id, label, selected))
                "sub" -> subs.add(MpvTrackChoice(id, label, selected))
            }
        }
        return audio to subs
    }

    private fun refreshMpvTracks() {
        if (!mpvActive) return
        val gen = engineGeneration
        mpvExec { m ->
            val tracks = readMpvTracksLocked(m)
            handler.post {
                if (!destroyed && gen == engineGeneration) {
                    mpvAudioTracks = tracks.first
                    mpvSubTracks = tracks.second
                    sendState()
                }
            }
        }
    }

    private fun applyMpvAspect() {
        if (!mpvActive) return
        val mode = formatMode % 5
        mpvExec { m ->
            when (mode) {
                0 -> { // Original
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                1 -> { // Fill (crop)
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 1.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                2 -> { // Stretch
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "no")
                }
                3 -> { // 16:9
                    m.setPropertyString("video-aspect-override", "16:9")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                4 -> { // 4:3
                    m.setPropertyString("video-aspect-override", "4:3")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
            }
        }
    }

    private fun startVlc(seekToMs: Long, gen: Int, forceSw: Boolean = false) {
        exoTexture.visibility = View.GONE
        mpvSurface.visibility = View.GONE
        vlcLayout.alpha = 0f
        vlcLayout.visibility = View.VISIBLE
        vlcPendingSeekMs = seekToMs
        vlcTriedSwFallback = forceSw
        vlcForceSwActive = forceSw
        vlcLastSeenPosMs = -1L
        vlcPosStuckSinceMs = System.currentTimeMillis()
        // Defensive: never leak a previous VLC instance if startVlc is
        // reached without stopEngines first.
        vlcPlayer?.let { old ->
            try { old.setEventListener(null) } catch (_: Throwable) {}
            try { old.stop() } catch (_: Throwable) {}
            try { old.detachViews() } catch (_: Throwable) {}
            try { old.release() } catch (_: Throwable) {}
        }
        vlcPlayer = null
        libVlc?.let { old -> try { old.release() } catch (_: Throwable) {} }
        libVlc = null

        val hdrs = parseStreamHeaders(streamHeadersJson)
        val ua = hdrs.entries.firstOrNull { it.key.equals("user-agent", true) }?.value ?: DEFAULT_UA
        val ref = hdrs.entries.firstOrNull { it.key.equals("referer", true) || it.key.equals("referrer", true) }?.value.orEmpty()
        val useHw = !forceSw && PlayerPrefs.isVlcHwDecode(this@PlayerActivity)

        val opts = arrayListOf(
            "--avcodec-threads=0",
            // Deep network cache so VLC does not rebuffer on big files; late frames may drop instead of stalling playback.
            "--network-caching=30000",
            "--file-caching=10000",
            "--live-caching=10000",
            "--http-reconnect",
            "--http-forward-cookies",
            "--adaptive-logic=predictive",
            "--clock-jitter=0",
            "--no-video-title-show",
            "--http-user-agent=$ua",
        )
        val vlc = LibVLC(this, opts)
        val vp = VlcMediaPlayer(vlc)
        libVlc = vlc
        vlcPlayer = vp

        // Use TextureView (true) to avoid SurfaceView stale-buffer artifacts; keep alpha=0 until first clean frame.
        vp.attachViews(vlcLayout, null, false, true)
        applyVlcAspect()

        val media = Media(vlc, Uri.parse(streamUrl)).apply {
            setHWDecoderEnabled(useHw, false)
            addOption(":network-caching=30000")
            addOption(":file-caching=10000")
            addOption(":live-caching=10000")
            // No :start-time: it clips the timeline in libvlc (duration
            // shrinks, absolute seek lands wrong / EndReached). Resume
            // is applied as a pending seek once Playing/TimeChanged fire.
            // No avcodec-skip-*=0 either: 0 disables frame skipping and
            // makes SW decode stall instead of dropping late frames.
            addOption(":http-reconnect")
            addOption(":input-fast-seek")
            addOption(":http-user-agent=$ua")
            if (ref.isNotBlank()) addOption(":http-referrer=$ref")
        }
        vp.media = media
        media.release()

        vp.setEventListener { ev ->
            if (destroyed || gen != engineGeneration) return@setEventListener
            when (ev.type) {
                VlcMediaPlayer.Event.Opening -> {
                    isBuffering = true
                    handler.post {
                        if (!destroyed && gen == engineGeneration) {
                            evalJs("UI.buffering(true)")
                            showFreezeFrame()
                        }
                    }
                }
                VlcMediaPlayer.Event.Buffering -> {
                    val pct = ev.buffering
                    isBuffering = pct < 99.5f
                    handler.post {
                        if (!destroyed && gen == engineGeneration) {
                            evalJs("UI.buffering(${isBuffering && !userPaused})")
                            syncFreezeFrame()
                        }
                    }
                }
                VlcMediaPlayer.Event.Playing -> {
                    hasReportedStart = true
                    isBuffering = vlcPendingSeekMs > 1000L
                    handler.post {
                        if (destroyed || gen != engineGeneration) return@post
                        // If already close to target, skip re-seeking (avoids double-buffer).
                        if (vlcPendingSeekMs > 1000L) {
                            val cur = vp.time
                            val alreadyAtTarget = cur > 0L && cur >= (vlcPendingSeekMs - 8000L).coerceAtLeast(1000L)
                            if (alreadyAtTarget) {
                                lastPositionMs = cur.coerceAtLeast(vlcPendingSeekMs)
                                vlcPendingSeekMs = 0L
                            } else if (vp.isSeekable) {
                                vp.time = vlcPendingSeekMs
                                lastPositionMs = vlcPendingSeekMs
                                vlcPendingSeekMs = 0L
                            }
                        }
                        // Delay reveal slightly so initial non-keyframe (P/B) macroblocks never flash on black.
                        // Reveal even if a pending seek could not be applied,
                        // otherwise the picture stays black forever.
                        if (vlcLayout.alpha < 1f) {
                            handler.postDelayed({
                                if (!destroyed && gen == engineGeneration && activeEngine == ENGINE_VLC) {
                                    vlcLayout.animate().alpha(1f).setDuration(140).start()
                                }
                            }, 200)
                        }
                        refreshVlcTracks()
                        evalJs("UI.buffering($isBuffering)")
                        syncFreezeFrame()
                        onPlaybackReadyCommon(gen)
                    }
                }
                VlcMediaPlayer.Event.Paused -> handler.post {
                    if (!destroyed && gen == engineGeneration) sendState()
                }
                VlcMediaPlayer.Event.EndReached -> handler.post {
                    handleStreamEnd(ENGINE_VLC, gen)
                }
                VlcMediaPlayer.Event.EncounteredError -> handler.post {
                    if (destroyed || gen != engineGeneration) return@post
                    // Retry VLC once in software decoding before abandoning (fixes HEVC/10-bit/HDR MKV crashes).
                    if (!hasReportedStart && !vlcTriedSwFallback && PlayerPrefs.isVlcHwDecode(this@PlayerActivity)) {
                        evalJs("window._showToast&&window._showToast('Retrying VLC (SW decode)…')")
                        val resumeMs = lastPositionMs
                        stopEngines()
                        val swGen = engineGeneration
                        activeEngine = ENGINE_VLC
                        hasReportedStart = false
                        engineStartedAtMs = System.currentTimeMillis()
                        lastPositionMs = resumeMs
                        isBuffering = true
                        evalJs("UI.buffering(true)")
                        showFreezeFrame()
                        startVlc(resumeMs, swGen, forceSw = true)
                        return@post
                    }
                    if (hasReportedStart && mpvRetryCount < 5) {
                        mpvRetryCount++
                        mpvRetryAtPosMs = lastPositionMs
                        isBuffering = true
                        evalJs("UI.buffering(true)")
                        showFreezeFrame()
                        evalJs("window._showToast&&window._showToast('Reconnecting…')")
                        val resume = lastPositionMs
                        handler.postDelayed({
                            if (!destroyed && gen == engineGeneration) startEngine(ENGINE_VLC, resume)
                        }, 1500L * mpvRetryCount)
                        return@post
                    }
                    if (!tryAutoFallback(ENGINE_VLC, lastPositionMs, gen)) {
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                        evalJs("window._showToast&&window._showToast('VLC error — try another Source')")
                    }
                }
                VlcMediaPlayer.Event.LengthChanged,
                VlcMediaPlayer.Event.TimeChanged -> {
                    if (vlcPendingSeekMs > 1000L && vp.isSeekable && vp.length > 0L) {
                        val target = vlcPendingSeekMs
                        val cur = vp.time
                        val alreadyAtTarget = cur > 0L && cur >= (target - 8000L).coerceAtLeast(1000L)
                        vlcPendingSeekMs = 0L
                        handler.post {
                            if (!destroyed && gen == engineGeneration) {
                                if (alreadyAtTarget) {
                                    lastPositionMs = cur.coerceAtLeast(target)
                                } else {
                                    try {
                                        vp.time = target
                                        lastPositionMs = target
                                    } catch (_: Throwable) {}
                                }
                                if (vlcLayout.alpha < 1f) {
                                    handler.postDelayed({
                                        if (!destroyed && gen == engineGeneration && activeEngine == ENGINE_VLC) {
                                            vlcLayout.animate().alpha(1f).setDuration(140).start()
                                        }
                                    }, if (alreadyAtTarget) 180L else 300L)
                                }
                            }
                        }
                    } else {
                        if (vp.time > 0) {
                            // Buffering event percentage alone decides the ring.
                            lastPositionMs = vp.time
                            if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                                lastPositionMs > mpvRetryAtPosMs + 30_000L
                            ) {
                                mpvRetryCount = 0
                                mpvRetryAtPosMs = -1L
                            }
                        }
                        if (vp.length > 0) lastDurationMs = vp.length
                    }
                }
            }
        }

        try { vp.rate = currentSpeed } catch (_: Throwable) {}
        try { vp.volume = if (exoMuted) 0 else 100 } catch (_: Throwable) {}
        vp.play()
    }

    private fun refreshExoTracks() {
        val player = exoPlayer ?: return
        val audioList = mutableListOf<ExoTrackChoice>()
        val subList = mutableListOf<ExoTrackChoice>()
        var aIdx = 1
        var sIdx = 1

        for (g in player.currentTracks.groups) {
            if (g.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    val label = buildString {
                        val lang = f.language?.uppercase().orEmpty()
                        val name = f.label.orEmpty()
                        if (name.isNotBlank()) append(name)
                        else if (lang.isNotBlank()) append(lang)
                        else append("Track $aIdx")
                        if (f.channelCount > 0) append(" (${f.channelCount}ch)")
                    }
                    audioList.add(ExoTrackChoice(label, g, i, g.isTrackSelected(i)))
                    aIdx++
                }
            } else if (g.type == C.TRACK_TYPE_TEXT) {
                for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    val label = f.label?.takeIf { it.isNotBlank() }
                        ?: f.language?.uppercase()?.takeIf { it.isNotBlank() }
                        ?: "Subtitle $sIdx"
                    subList.add(ExoTrackChoice(label, g, i, g.isTrackSelected(i)))
                    sIdx++
                }
            }
        }
        exoAudioChoices = audioList
        exoSubChoices = subList
    }

    private fun refreshVlcTracks() {
        val vp = vlcPlayer ?: return
        val aTracks = vp.audioTracks?.filter { it.id != -1 } ?: emptyList()
        val sTracks = vp.spuTracks?.filter { it.id != -1 } ?: emptyList()
        vlcAudioIds = aTracks.map { it.id }
        vlcSubIds = sTracks.map { it.id }
    }

    private fun applyExoAspect() {
        val vw = videoContainer.width.toFloat()
        val vh = videoContainer.height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val matrix = Matrix()
        val cx = vw / 2f
        val cy = vh / 2f

        val videoRatio = if (exoVideoW > 0 && exoVideoH > 0) {
            exoVideoW.toFloat() / exoVideoH.toFloat()
        } else {
            16f / 9f
        }
        val viewRatio = vw / vh

        when (formatMode % 5) {
            0 -> { // Original (fit)
                val sx = if (videoRatio > viewRatio) 1f else videoRatio / viewRatio
                val sy = if (videoRatio > viewRatio) viewRatio / videoRatio else 1f
                matrix.setScale(sx, sy, cx, cy)
            }
            1 -> { // Fill (crop)
                val sx = if (videoRatio > viewRatio) videoRatio / viewRatio else 1f
                val sy = if (videoRatio > viewRatio) 1f else viewRatio / videoRatio
                matrix.setScale(sx, sy, cx, cy)
            }
            2 -> { // Stretch
                matrix.reset()
            }
            3 -> { // 16:9
                val target = 16f / 9f
                val sx = if (target > viewRatio) 1f else target / viewRatio
                val sy = if (target > viewRatio) viewRatio / target else 1f
                matrix.setScale(sx, sy, cx, cy)
            }
            4 -> { // 4:3
                val target = 4f / 3f
                val sx = if (target > viewRatio) 1f else target / viewRatio
                val sy = if (target > viewRatio) viewRatio / target else 1f
                matrix.setScale(sx, sy, cx, cy)
            }
        }
        exoTexture.setTransform(matrix)
    }

    private fun applyVlcAspect() {
        val vp = vlcPlayer ?: return
        val scale = when (formatMode % 5) {
            0 -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
            1 -> VlcMediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            2 -> VlcMediaPlayer.ScaleType.SURFACE_FILL
            3 -> VlcMediaPlayer.ScaleType.SURFACE_16_9
            4 -> VlcMediaPlayer.ScaleType.SURFACE_4_3
            else -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
        }
        vp.videoScale = scale
    }

    // ------------------------------------------------------------------
    // System Volume & Ticker
    // ------------------------------------------------------------------
    private fun getSystemVolumePct(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 100
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return 100
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur * 100f) / max).roundToInt().coerceIn(0, 100)
    }

    private fun setSystemVolumePct(pct: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val clamped = pct.coerceIn(0, 100)
        val target = ((clamped / 100f) * max).roundToInt().coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            handler.postDelayed({ evalJs("UI.update(${getSystemVolumePct()})") }, 60)
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------
    // Freeze frame: while playing, keep a recent frame; the moment
    // loading/buffering starts (rebuffer, seek, engine/source/episode
    // switch, reconnect) show it under the ring instead of black.
    // First load has no frame yet, so it stays black + ring as before.
    // ------------------------------------------------------------------
    private fun showFreezeFrame() {
        if (destroyed || !::freezeView.isInitialized) return
        if (isInPictureInPictureMode) {
            freezeView.visibility = View.GONE
            return
        }
        if (freezeBitmap != null) freezeView.visibility = View.VISIBLE
    }

    private fun hideFreezeFrame() {
        if (::freezeView.isInitialized) freezeView.visibility = View.GONE
    }

    private fun syncFreezeFrame() {
        val loading = (isBuffering || !hasReportedStart) && !userPaused
        if (loading) showFreezeFrame() else hideFreezeFrame()
    }

    // A black capture must never replace a real frame: MPV's window
    // PixelCopy can come back black (child layer not composited into
    // the copy), and that black bitmap was then shown as the "freeze
    // frame" -- the black screen on engine switch.
    private fun isMostlyBlack(bmp: Bitmap): Boolean {
        return try {
            var dark = 0
            var total = 0
            var y = bmp.height / 4
            while (y < bmp.height * 3 / 4) {
                var x = bmp.width / 4
                while (x < bmp.width * 3 / 4) {
                    val px = bmp.getPixel(x, y)
                    val lum = (android.graphics.Color.red(px) +
                        android.graphics.Color.green(px) +
                        android.graphics.Color.blue(px)) / 3
                    if (lum < 12) dark++
                    total++
                    x += max(1, bmp.width / 16)
                }
                y += max(1, bmp.height / 16)
            }
            total > 0 && dark * 100 / total >= 92
        } catch (_: Throwable) {
            false
        }
    }

    private fun setFreezeBitmap(bmp: Bitmap) {
        if (destroyed || isMostlyBlack(bmp)) {
            bmp.recycle()
            return
        }
        val old = freezeBitmap
        freezeBitmap = bmp
        if (::freezeView.isInitialized) freezeView.setImageBitmap(bmp)
        if (old != null && old !== bmp) old.recycle()
    }

    private fun findTextureView(view: View): TextureView? {
        if (view is TextureView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTextureView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // Called from the 500ms ticker; captures at most every 2s and only
    // while actually playing, scaled down so playback pays almost nothing.
    private fun maybeCaptureFreezeFrame() {
        if (destroyed || !hasReportedStart || isBuffering || userPaused) return
        if (isInPictureInPictureMode || freezeCaptureInFlight) return
        val now = System.currentTimeMillis()
        if (now - lastFreezeCaptureAtMs < 2_000L) return
        val w = videoContainer.width
        val h = videoContainer.height
        if (w <= 0 || h <= 0) return
        val targetW = min(640, w)
        val targetH = max(1, h * targetW / w)
        when (activeEngine) {
            ENGINE_EXO -> {
                if (!exoTexture.isAvailable || exoTexture.alpha < 1f) return
                lastFreezeCaptureAtMs = now
                try {
                    exoTexture.getBitmap(targetW, targetH)?.let { setFreezeBitmap(it) }
                } catch (_: Throwable) {
                }
            }
            ENGINE_VLC -> {
                if (vlcLayout.alpha < 1f) return
                val tex = findTextureView(vlcLayout) ?: return
                if (!tex.isAvailable) return
                lastFreezeCaptureAtMs = now
                try {
                    tex.getBitmap(targetW, targetH)?.let { setFreezeBitmap(it) }
                } catch (_: Throwable) {
                }
            }
            else -> {
                // MPV renders into a SurfaceControl child layer, so only a
                // window PixelCopy sees it. That also sees the overlay, so
                // capture only while controls/panels are hidden (the ring
                // is already hidden while playing); the frame may be a few
                // seconds old if controls stay up, which is fine.
                if (controlsVisible || panelOpen) return
                lastFreezeCaptureAtMs = now
                val bmp = try {
                    Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                } catch (_: Throwable) {
                    return
                }
                freezeCaptureInFlight = true
                try {
                    PixelCopy.request(window, bmp, { result ->
                        freezeCaptureInFlight = false
                        if (destroyed || result != PixelCopy.SUCCESS) {
                            bmp.recycle()
                        } else {
                            setFreezeBitmap(bmp)
                        }
                    }, handler)
                } catch (_: Throwable) {
                    freezeCaptureInFlight = false
                    bmp.recycle()
                }
            }
        }
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                if (!destroyed) {
                    maybeCaptureFreezeFrame()
                    syncFreezeFrame()
                    // VLC sometimes stalls without a Buffering event, so
                    // the ring never spun. If VLC says playing but the
                    // position has not moved for 1.5s, it is buffering.
                    if (activeEngine == ENGINE_VLC && hasReportedStart && !userPaused) {
                        val vp = vlcPlayer
                        val pos = vp?.time ?: -1L
                        val nowMs = System.currentTimeMillis()
                        if (vp != null && vp.isPlaying && pos >= 0L) {
                            if (pos != vlcLastSeenPosMs) {
                                vlcLastSeenPosMs = pos
                                vlcPosStuckSinceMs = nowMs
                                if (isBuffering && vlcPendingSeekMs <= 1000L) {
                                    isBuffering = false
                                    evalJs("UI.buffering(false)")
                                    syncFreezeFrame()
                                }
                            } else if (!isBuffering && nowMs - vlcPosStuckSinceMs >= 1_500L) {
                                isBuffering = true
                                evalJs("UI.buffering(true)")
                                showFreezeFrame()
                            }
                        }
                    }
                }
                if (!destroyed && overlayReady) {
                    sendState()
                    // Save resume point every 10s while playing, so a crash
                    // or force-stop does not lose the whole session.
                    val now = System.currentTimeMillis()
                    if (hasReportedStart && !userPaused && lastPositionMs > 3000L &&
                        now - lastProgressSaveAtMs >= 10_000L
                    ) {
                        lastProgressSaveAtMs = now
                        saveCurrentProgress()
                    }
                }
                handler.postDelayed(this, 500)
            }
        }
        tickRunnable = r
        handler.postDelayed(r, 300)
    }

    private fun buildAudioJson(): JSONArray {
        val arr = JSONArray()
        when (activeEngine) {
            ENGINE_EXO -> {
                for (c in exoAudioChoices) {
                    arr.put(JSONObject().put("name", c.label).put("on", c.selected))
                }
            }
            ENGINE_MPV -> {
                for (c in mpvAudioTracks) {
                    arr.put(JSONObject().put("name", c.label).put("on", c.selected))
                }
            }
            else -> {
                val vp = vlcPlayer
                val curId = vp?.audioTrack ?: -1
                val list = vp?.audioTracks?.filter { it.id != -1 } ?: emptyList()
                vlcAudioIds = list.map { it.id }
                for (t in list) {
                    arr.put(JSONObject().put("name", t.name ?: "Track").put("on", t.id == curId))
                }
            }
        }
        return arr
    }

    private fun buildSubJson(): JSONArray {
        val arr = JSONArray()
        when (activeEngine) {
            ENGINE_EXO -> {
                for (c in exoSubChoices) {
                    arr.put(JSONObject().put("name", c.label).put("on", c.selected))
                }
            }
            ENGINE_MPV -> {
                for (c in mpvSubTracks) {
                    arr.put(JSONObject().put("name", c.label).put("on", c.selected))
                }
            }
            else -> {
                val vp = vlcPlayer
                val curId = vp?.spuTrack ?: -1
                val list = vp?.spuTracks?.filter { it.id != -1 } ?: emptyList()
                vlcSubIds = list.map { it.id }
                for (t in list) {
                    arr.put(JSONObject().put("name", t.name ?: "Subtitle").put("on", t.id == curId))
                }
            }
        }
        return arr
    }

    private fun sendState() {
        if (!overlayReady) return
        val posMs: Long
        val durMs: Long
        val paused: Boolean
        when (activeEngine) {
            ENGINE_EXO -> {
                val p = exoPlayer
                posMs = max(0L, p?.currentPosition ?: lastPositionMs)
                durMs = max(0L, p?.duration?.takeIf { it != C.TIME_UNSET } ?: lastDurationMs)
                paused = userPaused && !(p?.isPlaying ?: false)
            }
            ENGINE_MPV -> {
                posMs = max(0L, lastPositionMs)
                durMs = max(0L, lastDurationMs)
                paused = userPaused && mpvPaused
            }
            else -> {
                val vp = vlcPlayer
                posMs = max(0L, vp?.time?.takeIf { it > 0L } ?: lastPositionMs)
                durMs = max(0L, vp?.length?.takeIf { it > 0L } ?: lastDurationMs)
                paused = userPaused && !(vp?.isPlaying ?: false)
            }
        }
        if (posMs > 0) lastPositionMs = posMs
        if (durMs > 0) lastDurationMs = durMs

        val obj = JSONObject()
            .put("t", posMs / 1000.0)
            .put("d", if (durMs > 0) durMs / 1000.0 else 0.0)
            .put("paused", paused)
            .put("wait", (isBuffering || !hasReportedStart) && !userPaused)
            .put("lost", false)
            .put("rate", currentSpeed.toDouble())
            .put("allowRate", true)
            .put("muted", exoMuted)
            .put("formatMode", formatMode)
            .put("engine", activeEngine)
            .put(
                "decoderHw",
                when (activeEngine) {
                    ENGINE_MPV -> PlayerPrefs.isMpvHwDecode(this)
                    ENGINE_VLC -> PlayerPrefs.isVlcHwDecode(this) && !vlcForceSwActive
                    else -> true
                },
            )
            .put(
                "decoderMode",
                when (activeEngine) {
                    ENGINE_MPV -> when (mpvHwdecCurrent?.lowercase()) {
                        "mediacodec" -> "HW+"
                        "mediacodec-copy" -> "HW"
                        "no" -> "SW"
                        // Not reported yet: claim only the auto chain,
                        // not a specific HW+ that may not be running.
                        "", null -> if (PlayerPrefs.isMpvHwDecode(this)) "HW" else "SW"
                        else -> "HW"
                    }
                    ENGINE_VLC -> if (vlcForceSwActive || !PlayerPrefs.isVlcHwDecode(this)) "SW" else "HW"
                    else -> "HW"
                },
            )
            .put("audio", buildAudioJson())
            .put("subs", buildSubJson())
            .put("nativeVideo", true)
        evalJs("UI.update($obj)")
    }

    private fun evalJs(js: String) {
        if (destroyed || !::overlay.isInitialized) return
        handler.post {
            if (!destroyed) overlay.evaluateJavascript(js, null)
        }
    }

    private fun activeSourceLabel(): String {
        return try {
            val arr = JSONArray(sourcesJson)
            for (i in 0 until arr.length()) {
                val r = arr.optJSONArray(i) ?: continue
                if (r.optString(2) == streamUrl) return r.optString(0)
            }
            ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun markActiveSourceInJson(activeUrl: String) {
        try {
            val arr = JSONArray(sourcesJson)
            for (i in 0 until arr.length()) {
                val r = arr.optJSONArray(i) ?: continue
                val url = r.optString(2)
                if (url == activeUrl) {
                    if (r.length() >= 4) r.put(3, 1) else r.put(1)
                } else if (r.length() >= 4) {
                    r.put(3, 0)
                }
            }
            sourcesJson = arr.toString()
        } catch (_: Throwable) {
        }
    }

    private fun saveCurrentProgress() {
        captureCurrentPosition()
        // Never overwrite a real saved resume position with 0s if user exited while still loading.
        val existingMs = PlayerPrefs.getPositionMs(this, streamKey)
        if (!hasReportedStart && lastPositionMs < 3000L && existingMs >= 3000L) {
            return
        }
        PlayerPrefs.saveProgress(
            this,
            streamKey,
            lastPositionMs,
            lastDurationMs,
            streamTitle,
            streamPoster,
            streamUrl,
            activeSourceLabel(),
        )
    }

    private fun saveProgressAndFinish() {
        saveCurrentProgress()
        finish()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isFinishing) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        overlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        // PiP window shows only the video; never the freeze frame.
        if (isInPictureInPictureMode) hideFreezeFrame() else syncFreezeFrame()
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        if (wasPlayingBeforePause && !userPaused) {
            wasPlayingBeforePause = false
            exoPlayer?.play()
            if (mpvActive) mpvExec { it.setPropertyBoolean("pause", false) }
            vlcPlayer?.play()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!isInPictureInPictureMode) {
            wasPlayingBeforePause = !userPaused &&
                (hasReportedStart || activeEngine == ENGINE_VLC || activeEngine == ENGINE_MPV)
            saveCurrentProgress()
            exoPlayer?.pause()
            if (mpvActive) mpvExec { it.setPropertyBoolean("pause", true) }
            vlcPlayer?.pause()
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (::freezeView.isInitialized) freezeView.setImageBitmap(null)
        freezeBitmap?.recycle()
        freezeBitmap = null
        episodeFetchGen++
        tickRunnable?.let { handler.removeCallbacks(it) }
        stopEngines()
        // Close libmpv on its own thread after the stop/detach queued above.
        try {
            mpvExecutor.execute {
                try {
                    mpv?.removeObserver(mpvObserver)
                    mpv?.removeLogObserver(mpvLogObserver)
                    mpv?.close()
                } catch (_: Throwable) {
                }
                mpv = null
            }
            mpvExecutor.shutdown()
        } catch (_: Throwable) {
        }
        if (::overlay.isInitialized) overlay.destroy()
        super.onDestroy()
    }

    inner class DeckBridge {

        @JavascriptInterface
        fun act(cmd: String, value: Double) {
            handler.post { handleCommand(cmd, value) }
        }
    }

    private fun buildSetupConfig(): JSONObject = JSONObject()
        .put("title", streamTitle)
        .put("android", true)
        .put("local", true)
        .put("managed", episodesArray.length() > 0)
        .put("online", false)
        .put("captionFiles", false)
        .put("rating", sourcesJson)
        .put("engine", activeEngine)
        .put("volume", getSystemVolumePct())
        .put("s", curSeason)
        .put("e", curEpisode)
        .put("episodes", episodesArray)

    private fun parseEpisodesData(raw: String) {
        if (raw.isBlank()) return
        try {
            val obj = JSONObject(raw)
            seriesId = obj.optString("seriesId", imdbId)
            seriesName = obj.optString("seriesName", streamTitle)
            curSeason = obj.optInt("s", 0)
            curEpisode = obj.optInt("e", 0)
            curEpId = obj.optString("epId", "")
            episodesArray = obj.optJSONArray("episodes") ?: JSONArray()
            streamAddons = obj.optJSONArray("streamAddons") ?: JSONArray()
        } catch (_: Throwable) {
        }
    }

    private fun handleCommand(cmd: String, value: Double) {
        when (cmd) {
            "ready" -> {
                overlayReady = true
                evalJs("UI.setup(${buildSetupConfig()})")
                evalJs("UI.update(${getSystemVolumePct()})")
                evalJs("UI.buffering($isBuffering)")
                sendState()
            }

            "back" -> saveProgressAndFinish()

            "controls" -> {
                controlsVisible = value >= 0.5
            }

            "menu" -> {
                panelOpen = value >= 0.5
                if (::backCallback.isInitialized) {
                    backCallback.isEnabled = panelOpen
                }
            }

            "play" -> {
                userPaused = false
                evalJs("UI.buffering(${isBuffering || !hasReportedStart})")
                syncFreezeFrame()
                exoPlayer?.play()
                if (mpvActive) mpvExec { it.setPropertyBoolean("pause", false) }
                vlcPlayer?.play()
                sendState()
            }

            "pause" -> {
                userPaused = true
                evalJs("UI.buffering(false)")
                hideFreezeFrame()
                exoPlayer?.pause()
                if (mpvActive) mpvExec { it.setPropertyBoolean("pause", true) }
                vlcPlayer?.pause()
                sendState()
            }

            "seek" -> {
                val targetMs = max(0L, (value * 1000.0).toLong())
                when (activeEngine) {
                    ENGINE_EXO -> {
                        val p = exoPlayer ?: return
                        if (!p.isCurrentMediaItemSeekable) {
                            isBuffering = false
                            evalJs("UI.buffering(false)")
                            hideFreezeFrame()
                            evalJs("window._showToast&&window._showToast('Not seekable in NEXT — switch to MPV / VLC', 2200)")
                            sendState()
                            return
                        }
                        if (kotlin.math.abs(p.currentPosition - targetMs) > 300L) {
                            isBuffering = true
                            evalJs("UI.buffering(true)")
                        }
                        p.seekTo(targetMs)
                    }
                    ENGINE_MPV -> {
                        isBuffering = !userPaused
                        evalJs("UI.buffering(${!userPaused})")
                        if (mpvActive && mpvFileLoaded) {
                            val seekSec = value.toString()
                            mpvExec { it.command("seek", seekSec, "absolute") }
                        } else {
                            mpvPendingSeekMs = targetMs
                        }
                    }
                    else -> {
                        isBuffering = !userPaused
                        evalJs("UI.buffering(${!userPaused})")
                        val vp = vlcPlayer
                        if (vp != null && vp.isSeekable) {
                            vp.time = targetMs
                        } else {
                            vlcPendingSeekMs = targetMs
                        }
                    }
                }
                if (!userPaused) showFreezeFrame()
                lastPositionMs = targetMs
                sendState()
            }

            "decoder" -> {
                // Top-bar HW/SW switch (MPV/VLC only): save the choice
                // and restart the same engine at the same position so
                // the new decoder actually takes over.
                val hw = value >= 0.5
                when (activeEngine) {
                    ENGINE_MPV -> PlayerPrefs.setMpvHwDecode(this, hw)
                    ENGINE_VLC -> {
                        PlayerPrefs.setVlcHwDecode(this, hw)
                        if (hw) vlcForceSwActive = false
                    }
                    else -> return
                }
                val resume = captureCurrentPosition()
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                evalJs(
                    "window._showToast&&window._showToast('Decoder: ${if (hw) "HW" else "SW"}')",
                )
                startEngine(activeEngine, resume)
            }

            "rate" -> {
                val sp = value.toFloat().coerceIn(0.25f, 3.0f)
                currentSpeed = sp
                applyLivePreferences()
                sendState()
            }

            "mute" -> {
                exoMuted = value >= 0.5
                applyLivePreferences()
                sendState()
            }

            "light" -> {
                val norm = (value.toFloat() / 100f).coerceIn(0.03f, 1.0f)
                window.attributes = window.attributes.apply {
                    screenBrightness = norm
                }
            }

            "vote" -> {
                val v = value.roundToInt()
                when {
                    v == -999 -> evalJs("UI.update(${getSystemVolumePct()})")
                    v == -998 -> { // Cycle engine live: ExoPlayer -> LibMPV -> LibVLC -> ExoPlayer
                        val next = nextEngineName(activeEngine)
                        val resume = captureCurrentPosition()
                        autoEngineMode = false
                        failedEngines.remove(next)
                        mpvRetryCount = 0
                        mpvRetryAtPosMs = -1L
                        evalJs("window._showToast&&window._showToast('Engine: ${engineDisplayName(next)}')")
                        startEngine(next, resume)
                    }
                    v == -997 || v == -996 || v == -995 -> { // Direct engine selection from in-player panel (keeps fallback rules intact)
                        val target = when (v) {
                            -997 -> ENGINE_EXO
                            -996 -> ENGINE_MPV
                            else -> ENGINE_VLC
                        }
                        if (target != activeEngine) {
                            val resume = captureCurrentPosition()
                            // Manual pick sticks: source/episode change must
                            // keep this engine, not re-resolve back to Exo.
                            autoEngineMode = false
                            failedEngines.remove(target)
                            mpvRetryCount = 0
                            mpvRetryAtPosMs = -1L
                            evalJs("window._showToast&&window._showToast('Engine: ${engineDisplayName(target)}')")
                            startEngine(target, resume)
                        }
                    }
                    v < 0 -> switchSource(-1 - v)
                    else -> setSystemVolumePct(v)
                }
            }

            "format" -> {
                formatMode = value.roundToInt().coerceIn(0, 4)
                applyLivePreferences()
                sendState()
            }

            "audio" -> {
                val idx = value.roundToInt()
                when (activeEngine) {
                    ENGINE_EXO -> {
                        val choice = exoAudioChoices.getOrNull(idx) ?: return
                        val p = exoPlayer ?: return
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setOverrideForType(
                                TrackSelectionOverride(choice.group.mediaTrackGroup, choice.trackIndex),
                            )
                            .build()
                    }
                    ENGINE_MPV -> {
                        val choice = mpvAudioTracks.getOrNull(idx) ?: return
                        if (mpvActive) mpvExec { it.setPropertyInt("aid", choice.id) }
                        refreshMpvTracks()
                    }
                    else -> {
                        val id = vlcAudioIds.getOrNull(idx) ?: return
                        vlcPlayer?.setAudioTrack(id)
                    }
                }
                sendState()
            }

            "subs" -> {
                val idx = value.roundToInt()
                when (activeEngine) {
                    ENGINE_EXO -> {
                        val p = exoPlayer ?: return
                        val b = p.trackSelectionParameters.buildUpon()
                        if (idx < 0) {
                            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        } else {
                            val choice = exoSubChoices.getOrNull(idx) ?: return
                            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(
                                    TrackSelectionOverride(choice.group.mediaTrackGroup, choice.trackIndex),
                                )
                        }
                        p.trackSelectionParameters = b.build()
                    }
                    ENGINE_MPV -> {
                        if (mpvActive) {
                            val subId = if (idx < 0) null else mpvSubTracks.getOrNull(idx)?.id
                            mpvExec { m ->
                                if (subId == null) m.setPropertyString("sid", "no")
                                else m.setPropertyInt("sid", subId)
                            }
                        }
                        refreshMpvTracks()
                    }
                    else -> {
                        val vp = vlcPlayer ?: return
                        if (idx < 0) vp.setSpuTrack(-1)
                        else vlcSubIds.getOrNull(idx)?.let { vp.setSpuTrack(it) }
                    }
                }
                sendState()
            }

            "reconnect", "refresh" -> {
                val resume = captureCurrentPosition()
                failedEngines.clear()
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                startEngine(activeEngine, resume)
            }

            "episode" -> switchEpisode(value.roundToInt())
        }
    }

    private fun switchEpisode(epIdx: Int) {
        if (epIdx < 0 || epIdx >= episodesArray.length()) return
        val row = episodesArray.optJSONArray(epIdx) ?: return
        val nextSeason = row.optInt(0, 1)
        val nextEp = row.optInt(1, 0)
        val nextEpTitle = row.optString(2, "Episode $nextEp")
        val nextEpId = row.optString(6, "")
        if (nextEpId.isBlank()) {
            evalJs("window._showToast&&window._showToast('Episode ID unavailable')")
            return
        }
        if (streamAddons.length() == 0) {
            evalJs("window._showToast&&window._showToast('No streaming addons available')")
            return
        }

        saveCurrentProgress()

        val reqGen = ++episodeFetchGen
        stopEngines()
        isBuffering = true
        evalJs("UI.buffering(true)")
        showFreezeFrame()
        evalJs("window._showToast&&window._showToast('Loading S$nextSeason E$nextEp…', 2500)")

        val addonsSnapshot = JSONArray(streamAddons.toString())
        val baseId = seriesId.ifBlank { imdbId }
        val baseTitle = seriesName.ifBlank { streamTitle }
        val nextKey = "series:$baseId|$nextEpId"
        val nextThumb = row.optString(7, "").ifBlank { streamPoster }
        val rememberedUrl = try {
            val ll = PlayerPrefs.getLastLinkJson(this, nextKey)
            if (ll.isNotBlank()) JSONObject(ll).optString("url", "") else ""
        } catch (_: Throwable) { "" }
        val encodedEp = URLEncoder.encode(nextEpId, "UTF-8")
        val fallbackEp = if (baseId.isNotBlank()) "$baseId:$nextSeason:$nextEp" else ""

        Thread {
            val foundSources = JSONArray()
            val seenUrls = HashSet<String>()
            var firstUrl = ""

            for (i in 0 until addonsSnapshot.length()) {
                if (destroyed || reqGen != episodeFetchGen) return@Thread
                val ad = addonsSnapshot.optJSONObject(i) ?: continue
                val adName = ad.optString("name", "Addon")
                val baseUrl = ad.optString("baseUrl", "").trimEnd('/')
                if (baseUrl.isBlank()) continue

                val candidates = linkedSetOf(
                    "$baseUrl/stream/series/$nextEpId.json",
                    "$baseUrl/stream/series/$encodedEp.json",
                )
                if (fallbackEp.isNotBlank()) {
                    candidates.add("$baseUrl/stream/series/$fallbackEp.json")
                }

                for (urlStr in candidates) {
                    if (destroyed || reqGen != episodeFetchGen) return@Thread
                    val jsonStr = httpGetString(urlStr) ?: continue
                    try {
                        val streams = JSONObject(jsonStr).optJSONArray("streams") ?: continue
                        if (streams.length() == 0) continue
                        for (j in 0 until streams.length()) {
                            val s = streams.optJSONObject(j) ?: continue
                            val directUrl = s.optString("url", "").trim()
                            if (!directUrl.startsWith("http://") && !directUrl.startsWith("https://") && !directUrl.startsWith("rtsp://")) {
                                continue
                            }
                            if (!seenUrls.add(directUrl)) continue
                            val lbl = s.optString("name", adName).replace(Regex("\\s+"), " ").trim().take(80)
                            val sub = s.optString("title", s.optString("description", adName)).replace(Regex("\\s+"), " ").trim().take(120)
                            val srcRow = JSONArray().put(lbl).put(sub).put(directUrl).put(0)
                            s.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")?.let {
                                if (it.length() > 0) srcRow.put(it)
                            }
                            if (firstUrl.isBlank()) firstUrl = directUrl
                            foundSources.put(srcRow)
                            if (foundSources.length() >= 60) break
                        }
                        if (foundSources.length() > 0) break
                    } catch (_: Throwable) {
                    }
                }
            }

            // Prefer remembered last-used link if present for this episode!
            val chosenUrl = if (rememberedUrl.isNotBlank() && seenUrls.contains(rememberedUrl)) rememberedUrl else firstUrl

            handler.post {
                if (destroyed || reqGen != episodeFetchGen) return@post
                if (chosenUrl.isBlank()) {
                    isBuffering = false
                    evalJs("UI.buffering(false)")
                    hideFreezeFrame()
                    evalJs("window._showToast&&window._showToast('No direct streams found for S$nextSeason E$nextEp', 2600)")
                    return@post
                }
                curSeason = nextSeason
                curEpisode = nextEp
                curEpId = nextEpId
                streamKey = nextKey
                streamTitle = "$baseTitle · S$nextSeason E$nextEp"
                streamPoster = nextThumb
                streamUrl = chosenUrl
                sourcesJson = foundSources.toString()
                markActiveSourceInJson(chosenUrl)
                streamHeadersJson = try {
                    val arr = JSONArray(sourcesJson)
                    (0 until arr.length()).mapNotNull { arr.optJSONArray(it) }
                        .firstOrNull { it.optString(2) == chosenUrl }
                        ?.optJSONObject(4)?.toString().orEmpty()
                } catch (_: Throwable) { "" }
                PlayerPrefs.recordLaunch(this, streamKey, streamTitle, streamPoster, streamUrl, activeSourceLabel())
                lastPositionMs = 0L
                lastDurationMs = 0L
                failedEngines.clear()
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                pendingResumeMs = PlayerPrefs.getPositionMs(this, streamKey)
                val safeEpTitle = nextEpTitle.replace("\\", "").replace("'", "").replace("\n", " ").take(42)
                evalJs("UI.setup(${buildSetupConfig()})")
                evalJs("window._showToast&&window._showToast('S$nextSeason E$nextEp · $safeEpTitle', 1800)")
                val epLabel = streamTitle
                val engine = if (autoEngineMode) resolveAutoEngine(streamUrl, epLabel) else activeEngine
                startEngine(engine, pendingResumeMs)
            }
        }.start()
    }

    private fun httpGetString(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "StremBox/1.0")
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun switchSource(idx: Int) {
        try {
            val arr = JSONArray(sourcesJson)
            val row = arr.optJSONArray(idx) ?: return
            val nextUrl = row.optString(2).orEmpty()
            if (nextUrl.isBlank()) return
            val resume = captureCurrentPosition()
            streamUrl = nextUrl
            streamHeadersJson = row.optJSONObject(4)?.toString().orEmpty()
            markActiveSourceInJson(nextUrl)
            PlayerPrefs.saveLastLink(this, streamKey, streamUrl, row.optString(0))
            saveCurrentProgress()
            failedEngines.clear()
            mpvRetryCount = 0
            mpvRetryAtPosMs = -1L
            vlcForceSwActive = false
            val label = row.optString(0) + " " + row.optString(1)
            val engine = if (autoEngineMode) resolveAutoEngine(nextUrl, label) else activeEngine
            startEngine(engine, if (lastDurationMs > 0L) min(resume, lastDurationMs) else resume)
        } catch (_: Throwable) {
        }
    }
}
