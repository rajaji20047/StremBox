package com.strembox.app

import android.app.PictureInPictureParams
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.SubtitleView
import com.debugly.fsplayer.player.FSPlayer
import com.debugly.fsplayer.player.IMediaPlayer
import com.debugly.fsplayer.player.misc.ITrackInfo
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import org.json.JSONArray
import org.json.JSONObject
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

class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KEY = "key"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SOURCES = "sources"
        const val EXTRA_IMDB = "imdb"
        const val EXTRA_POSTER = "poster"
        const val EXTRA_HEADERS = "headers"
        const val EXTRA_EPISODES_TOKEN = "episodes_token"
        const val EXTRA_RESUME_MS = "resume_ms"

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

    }

    private lateinit var root: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var mpvSurface: SurfaceView
    private lateinit var fsSurface: SurfaceView
    private lateinit var exoSurface: SurfaceView
    private lateinit var exoSubtitleView: SubtitleView
    private lateinit var freezeView: ImageView
    private lateinit var overlay: WebView

    // Last captured video frame, shown under the buffering ring whenever
    // loading/buffering starts so the screen never goes black mid-playback
    // (KING's order 2026-12-20). Captured periodically while playing.
    private var freezeBitmap: Bitmap? = null
    // KING's rule (2026-12-21): poster only on the very first load.
    // Once a real frame has been on screen, every later loading
    // (buffering/seek/reconnect/switch) shows that stuck frame under
    // the ring -- the poster must never come back, and never black.
    private var freezeIsPoster = false
    private var realFrameShown = false
    private var posterLoadGen = 0
    private var lastFreezeCaptureAtMs = 0L
    private var freezeCaptureInFlight = false
    private var mpvScreenshotInFlight = false
    private var pixelCopyFallbackPending = false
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
    private var seriesId = ""
    private var seriesName = ""
    private var curSeason = 0
    private var curEpisode = 0
    private var curEpId = ""
    private var episodesArray = JSONArray()
    private var streamAddons = JSONArray()
    private var episodeFetchGen = 0

    private var playbackGeneration = 0
    private var activeEngine = PlayerPrefs.ENGINE_MPV
    private var preferredEngine = PlayerPrefs.ENGINE_MPV
    private var autoEngineMode = true
    private var playbackStopped = false
    private val failedEngines = mutableSetOf<String>()
    private var triedZeroRestart = false
    private var userPaused = false
    private var wasPlayingBeforePause = false
    private var lastProgressSaveAtMs = 0L
    private var mpvRetryCount = 0
    private var mpvRetryAtPosMs = -1L
    private var overlayReady = false
    private var formatMode = 0
    private var muted = false
    private var currentSpeed = 1.0f
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var isBuffering = true
    private var hasReportedStart = false
    private var pendingResumeMs = 0L
    private var panelOpen = false
    private lateinit var backCallback: OnBackPressedCallback
    private var destroyed = false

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
    private var playbackStartedAtMs = 0L
    @Volatile private var mpvHwdecCurrent: String? = null
    @Volatile private var mpvCacheTimeMs = 0L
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

    private var mpvAudioTracks: List<MpvTrackChoice> = emptyList()
    private var mpvSubTracks: List<MpvTrackChoice> = emptyList()

    // Subtitle choice for this player session: null = OFF (the
    // default, KING 2026-12-21). No engine may auto-show a
    // subtitle; only a panel pick sets a label, and that label
    // then sticks across source/episode/engine switches.
    @Volatile private var subChoiceLabel: String? = null

    // Second engine: Media3 ExoPlayer + Jellyfin FFmpeg audio decoder.
    private var exoPlayer: ExoPlayer? = null
    private var exoVideoW = 0
    private var exoVideoH = 0
    private var exoVideoRotation = 0
    private var exoFirstFrameRendered = false
    private var exoDecoderMode = "HW"
    private var exoAudioTracks: List<ExoTrackChoice> = emptyList()
    private var exoSubTracks: List<ExoTrackChoice> = emptyList()

    // Fourth engine: FSPlayer (ijkplayer successor, FFmpeg 8.1.2).
    private var fsPlayer: FSPlayer? = null
    private var fsVideoW = 0
    private var fsVideoH = 0
    private var fsSarRatio = 1f
    private var fsVideoRotation = 0
    private var fsFirstFrameRendered = false
    private var fsDecoderMode = "SW"
    private var fsBufferedMs = 0L
    private var fsPendingSeekMs = 0L
    private var fsPrepared = false
    private var fsAudioTracks: List<MpvTrackChoice> = emptyList()
    private var fsSubTracks: List<MpvTrackChoice> = emptyList()
    private var fsLastPosMs = -1L
    private var fsLastMoveAtMs = 0L
    private var fsSeekTargetMs = -1L
    private var fsSeekStartedAtMs = 0L
    private var fsSeekFromMs = -1L
    private var fsSeekable = true
    private var fsAudioOnly = false
    private var fsScalingMode = -1
    private var fsAppliedRotation = -1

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
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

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

        // Resume point travels with the launch intent as well as
        // prefs, so a prefs read race can never start from 0.
        pendingResumeMs = max(
            intent.getLongExtra(EXTRA_RESUME_MS, 0L),
            PlayerPrefs.getPositionMs(this, streamKey),
        )
        val savedEngine = PlayerPrefs.getEngine(this)
        autoEngineMode = savedEngine == PlayerPrefs.ENGINE_AUTO
        activeEngine = if (savedEngine == PlayerPrefs.ENGINE_AUTO) {
            PlayerPrefs.ENGINE_MPV
        } else {
            savedEngine
        }
        preferredEngine = activeEngine

        buildViews()
        loadPosterFreeze()
        applyImmersive()
        startPlayback(pendingResumeMs)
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
                        if (mpvActive && output?.isValid == true) {
                            attachMpvSurfaceAndLoad(output, width, height)
                        }
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            mpvLayer?.let { layer ->
                                SurfaceControl.Transaction().use { it.setBufferSize(layer, width, height).apply() }
                            }
                        }
                        if (mpvActive && mpvSurfaceAttached && width > 0 && height > 0) {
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
        fsSurface = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            visibility = View.GONE
            holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        if (activeEngine == PlayerPrefs.ENGINE_FS) {
                            try { fsPlayer?.setDisplay(holder) } catch (_: Throwable) {}
                            // New surface = new native renderer:
                            // scaling/rotation applied to the old
                            // one are gone, so forget the caches
                            // and push them again (official example
                            // binds display before picture controls).
                            fsScalingMode = -1
                            fsAppliedRotation = -1
                            applyFsAspect()
                            // Surface recreated (PiP/app switch): a
                            // paused FS frame does not repaint itself.
                            if (fsPrepared && fsFirstFrameRendered) {
                                try { fsPlayer?.refreshPicture() } catch (_: Throwable) {}
                            }
                        }
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        applyFsAspect()
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        try { fsPlayer?.setDisplay(null) } catch (_: Throwable) {}
                        fsScalingMode = -1
                        fsAppliedRotation = -1
                    }
                },
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFsAspect() }
        }
        // SurfaceView, not TextureView: TextureView composites video
        // through the UI layer and HDR colour is washed out / tone
        // mapping is lost there (KING: EXO/N-EXO colours feeke, MPV
        // sahi). SurfaceView is the HDR-capable path Media3
        // recommends; freeze frame comes from PixelCopy instead.
        exoSurface = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            visibility = View.GONE
            holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        // Rotation recreates the surface; without
                        // rebinding, EXO keeps rendering into the
                        // dead surface and landscape stays black.
                        if (isExoFamily(activeEngine)) {
                            try { exoPlayer?.setVideoSurface(holder.surface) } catch (_: Throwable) {}
                        }
                        applyExoAspect()
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        applyExoAspect()
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) {}
                },
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyExoAspect() }
        }
        videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // Container resize on rotation: EXO/FS surfaces have a
            // fixed layout box from the old orientation and would
            // stay portrait-sized in landscape without this.
            applyExoAspect()
            applyFsAspect()
        }
        videoContainer.addView(exoSurface)
        videoContainer.addView(fsSurface)
        videoContainer.addView(mpvSurface)

        overlay = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                // Overlay sirf apna page + poster img hai; storage,
                // file/content/universal access ki koi zarurat nahi.
                domStorageEnabled = false
                allowFileAccess = true
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            }
            addJavascriptInterface(DeckBridge(), "Deck")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    // Player overlay kabhi bahar navigate nahi hoga.
                    return !(url?.startsWith("file:///android_asset/") ?: false)
                }
            }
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
        exoSubtitleView = SubtitleView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        root.addView(exoSubtitleView)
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // configChanges keeps the activity alive across rotation;
        // surfaces must be resized/rebound for the new bounds.
        applyImmersive()
        if (!::root.isInitialized) return
        // Fixed px boxes sized in portrait must not stick in
        // landscape: reset to full container, then recompute
        // aspect once the new bounds are laid out.
        if (::exoSurface.isInitialized) {
            exoSurface.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        if (::fsSurface.isInitialized) {
            fsSurface.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        root.post {
            applyExoAspect()
            applyFsAspect()
            if (mpvActive && mpvSurface.width > 0 && mpvSurface.height > 0) {
                val w = mpvSurface.width
                val h = mpvSurface.height
                mpvExec { it.setPropertyString("android-surface-size", "${w}x${h}") }
                applyMpvAspect()
            }
            syncFreezeFrame()
            sendState()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    // ------------------------------------------------------------------
    // MPV lifecycle
    // ------------------------------------------------------------------


    private fun captureCurrentPosition(): Long {
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            fsPlayer?.let { player ->
                try {
                    val pos = player.currentPosition
                    if (fsSeekTargetMs >= 0L) {
                        lastPositionMs = fsSeekTargetMs
                    } else if (pos > 0L) {
                        lastPositionMs = pos
                    }
                    val dur = player.duration
                    if (dur > 0L) lastDurationMs = dur
                } catch (_: Throwable) {}
            }
        } else if (isExoFamily(activeEngine)) {
            exoPlayer?.let { player ->
                if (player.currentPosition > 0L) lastPositionMs = player.currentPosition
                if (player.duration > 0L) lastDurationMs = player.duration
            }
        }
        // MPV position/duration come from observed properties; no
        // synchronous mpv call here, so this cannot race its executor.
        return lastPositionMs
    }

    // EXO and EXN are both Media3 ExoPlayer; EXO uses Jellyfin's
    // FFmpeg audio decoder, EXN uses NextLib's FFmpeg renderers.
    private fun isExoFamily(engine: String): Boolean =
        engine == PlayerPrefs.ENGINE_EXO || engine == PlayerPrefs.ENGINE_EXN

    private fun engineDisplayName(engine: String): String = when (engine) {
        PlayerPrefs.ENGINE_EXO -> "EXO"
        PlayerPrefs.ENGINE_EXN -> "N-EXO"
        PlayerPrefs.ENGINE_FS -> "FS"
        else -> "MPV"
    }

    private fun firstFrameRendered(): Boolean = when {
        isExoFamily(activeEngine) -> exoFirstFrameRendered
        activeEngine == PlayerPrefs.ENGINE_FS -> fsFirstFrameRendered
        else -> true
    }

    private fun resolveStartEngine(): String =
        if (autoEngineMode) PlayerPrefs.ENGINE_MPV else preferredEngine


    private fun startPlayback(
        seekToMs: Long,
        engine: String = resolveStartEngine(),
    ) {
        val safeSeek = if (lastDurationMs > 0L && seekToMs > lastDurationMs - 2000L) 0L else max(0L, seekToMs)
        stopPlayback()
        val gen = playbackGeneration
        // Seek bar must show the resume point we are connecting at, not
        // a stale position from the previous source (full bar + 00:00 bug).
        lastPositionMs = safeSeek
        // Preserve pause across engine/decoder/source switches and
        // reconnects, like normal players. A fresh title/episode sets
        // userPaused=false before calling this.
        isBuffering = true
        hasReportedStart = false
        playbackStopped = false
        playbackStartedAtMs = System.currentTimeMillis()
        evalJs("UI.buffering(${!userPaused})")
        showFreezeFrame()
        activeEngine = engine
        when {
            isExoFamily(engine) -> startExo(safeSeek, gen, engine)
            engine == PlayerPrefs.ENGINE_FS -> startFs(safeSeek, gen)
            else -> startMpv(safeSeek, gen)
        }
        sendState()
    }


    private fun stopPlayback() {
        playbackGeneration++
        captureCurrentPosition()
        // Exact stuck frame before the surface is torn down, so the
        // switch/reconnect loading sits on it, not poster/black.
        captureFreezeNow()
        // Keep the last frame up so a source/episode switch or reconnect
        // never flashes black. No-op before the first frame and in
        // onDestroy (destroyed is already true there).
        showFreezeFrame()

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
            // once. The MPV instance itself stays alive for the next load
            // (idle=yes) and is only closed in onDestroy.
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

        val fs = fsPlayer
        fsPlayer = null
        fsPrepared = false
        fsSeekTargetMs = -1L
        if (fs != null) {
            try { fs.setDisplay(null) } catch (_: Throwable) {}
            // FSPlayer destroy is async by default (AAR README);
            // stop() first would block the main thread waiting on
            // the network read thread during every switch/exit.
            try { fs.release() } catch (_: Throwable) {}
        }
        if (::fsSurface.isInitialized) fsSurface.visibility = View.GONE
        fsAudioTracks = emptyList()
        fsSubTracks = emptyList()

        val exo = exoPlayer
        exoPlayer = null
        if (exo != null) {
            try { exo.clearVideoSurfaceView(exoSurface) } catch (_: Throwable) {}
            try { exo.release() } catch (_: Throwable) {}
        }
        if (::exoSurface.isInitialized) exoSurface.visibility = View.GONE
        if (::exoSubtitleView.isInitialized) {
            exoSubtitleView.setCues(emptyList())
            exoSubtitleView.visibility = View.GONE
        }
        exoAudioTracks = emptyList()
        exoSubTracks = emptyList()
        mpvAudioTracks = emptyList()
        mpvSubTracks = emptyList()
    }


    private fun handleStreamEnd(
        engine: String,
        gen: Int,
        eofReached: Boolean = false,
        failed: Boolean = false,
    ) {
        if (destroyed || gen != playbackGeneration) return
        // Do NOT capture position here: at END_FILE mpv reports time-pos as
        // the full duration even when the stream died mid-playback, which
        // made a mid-stream drop look like a finished title and closed the
        // player to home with no toast. Trust only the last tracked
        // position and the eof-reached flag. An end event in the first
        // seconds after a switch/seek is a stale position/duration
        // mismatch, not a finished title; a real end needs real play time.
        val realEnd = hasReportedStart && lastDurationMs > 60_000L &&
            System.currentTimeMillis() - playbackStartedAtMs > 10_000L &&
            (eofReached || lastPositionMs >= lastDurationMs - 3_000L) &&
            lastPositionMs >= lastDurationMs - 30_000L
        if (realEnd) {
            saveProgressAndFinish()
        } else if (!hasReportedStart && lastDurationMs > 60_000L &&
            lastPositionMs >= lastDurationMs - 30_000L && lastPositionMs > 60_000L
        ) {
            // Saved resume is past this cut's end: start from 0 instead
            // of reconnect-looping at a position that cannot play.
            evalJs("window._showToast&&window._showToast('Starting from beginning')")
            startPlayback(0L, engine)
        } else if (failed && !hasReportedStart && tryAutoFallback(engine, lastPositionMs, gen)) {
            // Never got a frame: hand over to the other engine at once
            // instead of five same-engine reconnects first.
        } else if (mpvRetryCount < 5) {
            // Stream dropped mid-playback: reload the same engine/file at
            // the same position instead of stopping.
            mpvRetryCount++
            mpvRetryAtPosMs = lastPositionMs
            isBuffering = true
            evalJs("UI.buffering(${!userPaused})")
            showFreezeFrame()
            evalJs("window._showToast&&window._showToast('Reconnecting…')")
            val resume = lastPositionMs
            handler.postDelayed({
                if (!destroyed && gen == playbackGeneration) startPlayback(resume, engine)
            }, 700L * mpvRetryCount)
        } else if (!tryAutoFallback(engine, lastPositionMs, gen)) {
            playbackStopped = true
            isBuffering = false
            evalJs("UI.buffering(false)")
            hideFreezeFrame()
            val why = if (engine == PlayerPrefs.ENGINE_MPV) {
                mpvLastErrorLog?.replace("'", "")?.take(90)?.let { ": $it" } ?: ""
            } else {
                ""
            }
            evalJs(
                "window._showToast&&window._showToast('${engineDisplayName(engine)} stopped$why — try another Source')",
            )
        }
    }


    private fun tryAutoFallback(engine: String, resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != playbackGeneration) return false
        // Auto is MPV first. A manual pick sticks across source/episode
        // changes, but a failed engine still hands over at the same
        // position instead of leaving a dead player.
        val candidates = when (engine) {
            PlayerPrefs.ENGINE_MPV -> listOf(
                PlayerPrefs.ENGINE_EXO, PlayerPrefs.ENGINE_EXN, PlayerPrefs.ENGINE_FS,
            )
            PlayerPrefs.ENGINE_EXO -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_EXN, PlayerPrefs.ENGINE_FS,
            )
            PlayerPrefs.ENGINE_EXN -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_EXO, PlayerPrefs.ENGINE_FS,
            )
            else -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_EXO, PlayerPrefs.ENGINE_EXN,
            )
        }
        val next = candidates.firstOrNull { it !in failedEngines }
        if (next == null) {
            // Every engine failed at the same resume point: the
            // position itself is the problem, not the engines.
            // Restart once from the beginning instead of leaving
            // a dead player.
            if (resumeMs > 3_000L && !triedZeroRestart) {
                triedZeroRestart = true
                failedEngines.clear()
                mpvRetryCount = 0
                evalJs("window._showToast&&window._showToast('Starting from beginning')")
                startPlayback(0L, PlayerPrefs.ENGINE_MPV)
                return true
            }
            return false
        }
        failedEngines.add(engine)
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        evalJs(
            "window._showToast&&window._showToast('${engineDisplayName(engine)} failed — switching to ${engineDisplayName(next)}')",
        )
        startPlayback(resumeMs, next)
        return true
    }

    private fun tryCodecFallback(resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != playbackGeneration) return false
        val from = activeEngine
        val candidates = listOf(
            PlayerPrefs.ENGINE_MPV,
            PlayerPrefs.ENGINE_EXO,
            PlayerPrefs.ENGINE_EXN,
            PlayerPrefs.ENGINE_FS,
        ).filter { it != from && it !in failedEngines }
        val next = candidates.firstOrNull() ?: return false
        failedEngines.add(from)
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        evalJs(
            "window._showToast&&window._showToast('${engineDisplayName(from)} cannot decode this — switching to ${engineDisplayName(next)}')",
        )
        startPlayback(resumeMs, next)
        return true
    }

    private fun applyLivePreferences() {
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            fsPlayer?.let { player ->
                try {
                    player.setSpeed(currentSpeed)
                    val v = if (muted || userPaused) 0f else 1f
                    player.setVolume(v, v)
                } catch (_: Throwable) {}
            }
            applyFsAspect()
            return
        }
        if (isExoFamily(activeEngine)) {
            exoPlayer?.let { player ->
                player.setPlaybackSpeed(currentSpeed)
                player.volume = if (muted) 0f else 1f
            }
            applyExoAspect()
            return
        }
        if (!mpvActive) return
        val speed = currentSpeed.toDouble()
        val isMuted = muted
        mpvExec { m ->
            m.setPropertyDouble("speed", speed)
            m.setPropertyBoolean("mute", isMuted)
        }
        applyMpvAspect()
    }


    private fun onPlaybackReadyCommon(gen: Int) {
        if (destroyed || gen != playbackGeneration) return
        hasReportedStart = true
        triedZeroRestart = false
        if (!isBuffering && firstFrameRendered()) hideFreezeFrame()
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
                val k = keys.next().replace("\r", "").replace("\n", "").trim()
                val v = obj.optString(k, "").replace("\r", "").replace("\n", "").trim()
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
        } catch (_: Throwable) {
        }
        return out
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
        // Keep libmpv alive after an end-file error so reconnect retries
        // can loadfile again on the same instance.
        m.setOptionString("idle", "yes")
        m.command("apply-profile", "fast")
        // HW/SW is always auto by source: mpvEx hwdec chain
        // HW+ -> HW(copy) -> SW, all codecs. No manual switch.
        m.setOptionString("hwdec", "mediacodec,mediacodec-copy,no")
        m.setOptionString("hwdec-codecs", "all")
        // mpvEx precise seeking.
        m.setOptionString("hr-seek", "yes")
        m.setOptionString("hr-seek-framedrop", "no")
        // Smooth playback: drop late frames (decoder + VO) instead of
        // stuttering to catch up; SW decode uses all cores.
        m.setOptionString("framedrop", "decoder+vo")
        m.setOptionString("vd-lavc-threads", "0")
        // Seek inside the demuxer cache stays instant even when the
        // server does not advertise range support well.
        m.setOptionString("demuxer-seekable-cache", "yes")
        m.setOptionString("msg-level", "all=warn")
        m.setOptionString("ytdl", "no")
        // Real CA bundle ships in the library, so TLS verify can stay on.
        m.setOptionString("tls-verify", "yes")
        m.setOptionString("tls-ca-file", "${filesDir.path}/cacert.pem")
        // Cache exactly like Nuvio: demuxer byte caps only, no cache /
        // cache-secs / readahead / cache-pause options. Those extra
        // options made MPV stall and rebuffer on device (phone-proven
        // 2026-12-20). Forward cap was Nuvio's 64 MiB; 32 MiB back
        // is about 10 seconds. A 20 GB remux still streams: cache size
        // is not a file-size limit, range requests feed it continuously.
        m.setOptionString("demuxer-lavf-o", "protocol_whitelist=[file,crypto,data,http,https,tcp,tls]")
        // Slow mobile data: FFmpeg HTTP layer reconnects itself on a
        // dropped connection (streamed + delay cap) instead of ending
        // the file; no rw_timeout, loading has no time limit.
        m.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
        // Forward cap raised 64 -> 96 MiB so a burst of signal banks
        // more ahead-buffer to ride out slow patches. Back stays
        // 32 MiB (about 10 seconds, KING's order).
        m.setOptionString("demuxer-max-bytes", "96MiB")
        m.setOptionString("demuxer-max-back-bytes", "32MiB")
        m.setOptionString("user-agent", DEFAULT_UA)
        // Remaining Nuvio initOptions.
        m.setOptionString("vd-lavc-film-grain", "cpu")
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "no")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        m.setOptionString("sub-ass-override", "no")
        // Subtitles OFF by default: never auto-select a track.
        // A panel pick sets sid explicitly after load.
        m.setOptionString("sid", "no")
        m.setOptionString("sub-auto", "no")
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
            if (destroyed || !mpvActive || gen != playbackGeneration) return
            when (eventId) {
                MPV.mpvEvent.MPV_EVENT_START_FILE -> {
                    mpvLastErrorLog = null
                    isBuffering = true
                    handler.post {
                        if (!destroyed && gen == playbackGeneration) {
                            evalJs("UI.buffering(true)")
                            showFreezeFrame()
                        }
                    }
                }
                MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
                    mpvFileLoaded = true
                    hasReportedStart = true
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != playbackGeneration) return@mpvExec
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
                        m.setPropertyBoolean("mute", muted)
                        val stillCaching = m.getPropertyBoolean("paused-for-cache") == true
                        var tracks = readMpvTracksLocked(m)
                        // Re-apply the user's subtitle pick (label
                        // match, unique only); no pick = stays off.
                        val wantedSub = subChoiceLabel
                        if (wantedSub != null) {
                            val matches = tracks.second.filter { it.label == wantedSub }
                            if (matches.size == 1) {
                                m.setPropertyInt("sid", matches[0].id)
                                tracks = tracks.first to tracks.second.map {
                                    it.copy(selected = it.id == matches[0].id)
                                }
                            }
                        }
                        handler.post {
                            if (destroyed || !mpvActive || gen != playbackGeneration) return@post
                            mpvAudioTracks = tracks.first
                            mpvSubTracks = tracks.second
                            // Keep poster/last frame + ring until
                            // PLAYBACK_RESTART (first frame), otherwise
                            // the freeze hides before video is visible
                            // and the screen flashes black.
                            isBuffering = true
                            evalJs("UI.buffering(${!userPaused})")
                            syncFreezeFrame()
                            onPlaybackReadyCommon(gen)
                        }
                    }
                }
                MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != playbackGeneration) return@mpvExec
                        if (mpvPendingSeekMs > 1000L) {
                            val target = mpvPendingSeekMs
                            mpvPendingSeekMs = 0L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = mpvStartTimeApplied && curMs >= (target - 8000L).coerceAtLeast(1000L)
                            if (!alreadyAtTarget) {
                                m.command("seek", (target / 1000.0).toString(), "absolute")
                                handler.post {
                                    if (!destroyed && gen == playbackGeneration) {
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
                            if (destroyed || !mpvActive || gen != playbackGeneration) return@post
                            mpvAudioTracks = tracks.first
                            mpvSubTracks = tracks.second
                            isBuffering = stillCaching
                            // PLAYBACK_RESTART = a real frame is on
                            // screen: poster is done, capture this
                            // frame for any later loading.
                            onRealFrameShown()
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
                    val failed = endReason.equals("error", ignoreCase = true)
                    mpvExec { m ->
                        val eof = m.getPropertyBoolean("eof-reached") == true
                        handler.post {
                            handleStreamEnd(PlayerPrefs.ENGINE_MPV, gen, eof, failed)
                        }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: Double) {
            if (destroyed || !mpvActive || mpvActiveGen != playbackGeneration) return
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
                "demuxer-cache-time" -> if (value > 0.0) mpvCacheTimeMs = (value * 1000.0).toLong()
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (destroyed || !mpvActive || mpvActiveGen != playbackGeneration) return
            when (property) {
                "pause" -> mpvPaused = value
                "seeking" -> if (!value && mpvFileLoaded && !userPaused) {
                    // Seek landed: normal players drop the ring as soon
                    // as frames flow again, not only on cache events.
                    mpvExec { m ->
                        if (m.getPropertyBoolean("paused-for-cache") != true) {
                            handler.post {
                                if (!destroyed && mpvActiveGen == playbackGeneration) {
                                    isBuffering = false
                                    evalJs("UI.buffering(false)")
                                    hideFreezeFrame()
                                }
                            }
                        }
                    }
                }
                "paused-for-cache" -> {
                    isBuffering = value
                    handler.post {
                        if (!destroyed && mpvActiveGen == playbackGeneration) {
                            if (value) captureFreezeNow()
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
        val gen = playbackGeneration
        try {
            mpvExecutor.execute {
                if (destroyed || !mpvActive || gen != playbackGeneration) return@execute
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
                            m.setPropertyString("hwdec", "mediacodec,mediacodec-copy,no")
                            m.setPropertyBoolean("pause", userPaused)
                            m.setPropertyBoolean("mute", muted)
                            m.setPropertyString("aid", "auto")
                            // Start every load with subtitles off;
                            // FILE_LOADED re-applies a panel pick.
                            m.setPropertyString("sid", "no")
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
                            // load can re-apply that state. Preserve a
                            // user pause across switches/reconnects.
                            m.setPropertyBoolean("pause", userPaused)
                        } else {
                            // Surface recreated by rotation: pending
                            // url is consumed (file loaded or still
                            // loading), so rebind VO and undo the
                            // pause surfaceDestroyed applied, else
                            // landscape stays frozen/black with no
                            // error and no fallback.
                            m.setPropertyString("vo", "gpu-next")
                            m.setPropertyBoolean("pause", userPaused)
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("StremBoxMPV", "LibMPV init/play failed", t)
                    val reason = (t.message ?: t.javaClass.simpleName).replace("'", "").take(48)
                    handler.post {
                        if (destroyed || gen != playbackGeneration) return@post
                        if (!tryAutoFallback(PlayerPrefs.ENGINE_MPV, lastPositionMs, gen)) {
                            evalJs("window._showToast&&window._showToast('MPV: $reason')")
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
        fsSurface.visibility = View.GONE
        exoSurface.visibility = View.GONE
        exoSubtitleView.visibility = View.GONE
        mpvSurface.visibility = View.VISIBLE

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

    // SDR colour: COLOR_MODE_DEFAULT pins the window/display to
    // sRGB, which desaturates BT.709 video on wide-gamut AMOLED
    // panels (KING: EXO/N-EXO/FS SDR feeka, MPV sahi -- MPV's
    // SurfaceControl layer is not pinned that way). Wide-gamut
    // window mode lets SurfaceFlinger map BT.709 SDR to the panel
    // gamut preserving saturation; HDR keeps COLOR_MODE_HDR.
    private fun applyWindowColorMode(hdr: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = if (hdr) {
                ActivityInfo.COLOR_MODE_HDR
            } else {
                ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            }
        }
    }

    private fun startExo(seekToMs: Long, gen: Int, engine: String) {
        fsSurface.visibility = View.GONE
        exoSurface.visibility = View.VISIBLE
        // Start in SDR wide-gamut mode; onTracksChanged switches
        // to HDR only when the selected track itself is HDR.
        applyWindowColorMode(hdr = false)
        mpvSurface.visibility = View.GONE
        exoSubtitleView.setCues(emptyList())
        exoSubtitleView.visibility = View.VISIBLE
        exoFirstFrameRendered = false
        exoVideoRotation = 0
        exoDecoderMode = "HW" // auto: HW first, label follows actual decoder

        val loadControl = DefaultLoadControl.Builder()
            // Slow mobile data: start on 0.8s, resume after rebuffer
            // on 1.5s, but bank up to 90s ahead whenever signal allows
            // so slow patches ride on buffer instead of the ring.
            .setBufferDurationsMs(30_000, 90_000, 800, 1_500)
            .setBackBuffer(60_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val hdrs = parseStreamHeaders(streamHeadersJson)
        val ua = hdrs.entries.firstOrNull { it.key.equals("user-agent", true) }?.value
            ?: DEFAULT_UA
        val extraHdrs = hdrs.filterKeys { !it.equals("user-agent", true) }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(60_000)
            .setUserAgent(ua)
        if (extraHdrs.isNotEmpty()) httpFactory.setDefaultRequestProperties(extraHdrs)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(4))

        val ffmpegAudioMimes = setOf(
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3,
            MimeTypes.AUDIO_E_AC3_JOC,
            MimeTypes.AUDIO_DTS,
            MimeTypes.AUDIO_DTS_HD,
            MimeTypes.AUDIO_DTS_EXPRESS,
            MimeTypes.AUDIO_DTS_X,
            MimeTypes.AUDIO_TRUEHD,
        )
        val codecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            when {
                // Force Jellyfin FFmpeg for surround codecs. Some phones
                // claim AC3/DTS MediaCodec support but then play silent
                // or fail; FFmpeg decoding is the reliable path.
                mimeType in ffmpegAudioMimes -> emptyList()
                else -> MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType,
                    requiresSecureDecoder,
                    requiresTunnelingDecoder,
                )
            }
        }
        // EXO: Jellyfin FFmpeg renderer, loaded by class name.
        // EXN: NextLib FFmpeg audio+video renderers (renamed native
        // libs, no clash with MPV); Jellyfin's are removed inside
        // ExnRenderersFactory so EXN is purely NextLib.
        val renderers = if (engine == PlayerPrefs.ENGINE_EXN) {
            ExnRenderersFactory(this)
        } else {
            DefaultRenderersFactory(this)
        }
            .setMediaCodecSelector(codecSelector)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setAllowedVideoJoiningTimeMs(5_000)

        // HLS/DASH on slow data: start from a low bandwidth estimate
        // so the first segments are a quality the net can feed, then
        // adapt up/down freely (mixed-mime + non-seamless switches
        // allowed, never forced to the highest bitrate).
        val bandwidthMeter = DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(600_000L)
            .build()
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                // Subtitles OFF by default: text track type starts
                // disabled on every start; onTracksChanged enables
                // only the user's panel pick, never an auto track.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setForceHighestSupportedBitrate(false)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowVideoNonSeamlessAdaptiveness(true)
                .build()
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
        exoPlayer = player
        player.setVideoSurfaceView(exoSurface)
        player.setSeekParameters(SeekParameters.EXACT)
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.setPlaybackSpeed(currentSpeed)
        player.volume = if (muted) 0f else 1f
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (destroyed || gen != playbackGeneration) return
                val name = decoderName.lowercase(Locale.ROOT)
                exoDecoderMode = if (
                    "ffmpeg" in name || "software" in name ||
                    name.startsWith("omx.google") || name.startsWith("c2.android")
                ) {
                    "SW"
                } else {
                    "HW"
                }
                sendState()
            }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (destroyed || gen != playbackGeneration) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        isBuffering = true
                        if (exoFirstFrameRendered) captureFreezeNow()
                        if (!userPaused) showFreezeFrame()
                    }
                    Player.STATE_READY -> {
                        isBuffering = false
                        hasReportedStart = true
                        if (player.duration > 0L) lastDurationMs = player.duration
                        refreshExoTracks()
                        // No frame on the surface yet; hiding the
                        // poster/freeze here flashes black.
                        if (exoFirstFrameRendered) hideFreezeFrame()
                        onPlaybackReadyCommon(gen)
                    }
                    Player.STATE_ENDED -> {
                        captureCurrentPosition()
                        handleStreamEnd(engine, gen, eofReached = true)
                        return
                    }
                }
                evalJs("UI.buffering(${isBuffering && !userPaused})")
                sendState()
            }

            override fun onRenderedFirstFrame() {
                if (destroyed || gen != playbackGeneration) return
                exoFirstFrameRendered = true
                // Real frame on screen: poster is done, capture
                // this frame for any later loading.
                onRealFrameShown()
                if (!isBuffering) hideFreezeFrame()
                applyExoAspect()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (destroyed || gen != playbackGeneration) return
                exoVideoW = videoSize.width
                exoVideoH = videoSize.height
                exoVideoRotation = videoSize.unappliedRotationDegrees
                applyExoAspect()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (destroyed || gen != playbackGeneration) return
                val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if ((videoGroups.isNotEmpty() && videoGroups.none { it.isSupported }) ||
                    (audioGroups.isNotEmpty() && audioGroups.none { it.isSupported })
                ) {
                    if (tryCodecFallback(max(lastPositionMs, player.currentPosition), gen)) return
                }
                // Tell the window the content is HDR so the display
                // pipeline keeps BT.2020/PQ or HLG colour instead of
                // flattening it to SDR. Dolby Vision is named in the
                // codec string (dvhe/dvh1) even when colorInfo is thin.
                // Selected video format only: an unselected HDR
                // alternate rendition must not push SDR playback
                // into HDR window mode (washed-out SDR colour).
                val hdr = tracks.groups.any { group ->
                    group.type == C.TRACK_TYPE_VIDEO &&
                        (0 until group.mediaTrackGroup.length).any { i ->
                            if (!group.isTrackSelected(i)) return@any false
                            val f = group.mediaTrackGroup.getFormat(i)
                            val transfer = f.colorInfo?.colorTransfer
                            transfer == C.COLOR_TRANSFER_ST2084 ||
                                transfer == C.COLOR_TRANSFER_HLG ||
                                (f.codecs?.contains("dvhe", true) == true) ||
                                (f.codecs?.contains("dvh1", true) == true)
                        }
                }
                applyWindowColorMode(hdr)
                applyExoSubChoice(player)
                refreshExoTracks()
                sendState()
            }

            override fun onCues(cueGroup: CueGroup) {
                if (destroyed || gen != playbackGeneration) return
                exoSubtitleView.setCues(cueGroup.cues)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (destroyed || gen != playbackGeneration) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    lastPositionMs = newPosition.positionMs
                    if (player.playbackState == Player.STATE_READY && isBuffering) {
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                    }
                    sendState()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (destroyed || gen != playbackGeneration) return
                android.util.Log.w("StremBoxEXO", "${engineDisplayName(engine)} error", error)
                captureCurrentPosition()
                handleStreamEnd(engine, gen, failed = true)
            }
        })

        // Signed HLS/DASH URLs often have no .m3u8/.mpd extension;
        // name the mime type so Media3 picks the right source factory
        // instead of the progressive extractor.
        val lowerUrl = streamUrl.lowercase(Locale.ROOT)
        val mime = when {
            ".m3u8" in lowerUrl -> MimeTypes.APPLICATION_M3U8
            ".mpd" in lowerUrl -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        val item = MediaItem.Builder()
            .setUri(Uri.parse(streamUrl))
            .apply { if (mime != null) setMimeType(mime) }
            .build()
        if (seekToMs > 1000L) player.setMediaItem(item, seekToMs) else player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = !userPaused
    }

    // Fourth engine: FSPlayer. ijkplayer-style lifecycle
    // (setDataSource/prepareAsync/start) on FFmpeg 8.1.2.
    // SW decode only, one straight path: on KING's phone the
    // HW (MediaCodec) path gave green-glitch rotated video and
    // HW/SW switching never settled (2026-12-21 video), so FS
    // never tries HW. Label is always SW, no switch/flicker.
    private fun startFs(seekToMs: Long, gen: Int) {
        exoSurface.visibility = View.GONE
        applyWindowColorMode(hdr = false)
        exoSubtitleView.visibility = View.GONE
        mpvSurface.visibility = View.GONE
        fsSurface.visibility = View.VISIBLE
        fsFirstFrameRendered = false
        fsPrepared = false
        fsVideoW = 0
        fsVideoH = 0
        fsSarRatio = 1f
        fsSeekTargetMs = -1L
        fsSeekable = true
        fsAudioOnly = false
        fsScalingMode = -1
        fsAppliedRotation = -1
        fsVideoRotation = 0
        fsDecoderMode = "SW" // SW only, always; no HW/SW switch
        fsBufferedMs = 0L
        fsPendingSeekMs = seekToMs
        fsLastPosMs = -1L
        fsLastMoveAtMs = System.currentTimeMillis()
        applyFsAspect()

        val player = try {
            FSPlayer()
        } catch (t: Throwable) {
            android.util.Log.w("StremBoxFS", "FSPlayer init failed", t)
            handler.post { handleStreamEnd(PlayerPrefs.ENGINE_FS, gen, failed = true) }
            return
        }
        fsPlayer = player
        try {
            // Player options: SW decode only (mediacodec off --
            // the HW path green-glitches and rotates wrong on
            // KING's phone), packet buffering so slow data rides
            // on buffer, framedrop so late SW frames never
            // stutter-catch-up.
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 0L)
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 0L)
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 0L)
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1L)
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 15L * 1024L * 1024L)
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1L)
            // Accurate seek OFF: it decodes the whole GOP before
            // showing a frame, so every seek stalls for seconds
            // on network HEVC/SW (KING: seeking atak rahi hai).
            // Keyframe seek lands at once near the target, like
            // normal online players; official example leaves it off.
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 0L)
            // We seek to the resume point then start ourselves;
            // auto-start on prepared flashes frame 0 first.
            player.setOption(FSPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0L)
            // No direct HDR output on the SW path: FS renders to
            // an 8-bit target and tone-maps HDR to SDR itself;
            // direct HDR display was part of the green-glitch
            // picture on KING's phone. SDR wide-gamut window
            // mode (set at start) stays for the whole session.
            try { player.setAllowHDRDirectDisplay(false) } catch (_: Throwable) {}
            // Neutral colour preference (FSPlayer API verified in
            // the 1.1.2 AAR; FS_COLOR_DEFAULT = 1.0f): no fake
            // saturation/contrast boost on SDR or HDR.
            try { player.setColorPreference(1f, 1f, 1f) } catch (_: Throwable) {}
            // Slow mobile data: HTTP layer reconnects itself on a
            // dropped connection instead of ending the file. No
            // rw_timeout: loading has no time limit.
            player.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)
            player.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", 1L)
            player.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", 5L)
            player.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "multiple_requests", 1L)

            val hdrs = parseStreamHeaders(streamHeadersJson)
            val ua = hdrs.entries.firstOrNull { it.key.equals("user-agent", true) }?.value
                ?: DEFAULT_UA
            player.setOption(FSPlayer.OPT_CATEGORY_FORMAT, "user_agent", ua)
            val headerMap = LinkedHashMap<String, String>()
            // UA goes through the user_agent option above; putting
            // it in the headers map too sends it twice.
            for ((k, v) in hdrs) {
                if (!k.equals("user-agent", true)) headerMap[k] = v
            }

            player.setAudioStreamType(AudioManager.STREAM_MUSIC)
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            player.setScreenOnWhilePlaying(true)
            player.setSpeed(currentSpeed)
            val vol = if (muted || userPaused) 0f else 1f
            player.setVolume(vol, vol)
            if (fsSurface.holder.surface?.isValid == true) {
                player.setDisplay(fsSurface.holder)
            }
            // Picture controls only after the display is bound
            // (official FSPlayer example order); applied before
            // setDisplay they are dropped by the native renderer
            // and the caches below blocked re-applying them --
            // stretched/sideways FS picture on the phone. If the
            // surface is not ready yet, surfaceCreated re-applies.
            fsScalingMode = -1
            fsAppliedRotation = -1
            applyFsAspect()

            player.setOnPreparedListener { mp ->
                if (destroyed || gen != playbackGeneration) return@setOnPreparedListener
                fsPrepared = true
                try {
                    val dur = mp.duration
                    if (dur > 0L) lastDurationMs = dur
                } catch (_: Throwable) {}
                val hasVideo = refreshFsTracks()
                fsAudioOnly = !hasVideo
                updateFsDecoderMode()
                val resumeSeekMs = fsPendingSeekMs
                fsPendingSeekMs = 0L
                if (resumeSeekMs > 1000L) {
                    fsSeekTargetMs = resumeSeekMs
                    fsSeekStartedAtMs = System.currentTimeMillis()
                    fsSeekFromMs = 0L
                    try {
                        mp.seekTo(resumeSeekMs)
                    } catch (_: Throwable) {
                        fsSeekTargetMs = -1L
                    }
                }
                // Start even when user-paused so the real frame
                // renders; VIDEO_RENDERING_START pauses it there
                // (volume is already 0, so no audio blip). Same
                // hold when the app was backgrounded mid-prepare:
                // no audio playing behind another app.
                if (wasPlayingBeforePause) {
                    try { mp.setVolume(0f, 0f) } catch (_: Throwable) {}
                }
                try { mp.start() } catch (_: Throwable) {}
                if (fsAudioOnly) {
                    // No video track: VIDEO_RENDERING_START never
                    // fires, so the poster/ring would stick forever
                    // and a paused start would keep playing muted.
                    fsFirstFrameRendered = true
                    if (userPaused || wasPlayingBeforePause) {
                        try { mp.pause() } catch (_: Throwable) {}
                    }
                    isBuffering = false
                    evalJs("UI.buffering(false)")
                    hideFreezeFrame()
                    onPlaybackReadyCommon(gen)
                }
                // hasReportedStart waits for the first real frame
                // (rendering/audio start): an error after prepared
                // but before any frame must hand over to the next
                // engine at once, not reconnect five times.
                applyLivePreferences()
                sendState()
            }
            player.setOnInfoListener { _, what, extra ->
                if (destroyed || gen != playbackGeneration) return@setOnInfoListener true
                when (what) {
                    IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        val firstFrame = !fsFirstFrameRendered
                        fsFirstFrameRendered = true
                        // SW path tone-maps to SDR itself; the
                        // window stays SDR wide-gamut (no HDR
                        // mode switch, no green-glitch colour).
                        applyWindowColorMode(hdr = false)
                        onRealFrameShown()
                        if (firstFrame) onPlaybackReadyCommon(gen)
                        if (userPaused) {
                            try { player.pause() } catch (_: Throwable) {}
                            val v = if (muted) 0f else 1f
                            try { player.setVolume(v, v) } catch (_: Throwable) {}
                            isBuffering = false
                            evalJs("UI.buffering(false)")
                            // Resume seek may not have landed yet:
                            // keep the stuck frame up until it does.
                            if (fsSeekTargetMs < 0L) hideFreezeFrame()
                        } else if (wasPlayingBeforePause) {
                            // Backgrounded mid-prepare: hold paused
                            // and silent until onResume restarts it.
                            try { player.pause() } catch (_: Throwable) {}
                        } else {
                            // Play was pressed before the first
                            // frame: volume was held at 0 for the
                            // paused start, restore it now.
                            val v = if (muted) 0f else 1f
                            try { player.setVolume(v, v) } catch (_: Throwable) {}
                            if (!isBuffering) hideFreezeFrame()
                        }
                        updateFsDecoderMode()
                        refreshFsTracks()
                    }
                    IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START -> {
                        if (fsAudioOnly && !hasReportedStart) {
                            onPlaybackReadyCommon(gen)
                        }
                    }
                    IMediaPlayer.MEDIA_INFO_NOT_SEEKABLE -> {
                        fsSeekable = false
                    }
                    IMediaPlayer.MEDIA_INFO_METADATA_UPDATE,
                    IMediaPlayer.MEDIA_INFO_COMPONENT_OPEN -> {
                        refreshFsTracks()
                    }
                    IMediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        isBuffering = true
                        if (fsFirstFrameRendered) captureFreezeNow()
                        if (!userPaused) {
                            showFreezeFrame()
                            evalJs("UI.buffering(true)")
                        }
                    }
                    IMediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        // Before the first frame this must not drop
                        // the ring: nothing is on screen yet. After
                        // it, buffering end means playback is
                        // flowing again -- drop ring and seek hold
                        // even if seek-complete never fired, else
                        // the ring sticks forever after a seek.
                        if (fsFirstFrameRendered) {
                            fsSeekTargetMs = -1L
                            if (!userPaused) {
                                isBuffering = false
                                evalJs("UI.buffering(false)")
                                hideFreezeFrame()
                            }
                        }
                    }
                    IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START,
                    IMediaPlayer.MEDIA_INFO_MEDIA_ACCURATE_SEEK_COMPLETE,
                    IMediaPlayer.MEDIA_INFO_AFTER_SEEK_FIRST_FRAME -> {
                        fsSeekTargetMs = -1L
                        fsLastMoveAtMs = System.currentTimeMillis()
                        if (!userPaused) {
                            isBuffering = false
                            evalJs("UI.buffering(false)")
                            if (fsFirstFrameRendered) hideFreezeFrame()
                        } else {
                            // Paused seek: repaint the landed frame
                            // and refresh the stuck-frame capture.
                            try { player.refreshPicture() } catch (_: Throwable) {}
                            hideFreezeFrame()
                            captureFreezeNow()
                        }
                    }
                    IMediaPlayer.MEDIA_INFO_VIDEO_DECODER_OPEN -> {
                        updateFsDecoderMode()
                        refreshFsTracks()
                    }
                    // FS reports the stream rotation metadata here
                    // (ijk heritage) and does not turn the picture
                    // itself on the SW path -- KING's screenshot:
                    // video + subtitle 90 degrees sideways.
                    // applyFsAspect pushes it to the native
                    // renderer via setRotateDegrees; the surface
                    // itself stays full landscape.
                    IMediaPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED -> {
                        fsVideoRotation = ((extra % 360) + 360) % 360
                        applyFsAspect()
                    }
                }
                sendState()
                true
            }
            player.setOnBufferingUpdateListener { _, percent ->
                if (destroyed || gen != playbackGeneration) return@setOnBufferingUpdateListener
                if (lastDurationMs > 0L && percent in 0..100) {
                    fsBufferedMs = lastDurationMs * percent / 100L
                }
            }
            player.setOnSeekCompleteListener {
                if (destroyed || gen != playbackGeneration) return@setOnSeekCompleteListener
                fsSeekTargetMs = -1L
                fsLastMoveAtMs = System.currentTimeMillis()
                try {
                    val pos = player.currentPosition
                    if (pos > 0L) lastPositionMs = pos
                } catch (_: Throwable) {}
                if (!userPaused) {
                    if (fsFirstFrameRendered) {
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                    }
                } else {
                    try { player.refreshPicture() } catch (_: Throwable) {}
                    hideFreezeFrame()
                    captureFreezeNow()
                }
                sendState()
            }
            player.setOnVideoSizeChangedListener { _, width, height, sarNum, sarDen ->
                if (destroyed || gen != playbackGeneration) return@setOnVideoSizeChangedListener
                if (width > 0 && height > 0) {
                    fsVideoW = width
                    fsVideoH = height
                    fsSarRatio = if (sarNum > 0 && sarDen > 0) {
                        sarNum.toFloat() / sarDen.toFloat()
                    } else {
                        1f
                    }
                    applyFsAspect()
                }
            }
            player.setOnCompletionListener {
                if (destroyed || gen != playbackGeneration) return@setOnCompletionListener
                fsSeekTargetMs = -1L
                captureCurrentPosition()
                handleStreamEnd(PlayerPrefs.ENGINE_FS, gen, eofReached = true)
            }
            player.setOnErrorListener { _, what, extra ->
                if (destroyed || gen != playbackGeneration) return@setOnErrorListener true
                android.util.Log.w("StremBoxFS", "FS error what=$what extra=$extra")
                fsSeekTargetMs = -1L
                captureCurrentPosition()
                handleStreamEnd(PlayerPrefs.ENGINE_FS, gen, failed = true)
                true
            }

            player.setDataSource(streamUrl, headerMap)
            player.prepareAsync()
        } catch (t: Throwable) {
            android.util.Log.w("StremBoxFS", "FS start failed", t)
            handler.post { handleStreamEnd(PlayerPrefs.ENGINE_FS, gen, failed = true) }
        }
    }

    private fun updateFsDecoderMode() {
        // SW only, always: no decoder query, no HW/SW switch,
        // no label flicker. Just make sure the renderer
        // rotation for the SW frame is applied.
        fsDecoderMode = "SW"
        applyFsAspect()
    }

    // Returns true when the stream has a video track.
    private fun refreshFsTracks(): Boolean {
        val player = fsPlayer ?: return true
        try {
            val infos = player.getTrackInfo() ?: return true
            var hasVideo = false
            val audio = mutableListOf<MpvTrackChoice>()
            val subs = mutableListOf<MpvTrackChoice>()
            val selectedAudio = try {
                player.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO)
            } catch (_: Throwable) { -1 }
            val selectedSub = try {
                val sub = player.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
                if (sub >= 0) sub
                else player.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT)
            } catch (_: Throwable) { -1 }
            for (i in infos.indices) {
                val info = infos[i] ?: continue
                val type = info.getTrackType()
                if (type == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO) hasVideo = true
                if (type != ITrackInfo.MEDIA_TRACK_TYPE_AUDIO &&
                    type != ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE &&
                    type != ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
                ) continue
                val lang = info.getLanguage()?.uppercase(Locale.ROOT).orEmpty()
                val inline = info.getInfoInline().orEmpty().trim()
                val label = when {
                    inline.isNotBlank() && lang.isNotBlank() &&
                        !inline.contains(lang, ignoreCase = true) -> "$inline ($lang)"
                    inline.isNotBlank() -> inline
                    lang.isNotBlank() -> lang
                    type == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO -> "Track ${audio.size + 1}"
                    else -> "Subtitle ${subs.size + 1}"
                }
                if (type == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    audio.add(MpvTrackChoice(i, label, i == selectedAudio))
                } else {
                    subs.add(MpvTrackChoice(i, label, i == selectedSub))
                }
            }
            fsAudioTracks = audio
            fsSubTracks = subs
            // Subtitles OFF by default: FS auto-selects a subtitle
            // track on prepare, so deselect it unless the user
            // picked that exact label in the panel. Runs on every
            // track refresh, so late/component-open tracks cannot
            // auto-turn subtitles on either.
            val wantedSub = subChoiceLabel
            val selected = subs.firstOrNull { it.selected }
            if (wantedSub == null) {
                if (selected != null) {
                    try { player.deselectTrack(selected.id) } catch (_: Throwable) {}
                    fsSubTracks = subs.map { it.copy(selected = false) }
                }
            } else {
                val matches = subs.filter { it.label == wantedSub }
                if (matches.size == 1) {
                    if (selected?.id != matches[0].id) {
                        try { player.selectTrack(matches[0].id) } catch (_: Throwable) {}
                        fsSubTracks = subs.map {
                            it.copy(selected = it.id == matches[0].id)
                        }
                    }
                } else if (selected != null) {
                    try { player.deselectTrack(selected.id) } catch (_: Throwable) {}
                    fsSubTracks = subs.map { it.copy(selected = false) }
                }
            }
            // Empty/unknown track list at prepared is not proof
            // of audio-only; only audio-with-no-video is.
            return hasVideo || audio.isEmpty()
        } catch (_: Throwable) {
            return true
        }
    }

    // FS surface stays the whole landscape container for
    // Original/Fill/Stretch: FSPlayer's native renderer already
    // fits/covers/stretches the picture (rotation included) into
    // its surface via setScalingMode. Also sizing the surface to
    // a computed video-aspect box double-applied the aspect --
    // with rotation metadata the inverted ratio made a portrait
    // box, so controls were landscape but the video played
    // portrait/stretched inside it (KING's FS screenshots).
    // Only the fixed 16:9 / 4:3 modes size the surface, and that
    // box comes from the target ratio alone, never the video's.
    private fun applyFsAspect() {
        if (!::fsSurface.isInitialized || !::videoContainer.isInitialized) return
        val viewW = videoContainer.width
        val viewH = videoContainer.height
        if (viewW <= 0 || viewH <= 0) return
        val viewRatio = viewW.toFloat() / viewH.toFloat()
        var targetW = viewW
        var targetH = viewH
        when (formatMode % 5) {
            3 -> { // 16:9
                val target = 16f / 9f
                if (target > viewRatio) targetH = (viewW / target).roundToInt()
                else targetW = (viewH * target).roundToInt()
            }
            4 -> { // 4:3
                val target = 4f / 3f
                if (target > viewRatio) targetH = (viewW / target).roundToInt()
                else targetW = (viewH * target).roundToInt()
            }
            else -> { // Original / Fill / Stretch: whole container,
                // native scaling mode below does the fitting.
            }
        }
        // Do NOT rotate the SurfaceView itself: its surface is a
        // separate compositor layer, so view rotation + swapped
        // layout box stretched the picture sideways (KING's FS
        // screenshot). FSPlayer rotates natively via
        // setRotateDegrees (verified in the 1.1.2 AAR) inside the
        // full landscape surface.
        fsSurface.rotation = 0f
        val lp = fsSurface.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = max(1, targetW)
            lp.height = max(1, targetH)
            lp.gravity = Gravity.CENTER
            fsSurface.layoutParams = lp
        }
        val player = fsPlayer ?: return
        // SW frames are never turned by a decoder, so the
        // renderer always applies the reported stream rotation
        // itself -- video and subtitle come out straight.
        val rotationTarget = fsVideoRotation
        if (fsAppliedRotation != rotationTarget) {
            fsAppliedRotation = rotationTarget
            try {
                player.setRotateDegrees(0f, 0f, rotationTarget.toFloat())
            } catch (_: Throwable) {}
        }
        val scalingMode = when (formatMode % 5) {
            1 -> FSPlayer.FS_SCALING_MODE_ASPECT_FILL
            2 -> FSPlayer.FS_SCALING_MODE_FILL
            else -> FSPlayer.FS_SCALING_MODE_ASPECT_FIT
        }
        // applyFsAspect runs on every layout pass; re-applying the
        // same native scaling mode each time can flicker. Only
        // mark it applied when a live player actually received
        // it: startFs calls this before the new player exists,
        // and marking it then left the new player on its default
        // (stretch) scaling forever -- the stretched FS picture.
        if (scalingMode != fsScalingMode) {
            fsScalingMode = scalingMode
            try { player.setScalingMode(scalingMode) } catch (_: Throwable) {}
        }
    }

    // Enforce the subtitle choice on EXO/N-EXO: no pick = text
    // disabled (never auto-on); a pick enables exactly the
    // uniquely matching label, anything else stays off.
    private fun applyExoSubChoice(player: ExoPlayer) {
        val wanted = subChoiceLabel
        val params = player.trackSelectionParameters
        if (wanted == null) {
            if (!params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                player.trackSelectionParameters = params.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            return
        }
        refreshExoTracks()
        val matches = exoSubTracks.filter { it.label == wanted }
        if (matches.size != 1) {
            if (!params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                player.trackSelectionParameters = params.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            return
        }
        val choice = matches[0]
        if (choice.selected &&
            !params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        ) return
        player.trackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(
                TrackSelectionOverride(choice.group.mediaTrackGroup, choice.trackIndex),
            )
            .build()
    }

    private fun refreshExoTracks() {
        val player = exoPlayer ?: return
        val audio = mutableListOf<ExoTrackChoice>()
        val subs = mutableListOf<ExoTrackChoice>()
        var audioIdx = 1
        var subIdx = 1
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO && group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val label = buildString {
                    val name = format.label.orEmpty()
                    val lang = format.language?.uppercase(Locale.ROOT).orEmpty()
                    when {
                        name.isNotBlank() && lang.isNotBlank() -> append("$name ($lang)")
                        name.isNotBlank() -> append(name)
                        lang.isNotBlank() -> append(lang)
                        group.type == C.TRACK_TYPE_AUDIO -> append("Track $audioIdx")
                        else -> append("Subtitle $subIdx")
                    }
                    if (group.type == C.TRACK_TYPE_AUDIO && format.channelCount > 0) {
                        append(" (${format.channelCount}ch)")
                    }
                    val codec = format.codecs?.substringBefore('.')?.uppercase(Locale.ROOT).orEmpty()
                    if (group.type == C.TRACK_TYPE_AUDIO && codec.isNotBlank()) append(" $codec")
                }
                val choice = ExoTrackChoice(label, group, i, group.isTrackSelected(i))
                if (group.type == C.TRACK_TYPE_AUDIO) {
                    audio.add(choice)
                    audioIdx++
                } else {
                    subs.add(choice)
                    subIdx++
                }
            }
        }
        exoAudioTracks = audio
        exoSubTracks = subs
    }

    // Size the EXO/N-EXO surface itself to the target aspect
    // (centered, container clips overflow), same as FS. SurfaceView
    // has no transform matrix, so rotation is the view rotation and
    // the layout box is swapped for 90/270 video.
    private fun applyExoAspect() {
        if (!::exoSurface.isInitialized || !::videoContainer.isInitialized) return
        val viewW = videoContainer.width
        val viewH = videoContainer.height
        if (viewW <= 0 || viewH <= 0) return
        val rotated = exoVideoRotation == 90 || exoVideoRotation == 270
        val visualRatio = if (exoVideoW > 0 && exoVideoH > 0) {
            if (rotated) exoVideoH.toFloat() / exoVideoW.toFloat()
            else exoVideoW.toFloat() / exoVideoH.toFloat()
        } else {
            16f / 9f
        }
        val viewRatio = viewW.toFloat() / viewH.toFloat()
        var targetW = viewW
        var targetH = viewH
        when (formatMode % 5) {
            0 -> { // Original: fit inside
                if (visualRatio > viewRatio) targetH = (viewW / visualRatio).roundToInt()
                else targetW = (viewH * visualRatio).roundToInt()
            }
            1 -> { // Fill: cover, crop overflow
                if (visualRatio > viewRatio) targetW = (viewH * visualRatio).roundToInt()
                else targetH = (viewW / visualRatio).roundToInt()
            }
            2 -> { // Stretch: whole container
            }
            3 -> { // 16:9
                val target = 16f / 9f
                if (target > viewRatio) targetH = (viewW / target).roundToInt()
                else targetW = (viewH * target).roundToInt()
            }
            4 -> { // 4:3
                val target = 4f / 3f
                if (target > viewRatio) targetH = (viewW / target).roundToInt()
                else targetW = (viewH * target).roundToInt()
            }
        }
        val layoutW = if (rotated) targetH else targetW
        val layoutH = if (rotated) targetW else targetH
        exoSurface.rotation = exoVideoRotation.toFloat()
        val lp = exoSurface.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.width != layoutW || lp.height != layoutH)) {
            lp.width = layoutW
            lp.height = layoutH
            lp.gravity = Gravity.CENTER
            exoSurface.layoutParams = lp
        }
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
        val gen = playbackGeneration
        mpvExec { m ->
            var tracks = readMpvTracksLocked(m)
            // Late tracks must not auto-turn subtitles on.
            if (subChoiceLabel == null && tracks.second.any { it.selected }) {
                m.setPropertyString("sid", "no")
                tracks = tracks.first to tracks.second.map { it.copy(selected = false) }
            }
            handler.post {
                if (!destroyed && gen == playbackGeneration) {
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
    // Freeze frame: poster only on the first load. After the first
    // real frame, capture the exact stuck frame at every loading
    // start (buffering, seek, pause, switch, reconnect) and show
    // it under the ring -- never the poster again, never black.
    // ------------------------------------------------------------------
    private fun showFreezeFrame() {
        if (destroyed || !::freezeView.isInitialized) return
        if (isInPictureInPictureMode) {
            freezeView.visibility = View.GONE
            return
        }
        // While an exact-frame capture is in flight, the live
        // surface still shows the stuck frame (the capture is
        // queued ahead of any seek/stop), so keep a stale freeze
        // off it; the capture shows itself when it lands.
        if (mpvScreenshotInFlight && activeEngine == PlayerPrefs.ENGINE_MPV) {
            freezeView.visibility = View.GONE
            return
        }
        if (freezeBitmap != null && !(freezeIsPoster && realFrameShown)) {
            freezeView.visibility = View.VISIBLE
        }
    }

    private fun hideFreezeFrame() {
        if (::freezeView.isInitialized) freezeView.visibility = View.GONE
    }

    private fun syncFreezeFrame() {
        // Poster/last frame stays until a real frame is on screen,
        // including a paused switch; only the ring is pause-gated.
        val loading = isBuffering || !hasReportedStart || !firstFrameRendered()
        if (loading) showFreezeFrame() else hideFreezeFrame()
    }

    // A black capture must never replace a real frame: MPV's window
    // PixelCopy can come back black (child layer not composited into
    // the copy), and that black bitmap was then shown as the "freeze
    // frame" -- the black screen on switch.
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
        freezeIsPoster = false
        realFrameShown = true
        if (::freezeView.isInitialized) {
            freezeView.scaleType = ImageView.ScaleType.FIT_CENTER
            freezeView.setImageBitmap(bmp)
        }
        if (old != null && old !== bmp) old.recycle()
        syncFreezeFrame()
    }


    // A real video frame is on screen now. Retire the poster for
    // good (this title/episode) and capture the frame itself, so
    // every later loading sits on the stuck frame. Until the
    // capture lands, the live surface under the ring already shows
    // that frame, so hiding the poster cannot flash black.
    private fun onRealFrameShown() {
        realFrameShown = true
        if (freezeIsPoster) {
            freezeIsPoster = false
            val old = freezeBitmap
            freezeBitmap = null
            if (::freezeView.isInitialized) {
                freezeView.setImageBitmap(null)
                freezeView.visibility = View.GONE
            }
            old?.recycle()
        }
        captureFreezeNow()
    }

    // EXO/N-EXO freeze frame from the SurfaceView via PixelCopy
    // (async; the periodic capture keeps a recent frame ready, and
    // a capture during buffering lands on the stuck frame). A
    // failed copy keeps the previous freeze -- never poster/black.
    private fun captureExoFreeze() {
        if (!exoFirstFrameRendered || !::exoSurface.isInitialized) return
        if (exoSurface.visibility != View.VISIBLE) return
        if (exoSurface.holder.surface?.isValid != true) return
        if (freezeCaptureInFlight) return
        val w = exoSurface.width
        val h = exoSurface.height
        if (w <= 0 || h <= 0) return
        val targetW = min(640, w)
        val targetH = max(1, h * targetW / w)
        val bmp = try {
            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        freezeCaptureInFlight = true
        lastFreezeCaptureAtMs = System.currentTimeMillis()
        try {
            PixelCopy.request(exoSurface, bmp, { result ->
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

    // Capture the exact frame on screen right now. EXO/N-EXO use
    // PixelCopy on the SurfaceView. MPV uses libmpv's screenshot-to-file
    // (video only), which works with controls up, paused, or
    // buffering -- unlike window PixelCopy, which bakes the overlay
    // in and can come back black from the child layer. The command
    // is queued on the MPV executor before any seek/stop queued
    // after it, so it grabs the frame before teardown.
    private fun captureFreezeNow() {
        if (destroyed || isInPictureInPictureMode) return
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            if (!fsFirstFrameRendered || fsAudioOnly) return
            if (!::fsSurface.isInitialized ||
                fsSurface.visibility != View.VISIBLE ||
                fsSurface.holder.surface?.isValid != true
            ) return
            val player = fsPlayer ?: return
            if (freezeCaptureInFlight) return
            freezeCaptureInFlight = true
            lastFreezeCaptureAtMs = System.currentTimeMillis()
            // getSnapshot waits for the rendering thread (official
            // doc: call it on a worker thread). On the main thread
            // it blocked the seek dispatch itself -- seek atakti
            // thi. Capture in background, show on main.
            Thread {
                var scaled: Bitmap? = null
                try {
                    val snap = player.getSnapshot(FSPlayer.FS_SNAPSHOT_TYPE_SCREEN)
                    if (snap != null) {
                        // SCREEN snapshot is the rendered picture,
                        // native rotation already applied.
                        scaled = if (snap.width > 640) {
                            val h = max(1, snap.height * 640 / snap.width)
                            Bitmap.createScaledBitmap(snap, 640, h, true)
                                .also { if (it !== snap) snap.recycle() }
                        } else {
                            snap
                        }
                    }
                } catch (_: Throwable) {
                }
                handler.post {
                    freezeCaptureInFlight = false
                    val bmp = scaled
                    if (bmp != null) {
                        if (destroyed) bmp.recycle() else setFreezeBitmap(bmp)
                    }
                }
            }.start()
            return
        }
        if (isExoFamily(activeEngine)) {
            captureExoFreeze()
            return
        }
        if (!mpvActive || !mpvFileLoaded || !realFrameShown) return
        if (mpvScreenshotInFlight || mpv == null) return
        mpvScreenshotInFlight = true
        lastFreezeCaptureAtMs = System.currentTimeMillis()
        val file = java.io.File(cacheDir, "freeze-frame.jpg")
        try {
            mpvExecutor.execute {
                var bmp: Bitmap? = null
                try {
                    val m = mpv
                    if (m != null && mpvActive) {
                        m.command("screenshot-to-file", file.absolutePath, "video")
                        if (file.exists() && file.length() > 0L) {
                            val bounds = android.graphics.BitmapFactory.Options()
                                .apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
                            var sample = 1
                            while (bounds.outWidth / (sample * 2) >= 640) sample *= 2
                            bmp = android.graphics.BitmapFactory.decodeFile(
                                file.absolutePath,
                                android.graphics.BitmapFactory.Options()
                                    .apply { inSampleSize = sample },
                            )
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { file.delete() } catch (_: Throwable) {}
                    mpvScreenshotInFlight = false
                    val captured = bmp?.takeUnless { isMostlyBlack(it) }
                    if (bmp != null && captured == null) bmp.recycle()
                    handler.post {
                        if (destroyed) {
                            captured?.recycle()
                        } else if (captured != null) {
                            setFreezeBitmap(captured)
                        } else if (freezeBitmap == null) {
                            // Screenshot gave nothing usable: fall
                            // back to window PixelCopy (controls
                            // hidden only) rather than ever
                            // showing poster/black later.
                            pixelCopyFallbackPending = true
                            lastFreezeCaptureAtMs = 0L
                            maybeCaptureFreezeFrame()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            mpvScreenshotInFlight = false
        }
    }

    // Called from the 500ms ticker; captures at most every 5s and only
    // while actually playing, scaled down so playback pays almost nothing.
    private fun maybeCaptureFreezeFrame() {
        if (destroyed || isInPictureInPictureMode || freezeCaptureInFlight) return
        val now = System.currentTimeMillis()
        if (now - lastFreezeCaptureAtMs < 5_000L) return
        // No real freeze yet (poster already retired): keep retrying
        // the exact-frame capture even while buffering/paused, so a
        // later switch never falls back to poster or black.
        if (freezeBitmap == null && realFrameShown &&
            !pixelCopyFallbackPending
        ) {
            captureFreezeNow()
            return
        }
        if ((!hasReportedStart || isBuffering || userPaused) &&
            !pixelCopyFallbackPending
        ) return
        val w = videoContainer.width
        val h = videoContainer.height
        if (w <= 0 || h <= 0) return
        val targetW = min(640, w)
        val targetH = max(1, h * targetW / w)
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            captureFreezeNow()
            return
        }
        if (isExoFamily(activeEngine)) {
            captureExoFreeze()
            return
        }
        // MPV renders into a SurfaceControl child layer, so only a window
        // PixelCopy sees it. That also sees the overlay, so capture only
        // while controls/panels are hidden (the ring is already hidden
        // while playing); the frame may be a few seconds old if controls
        // stay up, which is fine.
        if (controlsVisible || panelOpen || isBuffering || userPaused) {
            if (pixelCopyFallbackPending) {
                // PixelCopy would bake the controls in; wait for
                // them to hide, ticker retries.
                pixelCopyFallbackPending = false
                return
            }
            // Screenshot path captures video only, controls or not.
            captureFreezeNow()
            return
        }
        pixelCopyFallbackPending = false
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


    // First load only: show the poster under the ring instead of
    // black, like normal online players. Once a real frame has
    // been shown the poster is retired and never comes back; a
    // poster that arrives late (after the first frame) is dropped.
    // A new episode is a new first load, so its thumbnail/poster
    // may replace the previous episode's last frame.
    private fun loadPosterFreeze(
        url: String = streamPoster,
        replaceExisting: Boolean = false,
    ) {
        if (url.isBlank() || !url.startsWith("http")) return
        val gen = ++posterLoadGen
        Thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", DEFAULT_UA)
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                val bmp = run {
                    val bounds = android.graphics.BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 1280) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                }
                run {
                    if (bmp != null) {
                        handler.post {
                            val usable = !destroyed && gen == posterLoadGen &&
                                !realFrameShown &&
                                (replaceExisting || freezeBitmap == null)
                            if (usable) {
                                val old = freezeBitmap
                                freezeBitmap = bmp
                                freezeIsPoster = true
                                if (::freezeView.isInitialized) {
                                    freezeView.scaleType =
                                        ImageView.ScaleType.CENTER_CROP
                                    freezeView.setImageBitmap(bmp)
                                    freezeView.visibility = View.VISIBLE
                                }
                                if (old != null && old !== bmp) old.recycle()
                            } else {
                                bmp.recycle()
                            }
                        }
                    }
                }
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                if (!destroyed) {
                    if (activeEngine == PlayerPrefs.ENGINE_FS) {
                        fsPlayer?.let { player ->
                            try {
                                val pos = player.currentPosition
                                if (fsSeekTargetMs >= 0L) {
                                    // Seek in flight: hold the target
                                    // so the bar does not snap back.
                                    // Release when playback lands at
                                    // or past it (keyframe landing can
                                    // be seconds past, then the old
                                    // within-2s test never cleared and
                                    // bar+ring stuck forever), or when
                                    // the hold is stale -- the bar must
                                    // show the truth. This releases
                                    // only the UI hold, loading itself
                                    // has no time limit.
                                    // Backward seek: old position is
                                    // already past the target, so also
                                    // require the position to have
                                    // actually moved from seek start.
                                    val landed = pos > 0L &&
                                        pos >= fsSeekTargetMs - 2_000L &&
                                        kotlin.math.abs(pos - fsSeekFromMs) > 1_500L
                                    val stale = System.currentTimeMillis() -
                                        fsSeekStartedAtMs > 12_000L
                                    if (landed || stale) {
                                        fsSeekTargetMs = -1L
                                        if (pos > 0L) lastPositionMs = pos
                                        if (stale && !userPaused &&
                                            fsFirstFrameRendered
                                        ) {
                                            isBuffering = false
                                            evalJs("UI.buffering(false)")
                                            hideFreezeFrame()
                                        }
                                    } else {
                                        lastPositionMs = fsSeekTargetMs
                                    }
                                } else if (pos > 0L) {
                                    lastPositionMs = pos
                                }
                                val dur = player.duration
                                if (dur > 0L) lastDurationMs = dur
                            } catch (_: Throwable) {}
                            if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                                lastPositionMs > mpvRetryAtPosMs + 30_000L
                            ) {
                                mpvRetryCount = 0
                                mpvRetryAtPosMs = -1L
                            }
                            // Silent stall: position stuck while
                            // playing, no buffering event. Ring on
                            // the stuck frame; movement clears it.
                            val nowMs = System.currentTimeMillis()
                            if (lastPositionMs != fsLastPosMs) {
                                fsLastPosMs = lastPositionMs
                                fsLastMoveAtMs = nowMs
                                if (isBuffering && hasReportedStart && !userPaused &&
                                    fsFirstFrameRendered && fsSeekTargetMs < 0L
                                ) {
                                    isBuffering = false
                                    evalJs("UI.buffering(false)")
                                    hideFreezeFrame()
                                }
                            } else if (hasReportedStart && !userPaused &&
                                !wasPlayingBeforePause &&
                                !isBuffering && fsFirstFrameRendered &&
                                fsSeekTargetMs < 0L &&
                                nowMs - fsLastMoveAtMs > 2_000L &&
                                lastDurationMs > 0L &&
                                lastPositionMs < lastDurationMs - 3_000L
                            ) {
                                isBuffering = true
                                captureFreezeNow()
                                showFreezeFrame()
                                evalJs("UI.buffering(true)")
                            }
                            updateFsDecoderMode()
                        }
                    } else if (isExoFamily(activeEngine)) {
                        exoPlayer?.let { player ->
                            if (player.currentPosition > 0L) {
                                lastPositionMs = player.currentPosition
                            }
                            if (player.duration > 0L) lastDurationMs = player.duration
                            if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                                lastPositionMs > mpvRetryAtPosMs + 30_000L
                            ) {
                                mpvRetryCount = 0
                                mpvRetryAtPosMs = -1L
                            }
                        }
                    }
                    maybeCaptureFreezeFrame()
                    syncFreezeFrame()
                }
                if (!destroyed && overlayReady) {
                    sendState()
                    // Save resume point every 5s while playing, so a crash
                    // or force-stop does not lose the whole session.
                    val now = System.currentTimeMillis()
                    if (hasReportedStart && !userPaused && lastPositionMs > 3000L &&
                        now - lastProgressSaveAtMs >= 5_000L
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
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            for (c in fsAudioTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        } else if (isExoFamily(activeEngine)) {
            for (c in exoAudioTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        } else {
            for (c in mpvAudioTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        }
        return arr
    }


    private fun buildSubJson(): JSONArray {
        val arr = JSONArray()
        if (activeEngine == PlayerPrefs.ENGINE_FS) {
            for (c in fsSubTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        } else if (isExoFamily(activeEngine)) {
            for (c in exoSubTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        } else {
            for (c in mpvSubTracks) {
                arr.put(JSONObject().put("name", c.label).put("on", c.selected))
            }
        }
        return arr
    }


    private fun sendState() {
        if (!overlayReady) return
        val posMs = max(0L, lastPositionMs)
        val durMs = max(0L, lastDurationMs)
        val paused = userPaused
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
            .put("muted", muted)
            .put("formatMode", formatMode)
            .put("engine", activeEngine)
            .put(
                "decoderMode",
                when {
                    isExoFamily(activeEngine) -> exoDecoderMode
                    activeEngine == PlayerPrefs.ENGINE_FS -> fsDecoderMode
                    else -> when (mpvHwdecCurrent?.lowercase()) {
                        "mediacodec" -> "HW+"
                        "mediacodec-copy" -> "HW"
                        "no" -> "SW"
                        // Not reported yet: claim only the auto
                        // chain, not a specific HW+ that may not
                        // be running.
                        "", null -> "HW"
                        else -> "HW"
                    }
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
        if (::exoSubtitleView.isInitialized) {
            exoSubtitleView.visibility = if (
                isInPictureInPictureMode || !isExoFamily(activeEngine)
            ) View.GONE else View.VISIBLE
        }
        // PiP window shows only the video; never the freeze frame.
        if (isInPictureInPictureMode) hideFreezeFrame() else syncFreezeFrame()
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        if (wasPlayingBeforePause && !userPaused) {
            wasPlayingBeforePause = false
            if (activeEngine == PlayerPrefs.ENGINE_FS) {
                try {
                    val v = if (muted) 0f else 1f
                    fsPlayer?.setVolume(v, v)
                    fsPlayer?.start()
                } catch (_: Throwable) {}
            } else if (isExoFamily(activeEngine)) {
                exoPlayer?.play()
            } else if (mpvActive) {
                mpvExec { it.setPropertyBoolean("pause", false) }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (!isInPictureInPictureMode) {
            wasPlayingBeforePause = !userPaused &&
                (hasReportedStart || mpvActive || exoPlayer != null || fsPlayer != null)
            saveCurrentProgress()
            if (activeEngine == PlayerPrefs.ENGINE_FS) {
                try { fsPlayer?.pause() } catch (_: Throwable) {}
            } else if (isExoFamily(activeEngine)) {
                exoPlayer?.pause()
            } else if (mpvActive) {
                mpvExec { it.setPropertyBoolean("pause", true) }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (::freezeView.isInitialized) freezeView.setImageBitmap(null)
        freezeBitmap?.recycle()
        freezeBitmap = null
        episodeFetchGen++
        tickRunnable?.let { handler.removeCallbacks(it) }
        stopPlayback()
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
                if (playbackStopped) {
                    userPaused = false
                    failedEngines.clear()
                    mpvRetryCount = 0
                    mpvRetryAtPosMs = -1L
                    startPlayback(lastPositionMs, activeEngine)
                    return
                }
                userPaused = false
                evalJs("UI.buffering(${isBuffering || !hasReportedStart})")
                syncFreezeFrame()
                if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    try {
                        val v = if (muted) 0f else 1f
                        fsPlayer?.setVolume(v, v)
                        fsPlayer?.start()
                    } catch (_: Throwable) {}
                } else if (isExoFamily(activeEngine)) {
                    exoPlayer?.play()
                } else if (mpvActive) {
                    mpvExec { it.setPropertyBoolean("pause", false) }
                }
                sendState()
            }

            "pause" -> {
                captureFreezeNow()
                userPaused = true
                saveCurrentProgress()
                evalJs("UI.buffering(false)")
                hideFreezeFrame()
                if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    try {
                        // Pausing during prepare: prepared start()
                        // would blip audio before the first frame
                        // pause lands. Hold volume at 0 until then.
                        if (!fsFirstFrameRendered) fsPlayer?.setVolume(0f, 0f)
                        fsPlayer?.pause()
                    } catch (_: Throwable) {}
                } else if (isExoFamily(activeEngine)) {
                    exoPlayer?.pause()
                } else if (mpvActive) {
                    mpvExec { it.setPropertyBoolean("pause", true) }
                }
                sendState()
            }

            "seek" -> {
                val targetMs = max(0L, (value * 1000.0).toLong())
                // Jump inside already-buffered media is instant in
                // normal players: no ring, no freeze frame over it.
                val inBuffer = if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    // Forward cache from the native player itself;
                    // the buffering percent is stale after a seek.
                    val cachedMs = try {
                        fsPlayer?.getVideoCachedDuration() ?: 0L
                    } catch (_: Throwable) { 0L }
                    // getPlayableDuration is the official buffered-
                    // up-to position; the buffering percent of the
                    // whole duration goes stale after a seek.
                    val playableMs = try {
                        fsPlayer?.playableDuration ?: 0L
                    } catch (_: Throwable) { 0L }
                    fsPrepared &&
                        targetMs <= max(playableMs, lastPositionMs + cachedMs) &&
                        targetMs >= lastPositionMs - 60_000L
                } else if (isExoFamily(activeEngine)) {
                    val player = exoPlayer
                    player != null &&
                        player.playbackState == Player.STATE_READY &&
                        targetMs <= player.bufferedPosition &&
                        targetMs >= player.currentPosition - 60_000L
                } else {
                    mpvFileLoaded && targetMs <= mpvCacheTimeMs &&
                        targetMs >= lastPositionMs - 32_000L
                }
                if (!inBuffer) captureFreezeNow()
                isBuffering = !userPaused && !inBuffer
                evalJs("UI.buffering(${isBuffering})")
                if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    fsLastMoveAtMs = System.currentTimeMillis()
                    if (!fsSeekable) {
                        evalJs(
                            "window._showToast&&window._showToast('Seek not supported in this link')",
                        )
                        isBuffering = false
                        evalJs("UI.buffering(false)")
                        hideFreezeFrame()
                        sendState()
                        return
                    }
                    if (fsPrepared) {
                        fsSeekTargetMs = targetMs
                        fsSeekStartedAtMs = System.currentTimeMillis()
                        fsSeekFromMs = lastPositionMs
                        try {
                            fsPlayer?.seekTo(targetMs)
                        } catch (_: Throwable) {
                            fsSeekTargetMs = -1L
                        }
                    } else {
                        fsPendingSeekMs = targetMs
                    }
                } else if (isExoFamily(activeEngine)) {
                    exoPlayer?.seekTo(targetMs)
                } else if (mpvActive && mpvFileLoaded) {
                    val seekSec = value.toString()
                    mpvExec { it.command("seek", seekSec, "absolute") }
                } else {
                    mpvPendingSeekMs = targetMs
                }
                if (isBuffering) showFreezeFrame() else hideFreezeFrame()
                lastPositionMs = targetMs
                sendState()
            }

            "engine" -> {
                // Top-bar tap is a manual pick: it sticks across source
                // and episode changes for this player session.
                val next = when (value.roundToInt()) {
                    1 -> PlayerPrefs.ENGINE_EXO
                    2 -> PlayerPrefs.ENGINE_EXN
                    3 -> PlayerPrefs.ENGINE_FS
                    else -> PlayerPrefs.ENGINE_MPV
                }
                if (next != activeEngine) {
                    val resume = captureCurrentPosition()
                    autoEngineMode = false
                    preferredEngine = next
                    failedEngines.clear()
                    mpvRetryCount = 0
                    mpvRetryAtPosMs = -1L
                    evalJs(
                        "window._showToast&&window._showToast('Player: ${engineDisplayName(next)}')",
                    )
                    startPlayback(resume, next)
                }
            }

            "rate" -> {
                val sp = value.toFloat().coerceIn(0.25f, 3.0f)
                currentSpeed = sp
                applyLivePreferences()
                sendState()
            }

            "mute" -> {
                muted = value >= 0.5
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
                if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    val choice = fsAudioTracks.getOrNull(idx) ?: return
                    try { fsPlayer?.selectTrack(choice.id) } catch (_: Throwable) {}
                    refreshFsTracks()
                    val gen = playbackGeneration
                    handler.postDelayed({
                        if (!destroyed && gen == playbackGeneration &&
                            activeEngine == PlayerPrefs.ENGINE_FS
                        ) {
                            refreshFsTracks()
                            sendState()
                        }
                    }, 400)
                } else if (isExoFamily(activeEngine)) {
                    val choice = exoAudioTracks.getOrNull(idx) ?: return
                    exoPlayer?.let { player ->
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setOverrideForType(
                                TrackSelectionOverride(
                                    choice.group.mediaTrackGroup,
                                    choice.trackIndex,
                                ),
                            )
                            .build()
                    }
                    refreshExoTracks()
                } else {
                    val choice = mpvAudioTracks.getOrNull(idx) ?: return
                    if (mpvActive) mpvExec { it.setPropertyInt("aid", choice.id) }
                    refreshMpvTracks()
                }
                sendState()
            }

            "subs" -> {
                val idx = value.roundToInt()
                // Record the panel pick (or Off) so it sticks
                // across source/episode/engine switches; default
                // with no pick is OFF on every engine.
                subChoiceLabel = when {
                    idx < 0 -> null
                    activeEngine == PlayerPrefs.ENGINE_FS ->
                        fsSubTracks.getOrNull(idx)?.label
                    isExoFamily(activeEngine) ->
                        exoSubTracks.getOrNull(idx)?.label
                    else -> mpvSubTracks.getOrNull(idx)?.label
                }
                if (activeEngine == PlayerPrefs.ENGINE_FS) {
                    try {
                        if (idx < 0) {
                            val cur = fsSubTracks.firstOrNull { it.selected }
                            if (cur != null) fsPlayer?.deselectTrack(cur.id)
                        } else {
                            val choice = fsSubTracks.getOrNull(idx) ?: return
                            fsPlayer?.selectTrack(choice.id)
                        }
                    } catch (_: Throwable) {}
                    refreshFsTracks()
                    val gen = playbackGeneration
                    handler.postDelayed({
                        if (!destroyed && gen == playbackGeneration &&
                            activeEngine == PlayerPrefs.ENGINE_FS
                        ) {
                            refreshFsTracks()
                            sendState()
                        }
                    }, 400)
                } else if (isExoFamily(activeEngine)) {
                    exoPlayer?.let { player ->
                        val builder = player.trackSelectionParameters.buildUpon()
                        if (idx < 0) {
                            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        } else {
                            val choice = exoSubTracks.getOrNull(idx) ?: return
                            builder
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(
                                    TrackSelectionOverride(
                                        choice.group.mediaTrackGroup,
                                        choice.trackIndex,
                                    ),
                                )
                        }
                        player.trackSelectionParameters = builder.build()
                    }
                    refreshExoTracks()
                } else {
                    if (mpvActive) {
                        val subId = if (idx < 0) null else mpvSubTracks.getOrNull(idx)?.id
                        mpvExec { m ->
                            if (subId == null) m.setPropertyString("sid", "no")
                            else m.setPropertyInt("sid", subId)
                        }
                    }
                    refreshMpvTracks()
                }
                sendState()
            }

            "reconnect", "refresh" -> {
                val resume = captureCurrentPosition()
                failedEngines.clear()
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                startPlayback(resume, activeEngine)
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
        stopPlayback()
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
                userPaused = false
                // New episode is a new first load: its poster may
                // show until its first real frame, then the same
                // stuck-frame rule takes over.
                realFrameShown = false
                loadPosterFreeze(nextThumb, replaceExisting = true)
                val safeEpTitle = nextEpTitle.replace("\\", "").replace("'", "").replace("\n", " ").take(42)
                evalJs("UI.setup(${buildSetupConfig()})")
                evalJs("window._showToast&&window._showToast('S$nextSeason E$nextEp · $safeEpTitle', 1800)")
                startPlayback(pendingResumeMs)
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
            startPlayback(if (lastDurationMs > 0L) min(resume, lastDurationMs) else resume)
        } catch (_: Throwable) {
        }
    }
}

/**
 * EXN renderers: NextLib FFmpeg audio+video renderers only.
 * Extension mode ON also makes DefaultRenderersFactory load
 * Jellyfin's FFmpeg renderers by class name; remove those so EXN
 * is purely NextLib and EXO stays purely Jellyfin.
 */
@UnstableApi
private class ExnRenderersFactory(context: Context) : NextRenderersFactory(context) {

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context, extensionRendererMode, mediaCodecSelector,
            enableDecoderFallback, audioSink, eventHandler, eventListener, out,
        )
        out.removeAll { it.javaClass.name.startsWith("androidx.media3.decoder.ffmpeg.") }
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector,
            enableDecoderFallback, eventHandler, eventListener,
            allowedVideoJoiningTimeMs, out,
        )
        out.removeAll { it.javaClass.name.startsWith("androidx.media3.decoder.ffmpeg.") }
    }
}
