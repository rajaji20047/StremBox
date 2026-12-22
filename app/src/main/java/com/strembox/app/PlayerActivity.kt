package com.strembox.app

import android.app.PictureInPictureParams
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.content.pm.ActivityInfo
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.net.Uri
import android.os.Looper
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
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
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
import dev.jdtech.mpv.MPVLib
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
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
        // Freeze bitmap kinds (see freezeBitmapKind).
        private const val FREEZE_KIND_NATIVE = 0 // raw video frame (MPV screenshot)
        private const val FREEZE_KIND_SURFACE = 1 // EXO surface box, already cropped
        private const val FREEZE_KIND_WINDOW = 2 // whole window, borders included
        private const val FREEZE_KIND_POSTER = 3
        const val EXTRA_HEADERS = "headers"
        const val EXTRA_EPISODES_TOKEN = "episodes_token"
        const val EXTRA_RESUME_MS = "resume_ms"

        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        // Nuvio PlayerPlaybackNetworking.DEFAULT_USER_AGENT, used by
        // the first MPV only (MPV2/EXO keep DEFAULT_UA).
        private const val NUVIO_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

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

        // Shared EXO/N-EXO disk cache (normal players cache
        // streamed bytes): seek-back, reconnect at the same
        // position and EXO<->N-EXO switch reuse already
        // downloaded ranges instead of fetching them again.
        // One SimpleCache per process for its folder; LRU caps
        // it at 256 MB inside the app cache dir, so system
        // "clear cache" removes it. Creation failure returns
        // null and streaming continues uncached, never broken.
        @Volatile private var exoCache: SimpleCache? = null

        fun sharedExoCache(context: Context): SimpleCache? {
            exoCache?.let { return it }
            return synchronized(this) {
                exoCache ?: try {
                    SimpleCache(
                        File(context.cacheDir, "strembox-exo-cache"),
                        LeastRecentlyUsedCacheEvictor(256L * 1024L * 1024L),
                        StandaloneDatabaseProvider(context),
                    ).also { exoCache = it }
                } catch (_: Throwable) {
                    null
                }
            }
        }

    }

    private lateinit var root: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var mpvSurface: SurfaceView
    private lateinit var mpv2Surface: SurfaceView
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
    // What the freeze bitmap already contains, so it can be laid
    // out on the exact same box the live video occupies under the
    // manual format mode. Without this the freeze was FIT_CENTER
    // in a full-screen view: in Fill the live surface is larger
    // than the screen (cropped), but the loading frame shrank to
    // fit inside it with black borders, then jumped back big.
    private var freezeBitmapKind = FREEZE_KIND_NATIVE
    private var freezeRotation = 0
    private var freezeDisplayRatio = 0f
    // Exact EXO surface box at capture time: reusing it (same
    // format mode, same container) makes the loading frame
    // pixel-identical to the live frame, no rounding drift.
    private var freezeCaptureBoxW = 0
    private var freezeCaptureBoxH = 0
    private var freezeCaptureViewW = 0
    private var freezeCaptureViewH = 0
    private var freezeCaptureFormatMode = -1
    private var lastKnownVideoRatio = 0f
    private var realFrameShown = false
    private var posterLoadGen = 0
    private var lastFreezeCaptureAtMs = 0L
    private var freezeCaptureInFlight = false
    @Volatile private var mpvScreenshotInFlight = false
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
    private var cs3Launch: JSONObject? = null
    private var episodeFetchGen = 0

    @Volatile private var playbackGeneration = 0
    @Volatile private var activeEngine = PlayerPrefs.ENGINE_MPV
    private var preferredEngine = PlayerPrefs.ENGINE_MPV
    private var autoEngineMode = true
    private var playbackStopped = false
    @Volatile private var chapters: List<Pair<String, Double>> = emptyList()
    private val failedEngines = mutableSetOf<String>()
    // Sources already tried in this title/episode session. When
    // every engine fails before the first frame, the source
    // itself is dead (log 2026-12-21: hubcloud landing page,
    // all four engines "unrecognized file format"), so the
    // player moves to the next untried source instead of
    // reconnect-looping on the dead one.
    private val triedSourceUrls = mutableSetOf<String>()
    private var triedZeroRestart = false
    @Volatile private var userPaused = false
    private var wasPlayingBeforePause = false
    private var lastProgressSaveAtMs = 0L
    private var mpvRetryCount = 0
    private var mpvRetryAtPosMs = -1L
    // Position of the last premature end (stream dropped / wrong
    // duration). A second end at the same spot hands over to the
    // next engine instead of reconnect-looping on this one.
    private var lastPrematureEndPosMs = -1L
    private var overlayReady = false
    private var formatMode = 0
    private var muted = false
    private var lastVolumePct = 50
    private var currentSpeed = 1.0f
    @Volatile private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    private var isBuffering = true
    private var hasReportedStart = false
    private var pendingResumeMs = 0L
    private var panelOpen = false
    private lateinit var backCallback: OnBackPressedCallback
    @Volatile private var destroyed = false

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
    // True once libmpv emits START_FILE for the current load. An
    // END_FILE before that belongs to the previous file (source
    // switch), never to the link just picked.
    @Volatile private var mpvStartFileSeen = false
    @Volatile private var mpvPendingSeekMs = 0L
    @Volatile private var mpvStartTimeApplied = false
    private var playbackStartedAtMs = 0L
    @Volatile private var mpvHwdecCurrent: String? = null
    @Volatile private var mpvDisplayW = 0
    @Volatile private var mpvDisplayH = 0
    @Volatile private var mpvVideoRotation = 0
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
    @Volatile private var mpvSurroundBoost = false
    private var mpvSubTracks: List<MpvTrackChoice> = emptyList()

    // Subtitle choice for this player session: null = OFF (the
    // default, KING 2026-12-21). No engine may auto-show a
    // subtitle; only a panel pick sets a label, and that label
    // then sticks across source/episode/engine switches.
    @Volatile private var subChoiceLabel: String? = null

    // Second engine: Media3 ExoPlayer + Jellyfin FFmpeg audio decoder.
    private var exoPlayer: ExoPlayer? = null
    // One bandwidth meter for the whole player session: a fresh
    // meter per engine/source switch reset the HLS/DASH estimate
    // to the 600 kbps starting guess every time, so adaptive
    // streams restarted at the lowest quality and ramped slowly.
    private var exoBandwidthMeter: DefaultBandwidthMeter? = null
    private var exoGen = -1
    private var exoEngineKind = ""
    private var exoHeadersJson = ""
    private var exoVideoW = 0
    private var exoVideoH = 0
    private var exoVideoRotation = 0
    private var exoFirstFrameRendered = false
    private var exoDecoderMode = "HW"
    private var exoBuiltHwOn: Boolean? = null
    private var exoHdrMode: Boolean? = null
    private var exoAudioTracks: List<ExoTrackChoice> = emptyList()
    private var exoSubTracks: List<ExoTrackChoice> = emptyList()
    private var exoLoudnessEnhancer: LoudnessEnhancer? = null
    private var exoLoudnessSession = 0
    private var exoSurroundBoost = false
    // Player Logs dedupe state: only real transitions/summaries
    // are written, never a per-tick flood.
    private var lastExoStateLogged = -1
    private var lastExoTrackSummary = ""
    // EXO/N-EXO resume verify (log 2026-12-21): setMediaItem
    // start position was silently ignored on some MKVs -- READY
    // at the resume point, then playback actually ran from ~0
    // (340000 -> pos8500, 71558 -> pos2759, 199188 -> pos3573).
    private var exoPendingResumeMs = 0L
    private var exoResumeRetried = false
    private var lastExoErrorText = ""

    // Fourth engine "MPV2": Stremio libmpv fork, native libs
    // renamed (see ensureMpv2Locked). Same serialized-executor
    // discipline as the first MPV, its own instance and surface.
    private val mpv2Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StremBoxLibmpv2").apply { isDaemon = true }
    }
    @Volatile private var mpv2: MPVLib? = null
    @Volatile private var mpv2Active = false
    @Volatile private var mpv2ActiveGen = -1
    @Volatile private var mpv2SurfaceReady = false
    @Volatile private var mpv2SurfaceAttached = false
    @Volatile private var mpv2FileLoaded = false
    @Volatile private var mpv2StartFileSeen = false
    @Volatile private var mpv2FirstFrameRendered = false
    @Volatile private var mpv2PendingSeekMs = 0L
    @Volatile private var mpv2StartTimeApplied = false
    @Volatile private var mpv2HwdecCurrent: String? = null
    @Volatile private var mpv2DisplayW = 0
    @Volatile private var mpv2DisplayH = 0
    @Volatile private var mpv2VideoRotation = 0
    @Volatile private var mpv2CacheTimeMs = 0L
    @Volatile private var mpv2PendingUrl = ""
    @Volatile private var mpv2LastErrorLog: String? = null
    private var mpv2AudioTracks: List<MpvTrackChoice> = emptyList()
    private var mpv2SubTracks: List<MpvTrackChoice> = emptyList()
    @Volatile private var mpv2SurroundBoost = false

    private fun mpv2Exec(block: (MPVLib) -> Unit) {
        try {
            mpv2Executor.execute {
                val m = mpv2 ?: return@execute
                try {
                    block(m)
                } catch (t: Throwable) {
                    android.util.Log.w("StremBoxMPV2", "libmpv2 operation failed", t)
                }
            }
        } catch (_: Throwable) {
        }
    }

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
        // Mute-restore level survives app restarts; a fresh
        // session used to restore 50% even if the user had
        // muted at a far higher level.
        lastVolumePct = PlayerPrefs.getLastVolumePct(this)
        val curVol = getSystemVolumePct()
        if (curVol > 0) lastVolumePct = curVol

        streamKey = intent.getStringExtra(EXTRA_KEY).orEmpty()
        streamUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        streamTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        sourcesJson = intent.getStringExtra(EXTRA_SOURCES).orEmpty().ifBlank { "[]" }
        imdbId = intent.getStringExtra(EXTRA_IMDB).orEmpty()
        streamPoster = intent.getStringExtra(EXTRA_POSTER).orEmpty()
        streamHeadersJson = intent.getStringExtra(EXTRA_HEADERS).orEmpty()
        parseEpisodesData(getLaunchEpisodes(intent.getStringExtra(EXTRA_EPISODES_TOKEN).orEmpty()))

        PlayerLogs.init(this)
        triedSourceUrls.add(streamUrl)
        if (streamUrl.isBlank()) {
            PlayerLogs.log("APP", "player opened with blank stream url, finishing")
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

        PlayerLogs.log(
            "APP",
            "session start title=\"${streamTitle.take(80)}\" source=${PlayerLogs.safeUrl(streamUrl)} " +
                "resumeMs=$pendingResumeMs engineMode=${if (autoEngineMode) "auto" else engineDisplayName(preferredEngine)} " +
                "headers=${parseStreamHeaders(streamHeadersJson).size} episode=S$curSeason E$curEpisode",
        )
        buildViews()
        loadPosterFreeze()
        applyImmersive()
        startPlayback(pendingResumeMs)
        startTicker()

        // Always enabled: with the callback disabled, a system
        // back / edge-swipe gesture finished the activity with
        // NO log line at all (auto-close with no evidence,
        // 2026-12-21). Now every back path logs first.
        backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (overlayReady && panelOpen) {
                    evalJs("UI.back&&UI.back()")
                } else {
                    plog("system back")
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
        mpv2Surface = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        mpv2SurfaceReady = true
                        if (mpv2Active && holder.surface?.isValid == true) {
                            attachMpv2SurfaceAndLoad(holder.surface, width, height)
                        }
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (mpv2Active && mpv2SurfaceAttached && width > 0 && height > 0) {
                            mpv2Exec { it.setPropertyString("android-surface-size", "${width}x${height}") }
                            applyMpv2Aspect()
                        }
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        mpv2SurfaceReady = false
                        mpv2Exec { m ->
                            if (mpv2SurfaceAttached) {
                                mpv2SurfaceAttached = false
                                try {
                                    if (mpv2Active) m.setPropertyBoolean("pause", true)
                                    m.setPropertyString("vo", "null")
                                    m.setPropertyString("force-window", "no")
                                } finally {
                                    m.detachSurface()
                                }
                            }
                        }
                    }
                },
            )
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
            // Container resize on rotation: EXO surface has a
            // fixed layout box from the old orientation and would
            // stay portrait-sized in landscape without this.
            applyExoAspect()
            applyFreezeAspect()
        }
        videoContainer.addView(exoSurface)
        videoContainer.addView(mpv2Surface)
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

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?,
                ): Boolean {
                    // Overlay renderer marne par poori app band ho
                    // jati thi (auto-close). Video chalta rahe,
                    // overlay dobara bane.
                    plog("overlay render gone crashed=${detail?.didCrash()}")
                    overlayReady = false
                    handler.post {
                        if (destroyed) return@post
                        try {
                            (this@PlayerActivity.overlay.parent as? ViewGroup)?.removeView(this@PlayerActivity.overlay)
                            this@PlayerActivity.overlay.destroy()
                        } catch (_: Throwable) {}
                        buildOverlayAgain()
                    }
                    return true
                }
            }
        }

        // Freeze frame sits above the video but below the overlay WebView,
        // so the buffering ring and controls always draw over it.
        freezeView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            // Exact box is set by applyFreezeAspect(); the bitmap
            // must fill that box, never re-fit inside the screen.
            scaleType = ImageView.ScaleType.FIT_XY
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

    private fun buildOverlayAgain() {
        overlay = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = true
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            }
            addJavascriptInterface(DeckBridge(), "Deck")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return !(url?.startsWith("file:///android_asset/") ?: false)
                }
            }
        }
        root.addView(overlay)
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
        if (::mpv2Surface.isInitialized) {
            mpv2Surface.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        root.post {
            applyExoAspect()
            if (mpv2Active && mpv2Surface.width > 0 && mpv2Surface.height > 0) {
                val w = mpv2Surface.width
                val h = mpv2Surface.height
                mpv2Exec { it.setPropertyString("android-surface-size", "${w}x${h}") }
                applyMpv2Aspect()
            }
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


    // Player Logs (Settings > Player Logs): every engine event
    // with the tracked position/duration at that moment, so a
    // failure is evidence, not a guess. URLs go through
    // PlayerLogs.safeUrl; headers/tokens are never logged.
    private fun plog(engine: String, message: String) {
        PlayerLogs.log(
            engineDisplayName(engine),
            "$message posMs=$lastPositionMs durMs=$lastDurationMs",
        )
    }

    private fun plog(message: String) = plog(activeEngine, message)

    private fun captureCurrentPosition(): Long {
        if (isExoFamily(activeEngine)) {
            exoPlayer?.let { player ->
                // In STATE_ENDED Media3 reports currentPosition as
                // the full duration even when the stream was cut
                // mid-playback; capturing it made a mid-stream drop
                // look like a finished title and auto-closed the
                // player. Same rule as MPV END_FILE: trust only the
                // last tracked position, captured while playing.
                val state = player.playbackState
                if (state == Player.STATE_READY || state == Player.STATE_BUFFERING) {
                    if (player.currentPosition > 0L) lastPositionMs = player.currentPosition
                    if (player.duration > 0L) lastDurationMs = player.duration
                }
            }
        }
        // MPV/MPV2 position/duration come from observed properties;
        // no synchronous mpv call here, so this cannot race the
        // executors.
        return lastPositionMs
    }

    // EXO and EXN are both Media3 ExoPlayer; EXO uses Jellyfin's
    // FFmpeg audio decoder, EXN uses NextLib's FFmpeg renderers.
    private fun isExoFamily(engine: String): Boolean =
        engine == PlayerPrefs.ENGINE_EXO || engine == PlayerPrefs.ENGINE_EXN

    private fun engineDisplayName(engine: String): String = when (engine) {
        PlayerPrefs.ENGINE_EXO -> "EXO"
        PlayerPrefs.ENGINE_EXN -> "N-EXO"
        PlayerPrefs.ENGINE_MPV2 -> "N-MPV"
        else -> "MPV"
    }

    private fun firstFrameRendered(): Boolean = when {
        isExoFamily(activeEngine) -> exoFirstFrameRendered
        activeEngine == PlayerPrefs.ENGINE_MPV2 -> mpv2FirstFrameRendered
        else -> true
    }

    private fun resolveStartEngine(): String =
        if (autoEngineMode) PlayerPrefs.ENGINE_MPV else preferredEngine


    private var audioFocusRequest: AudioFocusRequest? = null

    // Other apps (YouTube etc.) must stop when StremBox plays
    // (KING 2026-12-22): request audio focus on every start.
    private fun requestAudioFocus() {
        // Ek hi request reuse (KING 2026-12-22): har start par
        // nayi request purani ko LOSS bhejti thi, listener pause
        // kar deta tha -- source change par auto play isiliye
        // nahi hota tha, sab player me.
        if (audioFocusRequest != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AndroidAudioAttributes.Builder()
                .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        handler.post { if (!userPaused) handleCommand("pause", 0.0) }
                    }
                }
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } catch (_: Throwable) {}
    }

    private fun abandonAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (_: Throwable) {}
        audioFocusRequest = null
    }

    private fun startPlayback(
        seekToMs: Long,
        engine: String = resolveStartEngine(),
    ) {
        if (destroyed) return
        requestAudioFocus()
        val safeSeek = if (lastDurationMs > 0L && seekToMs > lastDurationMs - 2000L) 0L else max(0L, seekToMs)
        // Same-engine restart (source switch, reconnect, retry):
        // keep the live instance and its surface and just load the
        // new stream, like normal players. Full teardown here
        // (surface detach + vo re-init, or a brand-new ExoPlayer
        // with fresh decoder init) was the visible jhatka and the
        // slow reconnect on every switch.
        val sameEngineLive = engine == activeEngine && when {
            engine == PlayerPrefs.ENGINE_MPV -> mpvActive && mpv != null
            engine == PlayerPrefs.ENGINE_MPV2 -> mpv2Active && mpv2 != null
            isExoFamily(engine) -> exoPlayer != null && exoEngineKind == engine &&
                exoHeadersJson == streamHeadersJson
            else -> false
        }
        if (!sameEngineLive) stopPlayback() else {
            playbackGeneration++
            captureFreezeNow()
            showFreezeFrame()
        }
        val gen = playbackGeneration
        // Seek bar must show the resume point we are connecting at, not
        // a stale position from the previous source (full bar + 00:00 bug).
        lastPositionMs = safeSeek
        // Preserve pause across engine/decoder/source switches and
        // reconnects, like normal players. A fresh title/episode sets
        // userPaused=false before calling this.
        isBuffering = true
        hasReportedStart = false
        chapters = emptyList()
        playbackStopped = false
        playbackStartedAtMs = System.currentTimeMillis()
        plog(
            engine,
            "start gen=$gen from=${engineDisplayName(activeEngine)} sameEngineLive=$sameEngineLive " +
                "seekMs=$safeSeek paused=$userPaused source=${PlayerLogs.safeUrl(streamUrl)}",
        )
        evalJs("UI.buffering(${!userPaused})")
        showFreezeFrame()
        activeEngine = engine
        when {
            isExoFamily(engine) -> startExo(safeSeek, gen, engine)
            engine == PlayerPrefs.ENGINE_MPV2 -> startMpv2(safeSeek, gen)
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
        mpvStartFileSeen = false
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

        val hadMpv2 = mpv2Active
        mpv2Active = false
        mpv2ActiveGen = -1
        mpv2FileLoaded = false
        mpv2StartFileSeen = false
        mpv2PendingUrl = ""
        mpv2PendingSeekMs = 0L
        mpv2StartTimeApplied = false
        mpv2HwdecCurrent = null
        if (hadMpv2) {
            mpv2Exec { m ->
                m.command(arrayOf("stop"))
                if (mpv2SurfaceAttached) {
                    mpv2SurfaceAttached = false
                    try {
                        m.setPropertyString("vo", "null")
                        m.setPropertyString("force-window", "no")
                    } finally {
                        m.detachSurface()
                    }
                }
            }
        }
        if (::mpv2Surface.isInitialized) mpv2Surface.visibility = View.GONE
        mpv2AudioTracks = emptyList()
        mpv2SubTracks = emptyList()

        try { exoLoudnessEnhancer?.release() } catch (_: Throwable) {}
        exoLoudnessEnhancer = null
        exoLoudnessSession = 0
        val exo = exoPlayer
        exoPlayer = null
        exoGen = -1
        exoEngineKind = ""
        exoSurroundBoost = false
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
        // Source change ke turant baad purana end/error signal
        // nayi link ka fail lagta tha, toast aata tha phir wahi
        // chal padta tha (KING 2026-12-22). MPV/N-MPV me ye
        // START_FILE se pakka pehchana jata hai (END_FILE wahi
        // rukta hai); EXO/N-EXO me aisi pehchan nahi, wahan
        // shuru ke 3s ka end 3s rok kar phir judge karo.
        if (failed && System.currentTimeMillis() - playbackStartedAtMs < 5_000L) {
            val posAtFail = lastPositionMs
            handler.postDelayed({
                if (!destroyed && gen == playbackGeneration &&
                    lastPositionMs <= posAtFail + 1_000L
                ) {
                    handleStreamEnd(engine, gen, eofReached, failed)
                } else {
                    plog(engine, "stale fail ignored, playback moving")
                }
            }, 5_000L)
            return
        }
        // Do NOT capture position here: at END_FILE mpv reports time-pos as
        // the full duration even when the stream died mid-playback, which
        // made a mid-stream drop look like a finished title and closed the
        // player to home with no toast. Trust only the last tracked
        // position and the eof-reached flag. An end event in the first
        // seconds after a switch/seek is a stale position/duration
        // mismatch, not a finished title; a real end needs real play time.
        // Real end only when the TRACKED position (never a position
        // captured at the end event, which every engine reports as
        // the full duration) actually played into the last seconds
        // of a known duration. A position past the duration means
        // the duration itself is wrong (bad metadata / seek past an
        // estimated duration), not a finished title.
        plog(
            engine,
            "stream-end event failed=$failed eof=$eofReached started=$hasReportedStart " +
                "playMs=${System.currentTimeMillis() - playbackStartedAtMs} retry=$mpvRetryCount " +
                "failedEngines=${failedEngines.joinToString(",") { engineDisplayName(it) }}",
        )
        // Auto-exit guard (KING 2026-12-22): band sirf tab jab
        // position sach me aakhiri 2 second me ho. Galat chhoti
        // duration / adhoori stream ka EOF band nahi karega,
        // reconnect/fallback chalega.
        val realEnd = !failed && eofReached && hasReportedStart && lastDurationMs > 60_000L &&
            System.currentTimeMillis() - playbackStartedAtMs > 60_000L &&
            lastPositionMs >= lastDurationMs - 2_000L &&
            lastPositionMs <= lastDurationMs + 5_000L
        // Reconnect/fallback resume point: never at/past the known
        // duration, where startPlayback would restart from 0.
        val resumeMs = if (lastDurationMs > 60_000L &&
            lastPositionMs > lastDurationMs - 10_000L
        ) {
            max(0L, lastDurationMs - 30_000L)
        } else {
            lastPositionMs
        }
        if (realEnd) {
            plog(engine, "decision: REAL END, closing player")
            saveProgressAndFinish()
        } else if (!hasReportedStart && lastDurationMs > 60_000L &&
            lastPositionMs >= lastDurationMs - 30_000L && lastPositionMs > 60_000L
        ) {
            // Saved resume is past this cut's end: start from 0 instead
            // of reconnect-looping at a position that cannot play.
            plog(engine, "decision: resume past end, restart from 0")
            evalJs("window._showToast&&window._showToast('Starting from beginning')")
            startPlayback(0L, engine)
        } else if (!hasReportedStart && tryAutoFallback(engine, resumeMs, gen)) {
            // Never got a frame (error or premature end): hand over
            // to the other engine at once instead of five
            // same-engine reconnects first.
        } else if (eofReached && !failed && lastPrematureEndPosMs >= 0L &&
            kotlin.math.abs(lastPositionMs - lastPrematureEndPosMs) < 5_000L &&
            tryAutoFallback(engine, resumeMs, gen)
        ) {
            // Premature end again at the same spot (truncated
            // stream / wrong duration on this engine): the next
            // engine gets the same position instead of this one
            // reconnect-looping or auto-closing.
        } else if (!hasReportedStart && tryNextSource(resumeMs, gen)) {
            // Every engine failed before the first frame: this
            // source is dead (landing page / expired / not
            // media). Move to the next untried source at the
            // same position instead of reconnecting the dead
            // one five times.
        } else if (hasReportedStart && mpvRetryCount < 5) {
            // Stream dropped mid-playback: reload the same engine/file at
            // the same position instead of stopping.
            if (eofReached && !failed) lastPrematureEndPosMs = lastPositionMs
            plog(engine, "decision: RECONNECT attempt=${mpvRetryCount + 1} resumeMs=$resumeMs delayMs=${400L * (mpvRetryCount + 1)}")
            mpvRetryCount++
            mpvRetryAtPosMs = resumeMs
            isBuffering = true
            evalJs("UI.buffering(${!userPaused})")
            showFreezeFrame()
            evalJs("window._showToast&&window._showToast('Reconnecting…')")
            val resume = resumeMs
            handler.postDelayed({
                if (!destroyed && gen == playbackGeneration) startPlayback(resume, engine)
            }, 400L * mpvRetryCount)
        } else if (!tryAutoFallback(engine, resumeMs, gen) &&
            !tryNextSource(resumeMs, gen)
        ) {
            plog(
                engine,
                if (hasReportedStart) {
                    "decision: ALL ENGINES FAILED, player stopped (not closed)"
                } else {
                    "decision: ALL SOURCES FAILED, player stopped (not closed)"
                },
            )
            playbackStopped = true
            isBuffering = false
            evalJs("UI.buffering(false)")
            // Never black: last frame/poster stays behind toast.
            showFreezeFrame()
            val why = when (engine) {
                PlayerPrefs.ENGINE_MPV ->
                    mpvLastErrorLog?.replace("'", "")?.take(90)?.let { ": $it" } ?: ""
                PlayerPrefs.ENGINE_MPV2 ->
                    mpv2LastErrorLog?.replace("'", "")?.take(90)?.let { ": $it" } ?: ""
                else ->
                ""
            }
            evalJs(
                if (hasReportedStart) {
                    "window._showToast&&window._showToast('${engineDisplayName(engine)} stopped$why — try another Source')"
                } else {
                    "window._showToast&&window._showToast('All sources failed — try another Source')"
                },
            )
        }
    }


    private fun tryAutoFallback(engine: String, resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != playbackGeneration) return false
        if (!PlayerPrefs.getPlayerFallback(this)) {
            plog(engine, "fallback off: player stays, source only")
            return false
        }
        // Auto is MPV first. A manual pick sticks across source/episode
        // changes, but a failed engine still hands over at the same
        // position instead of leaving a dead player.
        val candidates = when (engine) {
            // Order (KING 2026-12-21): MPV, N-MPV, EXO, N-EXO --
            // both EXO last.
            PlayerPrefs.ENGINE_MPV -> listOf(
                PlayerPrefs.ENGINE_MPV2, PlayerPrefs.ENGINE_EXO, PlayerPrefs.ENGINE_EXN,
            )
            PlayerPrefs.ENGINE_MPV2 -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_EXO, PlayerPrefs.ENGINE_EXN,
            )
            PlayerPrefs.ENGINE_EXO -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_MPV2, PlayerPrefs.ENGINE_EXN,
            )
            else -> listOf(
                PlayerPrefs.ENGINE_MPV, PlayerPrefs.ENGINE_MPV2, PlayerPrefs.ENGINE_EXO,
            )
        }
        val next = candidates.firstOrNull { it !in failedEngines }
        if (next == null) {
            // Every engine failed at the same resume point: the
            // position itself is the problem, not the engines.
            // Restart once from the beginning instead of leaving
            // a dead player.
            // Dead-format source (landing page / not media):
            // restarting from 0 just repeats the whole engine
            // cycle on the same dead source (log 2026-12-21:
            // hubcloud failed 8 times before next source).
            val deadFormat = listOf(
                mpvLastErrorLog ?: "", mpv2LastErrorLog ?: "", lastExoErrorText,
            ).any {
                it.contains("unrecognized", true) ||
                    it.contains("could read the stream", true) ||
                    it.contains("Failed to recognize", true)
            }
            if (resumeMs > 3_000L && !triedZeroRestart && !deadFormat) {
                plog(engine, "fallback: every engine failed at resumeMs=$resumeMs, restart from 0 on MPV")
                triedZeroRestart = true
                failedEngines.clear()
                mpvRetryCount = 0
                evalJs("window._showToast&&window._showToast('Starting from beginning')")
                startPlayback(0L, PlayerPrefs.ENGINE_MPV)
                return true
            }
            return false
        }
        plog(engine, "fallback: ${engineDisplayName(engine)} -> ${engineDisplayName(next)} resumeMs=$resumeMs")
        saveCurrentProgress(capture = false)
        failedEngines.add(engine)
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        evalJs(
            "window._showToast&&window._showToast('${engineDisplayName(engine)} failed — switching to ${engineDisplayName(next)}')",
        )
        startPlayback(resumeMs, next)
        return true
    }

    // File-host landing pages (hubcloud /drive/<id>, Google
    // Drive /file/<id>) are HTML, not media. The JS side keeps
    // them out of the direct source list; this is the same
    // guard for episode-fetched sources and auto-next-source.
    private fun isLandingPageUrl(raw: String): Boolean {
        return try {
            val uri = Uri.parse(raw.trim())
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
            if (path.endsWith(".m3u8") || path.endsWith(".mpd") ||
                path.endsWith(".mp4") || path.endsWith(".mkv") ||
                path.endsWith(".webm") || path.endsWith(".avi") ||
                path.endsWith(".mov") || path.endsWith(".ts") ||
                path.endsWith(".m4v")
            ) {
                false
            } else if (host == "hubcloud.mov" || host.endsWith(".hubcloud.mov") ||
                host.startsWith("hubcloud.")
            ) {
                // Any non-media hubcloud URL is a landing page
                // (log 2026-12-21: non-/drive/ hubcloud source
                // failed on all four engines).
                true
            } else {
                host == "drive.google.com"
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryNextSource(resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != playbackGeneration) return false
        val nextRow = try {
            val arr = JSONArray(sourcesJson)
            (0 until arr.length())
                .mapNotNull { arr.optJSONArray(it) }
                .firstOrNull { row ->
                    val url = row.optString(2).trim()
                    url.isNotBlank() && url !in triedSourceUrls &&
                        (url.startsWith("http://") || url.startsWith("https://") ||
                            url.startsWith("rtsp://")) &&
                        !isLandingPageUrl(url)
                }
        } catch (_: Throwable) {
            null
        } ?: return false
        val nextUrl = nextRow.optString(2).trim()
        val label = nextRow.optString(0).take(60)
        plog(
            "decision: source failed on all engines, next source " +
                "label=$label source=${PlayerLogs.safeUrl(nextUrl)} resumeMs=$resumeMs",
        )
        triedSourceUrls.add(streamUrl)
        triedSourceUrls.add(nextUrl)
        streamUrl = nextUrl
        streamHeadersJson = nextRow.optJSONObject(4)?.toString().orEmpty()
        markActiveSourceInJson(nextUrl)
        failedEngines.clear()
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        lastPrematureEndPosMs = -1L
        triedZeroRestart = false
        lastDurationMs = 0L
        evalJs(
            "window._showToast&&window._showToast('Source failed — trying next source')",
        )
        // Manual engine pick sticks across the source change;
        // Auto restarts on MPV first, like a fresh source.
        // Fallback off: the current player stays, source only.
        startPlayback(
            resumeMs,
            if (PlayerPrefs.getPlayerFallback(this)) resolveStartEngine() else activeEngine,
        )
        return true
    }

    private fun tryCodecFallback(resumeMs: Long, gen: Int): Boolean {
        if (destroyed || gen != playbackGeneration) return false
        if (!PlayerPrefs.getPlayerFallback(this)) return false
        val from = activeEngine
        val candidates = listOf(
            PlayerPrefs.ENGINE_MPV,
            PlayerPrefs.ENGINE_MPV2,
            PlayerPrefs.ENGINE_EXO,
            PlayerPrefs.ENGINE_EXN,
        ).filter { it != from && it !in failedEngines }
        val next = candidates.firstOrNull() ?: return false
        plog(from, "codec fallback: ${engineDisplayName(from)} -> ${engineDisplayName(next)} resumeMs=$resumeMs")
        failedEngines.add(from)
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        evalJs(
            "window._showToast&&window._showToast('${engineDisplayName(from)} cannot decode this — switching to ${engineDisplayName(next)}')",
        )
        startPlayback(resumeMs, next)
        return true
    }

    // Surround codecs (AC3/EAC3/DTS/TrueHD, 5.1/7.1) are mastered
    // quiet: dialogue sits near -27 dBFS (dialnorm) and the stereo
    // downmix on a phone drops the centre channel further, so the
    // same system volume sounds far slower than a stereo AAC track.
    // Normal players compensate with downmix gain; do the same.
    // Surround gets the big boost, stereo movie tracks are also
    // mastered quiet next to MPV, so they get a light boost too.
    private fun isSurroundAudio(codec: String, channels: Int): Boolean {
        if (channels > 2) return true
        val c = codec.lowercase(Locale.ROOT)
        return "ac3" in c || "eac3" in c || "dts" in c ||
            "truehd" in c || "mlp" in c
    }

    private fun applyExoCodecGain(player: ExoPlayer, boost: Boolean) {
        try {
            val session = player.audioSessionId
            if (session == 0) return
            if (exoLoudnessEnhancer == null || exoLoudnessSession != session) {
                try { exoLoudnessEnhancer?.release() } catch (_: Throwable) {}
                exoLoudnessEnhancer = LoudnessEnhancer(session)
                exoLoudnessSession = session
            }
            // LoudnessEnhancer compresses samples pushed past
            // the platform range instead of hard-clipping them,
            // so dialogue can come up without loud scenes
            // phatne. Surround downmix +8 dB (dialogue sits
            // near -27 dBFS), stereo/mono +3 dB light enhance.
            exoLoudnessEnhancer?.setTargetGain(if (boost) 1200 else 700)
            exoLoudnessEnhancer?.enabled = true
        } catch (_: Throwable) {
            // Effect unavailable on this device: playback continues
            // at unity gain, never a failure.
        }
    }

    private fun applyLivePreferences() {
        if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
            if (!mpv2Active) return
            val speed = currentSpeed.toDouble()
            val isMuted = muted
            val boost = mpv2SurroundBoost
            mpv2Exec { m ->
                m.setPropertyDouble("speed", speed)
                m.setPropertyDouble("volume", if (boost) 170.0 else 130.0)
                m.setPropertyBoolean("mute", isMuted)
                m.setPropertyBoolean("pause", userPaused)
            }
            applyMpv2Aspect()
            return
        }
        if (isExoFamily(activeEngine)) {
            exoPlayer?.let { player ->
                player.setPlaybackSpeed(currentSpeed)
                player.volume = if (muted) 0f else 1f
                // Re-apply codec gain here too: onTracksChanged
                // can fire before the audio session exists
                // (session 0), and then the surround boost was
                // silently never applied for the whole file.
                applyExoCodecGain(player, exoSurroundBoost)
                player.playWhenReady = !userPaused
            }
            applyExoAspect()
            return
        }
        if (!mpvActive) return
        val speed = currentSpeed.toDouble()
        val isMuted = muted
        val boost = mpvSurroundBoost
        mpvExec { m ->
            m.setPropertyDouble("speed", speed)
            m.setPropertyDouble("volume", if (boost) 170.0 else 130.0)
            m.setPropertyBoolean("mute", isMuted)
            // File load hote hi pause state pakki (KING 2026-12-22
            // manual source change par play nahi hota tha).
            m.setPropertyBoolean("pause", userPaused)
        }
        applyMpvAspect()
    }


    private fun onPlaybackReadyCommon(gen: Int) {
        if (destroyed || gen != playbackGeneration) return
        hasReportedStart = true
        // A playing engine proves the chain again: old failures
        // must not exhaust a later fallback.
        failedEngines.clear()
        triedZeroRestart = false
        // Only a source that actually started becomes the
        // remembered last link; a dead source that auto-skipped
        // to the next one must not be re-picked next time.
        PlayerPrefs.saveLastLink(this, streamKey, streamUrl, activeSourceLabel())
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
        // Nuvio MpvSurfaceView.initialize order: config/cache dirs,
        // vo, initOptions, force-window no, idle yes, observe.
        m.setConfigDir(filesDir.path)
        m.setCacheDir(cacheDir.path)
        m.setOptionString("vo", "gpu-next")
        // Nuvio initOptions, in its order.
        m.command("apply-profile", "fast")
        // Nuvio hwdec rule: hardware decoding on = "auto" (libmpv
        // picks mediacodec/mediacodec-copy itself, SW fallback
        // included). No manual switch; label follows hwdec-current.
        m.setOptionString("hwdec", if (PlayerPrefs.getHwDecodeMpv(this)) "auto" else "no")
        // Seeking like normal players (KING 2026-12-21): land on
        // the exact target, not the keyframe before it. Frame
        // drop stays default so catch-up frames are skipped,
        // not shown in slow motion.
        m.setOptionString("hr-seek", "yes")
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
        // rtsp/udp included: without them an RTSP stream could
        // never open in this engine at all.
        m.setOptionString("demuxer-lavf-o", "protocol_whitelist=[file,crypto,data,http,https,tcp,tls,rtsp,udp]")
        // Slow mobile data: FFmpeg HTTP layer reconnects itself on a
        // dropped connection (streamed + delay cap) instead of ending
        // the file; no rw_timeout, loading has no time limit.
        m.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
        // Forward cap raised 64 -> 96 MiB so a burst of signal banks
        // more ahead-buffer to ride out slow patches. Back stays
        // 32 MiB (about 10 seconds, KING's order).
        // KING 2026-12-21: MPV family keeps 30s ahead cache.
        // cache-secs is the target; byte cap raised so a high
        // bitrate file can actually hold 30s. No cache-pause:
        // play does not wait for the full bank.
        m.setOptionString("cache", "yes")
        m.setOptionString("cache-secs", "30")
        m.setOptionString("demuxer-readahead-secs", "30")
        m.setOptionString("demuxer-max-bytes", "192MiB")
        m.setOptionString("demuxer-max-back-bytes", "32MiB")
        m.setOptionString("user-agent", NUVIO_UA)
        // Remaining Nuvio initOptions.
        m.setOptionString("vd-lavc-film-grain", "cpu")
        // KING 2026-12-21: zoom (Fill/panscan) must not move
        // subtitle position -- force screen margins.
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "yes")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        m.setOptionString("sub-ass-override", "no")
        // Subtitles OFF by default: never auto-select a track.
        // A panel pick sets sid explicitly after load.
        m.setOptionString("sid", "no")
        m.setOptionString("sub-auto", "no")
        m.setOptionString("volume-max", "200")
        // Codec volume: decoder-side downmix (AC3/AAC/DTS remix in
        // libavcodec) applies dialnorm-style attenuation, and
        // normalize-downmix would pull the level down further.
        // Keep the native layout and let mpv downmix without
        // normalization; surround gain is added in
        // applyLivePreferences once the track is known.
        m.setOptionString("ad-lavc-downmix", "no")
        m.setOptionString("audio-normalize-downmix", "no")
        m.setOptionString("volume", "100")
        m.setPropertyBoolean("keep-open", true)
        m.setPropertyBoolean("input-default-bindings", true)
        m.setPropertyBoolean("audio-fallback-to-null", true)
        m.setOptionString("force-window", "no")
        // Keep libmpv alive after an end-file error so reconnect
        // retries can loadfile again on the same instance.
        m.setOptionString("idle", "yes")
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
            "dwidth" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "dheight" to MPV.mpvFormat.MPV_FORMAT_INT64,
            "video-params/rotate" to MPV.mpvFormat.MPV_FORMAT_INT64,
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
            PlayerLogs.log("MPV", "libmpv warn [${prefix.trim()}] $body")
            android.util.Log.w("StremBoxMPV", "mpv_log level=$level prefix=$prefix $body")
        }
    }

    private val mpvObserver = object : MPV.EventObserver {
        override fun eventProperty(property: String) {}
        override fun eventProperty(property: String, value: Long) {
            if (property == "cache-buffering-state") {
                // Buffer bank full: drop the ring at once instead
                // of waiting for paused-for-cache to flip, which
                // can lag and leave loading spinning over playing
                // video.
                if (value >= 100L && isBuffering && !userPaused) {
                    plog(PlayerPrefs.ENGINE_MPV, "cache full, ring off")
                    isBuffering = false
                    handler.post {
                        if (!destroyed && mpvActiveGen == playbackGeneration) {
                            evalJs("UI.buffering(false)")
                            hideFreezeFrame()
                        }
                    }
                }
                return
            }
            when (property) {
                "dwidth" -> mpvDisplayW = value.toInt()
                "dheight" -> mpvDisplayH = value.toInt()
                "video-params/rotate" -> mpvVideoRotation = value.toInt()
                else -> return
            }
            if (mpvDisplayW > 0 && mpvDisplayH > 0) {
                lastKnownVideoRatio =
                    mpvDisplayW.toFloat() / mpvDisplayH.toFloat()
            }
            handler.post { applyFreezeAspect() }
        }
        override fun eventProperty(property: String, value: String) {
            if (property == "video-codec" || property == "audio-codec" || property == "hwdec-current") {
                PlayerLogs.log("MPV", "$property=$value")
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
                    mpvStartFileSeen = true
                    plog(PlayerPrefs.ENGINE_MPV, "START_FILE (connecting)")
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
                    plog(PlayerPrefs.ENGINE_MPV, "FILE_LOADED")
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
                        val durSec = m.getPropertyDouble("duration") ?: 0.0
                        if (durSec > 0.0) lastDurationMs = (durSec * 1000.0).toLong()
                        chapters = try {
                            val n = m.getPropertyInt("chapter-list/count") ?: 0
                            (0 until n).mapNotNull { i ->
                                val t = m.getPropertyString("chapter-list/$i/title") ?: return@mapNotNull null
                                val at = m.getPropertyDouble("chapter-list/$i/time") ?: return@mapNotNull null
                                t to at
                            }
                        } catch (_: Throwable) { emptyList() }
                        var tracks = readMpvTracksLocked(m)
                        mpvSurroundBoost = mpvSurroundBoostLocked(m)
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
                            plog(
                                PlayerPrefs.ENGINE_MPV,
                                "tracks audio=${tracks.first.size} subs=${tracks.second.size} " +
                                    "surroundBoost=$mpvSurroundBoost subChoice=${subChoiceLabel ?: "off"}",
                            )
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
                    plog(PlayerPrefs.ENGINE_MPV, "PLAYBACK_RESTART (first frame / seek landed)")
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
                        val durSec2 = m.getPropertyDouble("duration") ?: 0.0
                        if (durSec2 > 0.0) lastDurationMs = (durSec2 * 1000.0).toLong()
                        val tracks = readMpvTracksLocked(m)
                        mpvSurroundBoost = mpvSurroundBoostLocked(m)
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
                    plog(PlayerPrefs.ENGINE_MPV, "END_FILE reason=$endReason fileError=${fileError ?: "-"} lastLog=${mpvLastErrorLog ?: "-"}")
                    android.util.Log.w("StremBoxMPV", "END_FILE reason=$endReason fileError=$fileError log=$mpvLastErrorLog")
                    // Reason "stop" is our own stop/loadfile-replace
                    // (source/engine switch, reconnect): not an end,
                    // not a failure -- never reconnect on it.
                    if (endReason.equals("stop", ignoreCase = true)) return
                    val failed = endReason.equals("error", ignoreCase = true)
                    if (!mpvStartFileSeen) {
                        // Nayi file ka START_FILE abhi aaya hi nahi:
                        // ye end purani file ka hai, nayi link ko
                        // fail mat bolo (KING 2026-12-22 "source
                        // failed bta deta fir vhi chalne lgta").
                        // START_FILE 10s me bhi na aaye to asal
                        // fail maan kar tab judge karo.
                        plog(PlayerPrefs.ENGINE_MPV, "END_FILE before START_FILE: stale, holding")
                        handler.postDelayed({
                            if (!destroyed && gen == playbackGeneration &&
                                mpvActive && !mpvStartFileSeen &&
                                !hasReportedStart && !playbackStopped
                            ) {
                                handleStreamEnd(PlayerPrefs.ENGINE_MPV, gen, eofReached = false, failed = true)
                            }
                        }, 10_000L)
                        return
                    }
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
                    plog(PlayerPrefs.ENGINE_MPV, "seek landed")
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
                    plog(PlayerPrefs.ENGINE_MPV, "buffering=${value} cacheMs=$mpvCacheTimeMs")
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
        m.setPropertyString("user-agent", ua ?: NUVIO_UA)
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
                            m.setPropertyString("hwdec", if (PlayerPrefs.getHwDecodeMpv(this)) "auto" else "no")
                            m.setPropertyBoolean("pause", userPaused)
                            m.setPropertyBoolean("mute", muted)
                            m.setPropertyString("aid", "auto")
                            // Start every load with subtitles off;
                            // FILE_LOADED re-applies a panel pick.
                            m.setPropertyString("sid", "no")
                            // Jump straight to resume position via HTTP range
                            // request instead of downloading from 0:00.
                            val startSec = if (mpvPendingSeekMs > 2000L) mpvPendingSeekMs / 1000.0 else 0.0
                            plog(PlayerPrefs.ENGINE_MPV, "loadfile source=${PlayerLogs.safeUrl(u)} startSec=$startSec hwdec=auto subs=off")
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
                    plog(PlayerPrefs.ENGINE_MPV, "init/play FAILED ${t.javaClass.simpleName}: ${t.message}")
                    android.util.Log.e("StremBoxMPV", "LibMPV init/play failed", t)
                    val reason = (t.message ?: t.javaClass.simpleName).replace("'", "").take(48)
                    handler.post {
                        if (destroyed || gen != playbackGeneration) return@post
                        if (!tryAutoFallback(PlayerPrefs.ENGINE_MPV, lastPositionMs, gen)) {
                            evalJs("window._showToast&&window._showToast('MPV: $reason')")
                            isBuffering = false
                            playbackStopped = true
                            evalJs("UI.buffering(false)")
                            showFreezeFrame()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startMpv(seekToMs: Long, gen: Int) {
        mpv2Surface.visibility = View.GONE
        exoSurface.visibility = View.GONE
        exoSubtitleView.visibility = View.GONE
        mpvSurface.visibility = View.VISIBLE

        mpvPaused = false
        mpvFileLoaded = false
        mpvStartFileSeen = false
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

    // EXO/N-EXO colour (KING 2026-12-21: HDR/SDR enhance me
    // reddish tone, beautiful colour chahiye, dark nahi):
    // COLOR_MODE_WIDE_COLOR_GAMUT pushed the panel into its
    // vivid wide-gamut mapping, stretching BT.709 reds past
    // natural (skin/reddish oversaturation). SDR now uses
    // COLOR_MODE_DEFAULT: accurate BT.709/sRGB mapping, natural
    // skin and reds, no brightness loss. HDR content keeps
    // COLOR_MODE_HDR so BT.2020/PQ or HLG tone mapping stays
    // correct and bright instead of flattening to SDR.
    // MPV/MPV2 colour paths are untouched.
    private fun applyWindowColorMode(hdr: Boolean) {
        // KING 2026-12-21: colour enhance switch must be so
        // fast it is not noticed, in every situation (start,
        // source/episode/engine switch, reconnect). Only touch
        // the window when the mode actually changes -- resetting
        // to SDR at every start then flipping to HDR on tracks
        // was the visible flash.
        if (exoHdrMode == hdr) return
        exoHdrMode = hdr
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = if (hdr) {
                ActivityInfo.COLOR_MODE_HDR
            } else {
                ActivityInfo.COLOR_MODE_DEFAULT
            }
        }
    }

    private fun startExo(seekToMs: Long, gen: Int, engine: String) {
        // Same EXO-family engine already live (source switch /
        // reconnect): reuse the player, its decoders and listeners
        // and only swap the media item, like normal players.
        // A fresh ExoPlayer per switch re-inits decoders and is
        // the slow, flashing transition. Listeners read exoGen /
        // activeEngine, so they stay correct across reuse.
        // HW switch is baked into the codec selector at build
        // time: reusing a player built with the other setting
        // kept HW on after switching off (black screen,
        // KING 2026-12-21). Rebuild when it changed.
        // KING 2026-12-21: EXO stays away from SW -- always HW.
        // The switch applies to N-EXO only.
        val hwOnNow = engine != PlayerPrefs.ENGINE_EXO &&
            PlayerPrefs.getHwDecodeExo(this) || engine == PlayerPrefs.ENGINE_EXO
        val reusePlayer = exoPlayer?.takeIf {
            exoEngineKind == engine && exoHeadersJson == streamHeadersJson &&
                exoBuiltHwOn == hwOnNow
        }
        if (reusePlayer == null && exoPlayer != null) {
            try { exoPlayer?.release() } catch (_: Throwable) {}
            exoPlayer = null
        }
        exoBuiltHwOn = hwOnNow
        exoGen = gen
        exoEngineKind = engine
        exoHeadersJson = streamHeadersJson
        exoPendingResumeMs = seekToMs
        exoResumeRetried = false
        mpv2Surface.visibility = View.GONE
        exoSurface.visibility = View.VISIBLE
        // Keep the current colour mode; onTracksChanged switches
        // only when the selected track itself differs. No SDR
        // reset flash at start/switch/reconnect.
        mpvSurface.visibility = View.GONE
        exoSubtitleView.setCues(emptyList())
        exoSubtitleView.visibility = View.VISIBLE
        exoFirstFrameRendered = false
        exoVideoRotation = 0
        exoDecoderMode = if (hwOnNow) "HW" else "SW" // label follows actual decoder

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
        plog(engine, "exo start reuse=${reusePlayer != null} mime=${mime ?: "progressive"} seekMs=$seekToMs source=${PlayerLogs.safeUrl(streamUrl)}")
        if (reusePlayer != null) {
            reusePlayer.setVideoSurfaceView(exoSurface)
            reusePlayer.setPlaybackSpeed(currentSpeed)
            reusePlayer.volume = if (muted) 0f else 1f
            if (seekToMs > 1000L) reusePlayer.setMediaItem(item, seekToMs)
            else reusePlayer.setMediaItem(item)
            reusePlayer.prepare()
            reusePlayer.playWhenReady = !userPaused
            return
        }

        val loadControl = DefaultLoadControl.Builder()
            // Player Logs evidence (2026-12-21, N-EXO, 4K HEVC
            // pixeldrain): download ran at roughly 0.4x the file
            // bitrate, and resuming after rebuffer on a 1.5s bank
            // guaranteed the ring every 2-7 seconds -- bufferedMs
            // was only 0.5-2.5s ahead of posMs at every BUFFERING.
            // No setting creates bandwidth when the server/net is
            // slower than the file, but a normal VOD player waits
            // for a real bank before resuming, so the ring comes
            // rarely instead of constantly: resume after rebuffer
            // only on a real bank, and let the bank grow to 180s
            // whenever a speed burst allows (byte cap raised from
            // the 144MB muxed default, which stopped a 4K bank at
            // ~45s, to 192MB). Back buffer 30s in RAM; older
            // seek-back hits the disk cache.
            // Start bank 2.5s (Media3 default): 1s went READY
            // then BUFFERING 1.3s later (Bad Day log), while 4s
            // held Kapil Show's first frame behind the ring for
            // 3.6s after it rendered and made seek wait ~6s.
            // Rebuffer bank 6s: real bank, shorter ring than 8s.
            .setBufferDurationsMs(60_000, 60_000, 2_500, 6_000) // KING: EXO bank 1 minute ahead
            .setTargetBufferBytes(192 * 1024 * 1024)
            .setBackBuffer(30_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        // HLS/DASH on slow data: start from a low bandwidth estimate
        // so the first segments are a quality the net can feed, then
        // adapt up/down freely (mixed-mime + non-seamless switches
        // allowed, never forced to the highest bitrate). The meter
        // is shared for the session, so the measured estimate
        // survives engine/source switches instead of resetting to
        // the 600 kbps guess on every fresh player.
        val bandwidthMeter = exoBandwidthMeter ?: DefaultBandwidthMeter.Builder(this)
            .setInitialBitrateEstimate(600_000L)
            .build()
            .also { exoBandwidthMeter = it }
        val hdrs = parseStreamHeaders(streamHeadersJson)
        val ua = hdrs.entries.firstOrNull { it.key.equals("user-agent", true) }?.value
            ?: DEFAULT_UA
        val extraHdrs = hdrs.filterKeys { !it.equals("user-agent", true) }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(60_000)
            .setUserAgent(ua)
            // Without the transfer listener the meter never sees
            // progressive-file transfers: log netKbps sat at a
            // stale 271 while the bank was filling faster than
            // realtime. Wire it so netKbps is measured, not guessed.
            .setTransferListener(bandwidthMeter)
        if (extraHdrs.isNotEmpty()) httpFactory.setDefaultRequestProperties(extraHdrs)
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)
        // Streamed ranges go through the shared disk cache, so
        // seek-back / reconnect / EXO<->N-EXO switch hit already
        // downloaded bytes. Cache errors are ignored (bypass to
        // network), never a playback failure.
        val cache = sharedExoCache(applicationContext)
        val dataSourceFactory: androidx.media3.datasource.DataSource.Factory =
            if (cache != null) {
                CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            } else {
                upstreamFactory
            }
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
        val hwDecodeOn = hwOnNow
        val codecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            when {
                // Hardware decoding OFF in Settings: no MediaCodec
                // video decoder, FFmpeg software renderer plays.
                !hwDecodeOn && mimeType.startsWith("video/") -> emptyList()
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

        // Cap adaptive renditions at the physical display size:
        // without a PlayerView nothing told the selector the
        // viewport, so HLS/DASH could pull a 4K rendition onto a
        // 1080p phone and rebuffer for pixels nobody can see.
        // Direct MKV/MP4 files are unaffected (single rendition).
        val metrics = resources.displayMetrics
        val viewportW = max(metrics.widthPixels, metrics.heightPixels)
        val viewportH = min(metrics.widthPixels, metrics.heightPixels)
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                // Subtitles OFF by default: text track type starts
                // disabled on every start; onTracksChanged enables
                // only the user's panel pick, never an auto track.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setForceHighestSupportedBitrate(false)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowVideoNonSeamlessAdaptiveness(true)
                .setViewportSize(viewportW, viewportH, true)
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
        // Default seek parameters like normal players: EXACT
        // made MKV-without-cues seeks scan and hang on the ring.
        player.setSeekParameters(SeekParameters.DEFAULT)
        // Movie content type, like normal players: OEM audio
        // tuning keys off this; DEFAULT is content-type unknown.
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true,
        )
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
                if (destroyed || exoGen != playbackGeneration) return
                val name = decoderName.lowercase(Locale.ROOT)
                exoDecoderMode = if (
                    "ffmpeg" in name || "software" in name ||
                    name.startsWith("omx.google") || name.startsWith("c2.android")
                ) {
                    "SW"
                } else {
                    "HW"
                }
                PlayerLogs.log(engineDisplayName(activeEngine), "video decoder=$decoderName mode=$exoDecoderMode")
                sendState()
            }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (destroyed || exoGen != playbackGeneration) return
                if (playbackState != lastExoStateLogged) {
                    lastExoStateLogged = playbackState
                    plog(
                        activeEngine,
                        "state=" + when (playbackState) {
                            Player.STATE_BUFFERING -> "BUFFERING"
                            Player.STATE_READY -> "READY"
                            Player.STATE_ENDED -> "ENDED"
                            Player.STATE_IDLE -> "IDLE"
                            else -> playbackState.toString()
                        } + " bufferedMs=${player.bufferedPosition}" +
                            " aheadMs=${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)}" +
                            " netKbps=${(exoBandwidthMeter?.bitrateEstimate ?: 0L) / 1000L}",
                    )
                }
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
                        // Resume verify: if the extractor ignored
                        // the start position and is playing from
                        // near 0, seek once to the real resume.
                        val pending = exoPendingResumeMs
                        if (pending > 15_000L &&
                            player.currentPosition < pending - 15_000L
                        ) {
                            if (!exoResumeRetried) {
                                exoResumeRetried = true
                                plog(
                                    activeEngine,
                                    "resume verify: at ${player.currentPosition} " +
                                        "expected $pending, seeking",
                                )
                                player.seekTo(pending)
                            } else {
                                plog(
                                    activeEngine,
                                    "resume verify failed: at ${player.currentPosition} " +
                                        "expected $pending",
                                )
                                exoPendingResumeMs = 0L
                            }
                        } else if (pending > 0L) {
                            exoPendingResumeMs = 0L
                        }
                        refreshExoTracks()
                        // No frame on the surface yet; hiding the
                        // poster/freeze here flashes black.
                        if (exoFirstFrameRendered) hideFreezeFrame()
                        onPlaybackReadyCommon(exoGen)
                    }
                    Player.STATE_ENDED -> {
                        // No captureCurrentPosition here: at ENDED
                        // currentPosition is the full duration even
                        // for a stream cut mid-playback, which made
                        // every drop look like a real end and
                        // auto-closed the player. The ticker-tracked
                        // position decides real end vs reconnect.
                        handleStreamEnd(activeEngine, exoGen, eofReached = true)
                        return
                    }
                }
                evalJs("UI.buffering(${isBuffering && !userPaused})")
                sendState()
            }

            override fun onRenderedFirstFrame() {
                if (destroyed || exoGen != playbackGeneration) return
                plog(activeEngine, "first frame rendered")
                exoFirstFrameRendered = true
                // Real frame on screen: poster is done, capture
                // this frame for any later loading.
                onRealFrameShown()
                if (!isBuffering) hideFreezeFrame()
                applyExoAspect()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (destroyed || exoGen != playbackGeneration) return
                exoVideoW = videoSize.width
                exoVideoH = videoSize.height
                exoVideoRotation = videoSize.unappliedRotationDegrees
                PlayerLogs.log(
                    engineDisplayName(activeEngine),
                    "video size=${videoSize.width}x${videoSize.height} rotation=${videoSize.unappliedRotationDegrees}",
                )
                if (videoSize.width > 0 && videoSize.height > 0) {
                    lastKnownVideoRatio = if (
                        exoVideoRotation == 90 || exoVideoRotation == 270
                    ) {
                        videoSize.height.toFloat() / videoSize.width.toFloat()
                    } else {
                        videoSize.width.toFloat() / videoSize.height.toFloat()
                    }
                }
                applyExoAspect()
                applyFreezeAspect()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (destroyed || exoGen != playbackGeneration) return
                val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if ((videoGroups.isNotEmpty() && videoGroups.none { it.isSupported }) ||
                    (audioGroups.isNotEmpty() && audioGroups.none { it.isSupported })
                ) {
                    plog(activeEngine, "unsupported track: videoGroups=${videoGroups.size} audioGroups=${audioGroups.size}")
                    if (tryCodecFallback(max(lastPositionMs, player.currentPosition), exoGen)) return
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
                val surround = tracks.groups.any { group ->
                    group.type == C.TRACK_TYPE_AUDIO &&
                        (0 until group.mediaTrackGroup.length).any { i ->
                            if (!group.isTrackSelected(i)) return@any false
                            val f = group.mediaTrackGroup.getFormat(i)
                            isSurroundAudio(
                                f.codecs.orEmpty() + " " + f.sampleMimeType.orEmpty(),
                                f.channelCount,
                            )
                        }
                }
                exoSurroundBoost = surround
                val selectedSummary = tracks.groups.flatMap { group ->
                    (0 until group.mediaTrackGroup.length)
                        .filter { group.isTrackSelected(it) }
                        .map { i ->
                            val f = group.mediaTrackGroup.getFormat(i)
                            when (group.type) {
                                C.TRACK_TYPE_VIDEO ->
                                    "video=${f.codecs ?: f.sampleMimeType} ${f.width}x${f.height}" +
                                        if (f.bitrate > 0) " brKbps=${f.bitrate / 1000}" else ""
                                C.TRACK_TYPE_AUDIO ->
                                    "audio=${f.codecs ?: f.sampleMimeType} ch=${f.channelCount}"
                                C.TRACK_TYPE_TEXT -> "text=${f.language ?: f.label}"
                                else -> "type${group.type}=${f.sampleMimeType}"
                            }
                        }
                }.joinToString(" ")
                val trackSummary = "$selectedSummary hdr=$hdr surround=$surround subChoice=${subChoiceLabel ?: "off"}"
                if (trackSummary != lastExoTrackSummary) {
                    lastExoTrackSummary = trackSummary
                    plog(activeEngine, "tracks $trackSummary")
                }
                applyExoCodecGain(player, surround)
                applyExoSubChoice(player)
                refreshExoTracks()
                sendState()
            }

            override fun onCues(cueGroup: CueGroup) {
                if (destroyed || exoGen != playbackGeneration) return
                exoSubtitleView.setCues(cueGroup.cues)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (destroyed || exoGen != playbackGeneration) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    plog(activeEngine, "seek landed ${oldPosition.positionMs} -> ${newPosition.positionMs}")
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
                if (destroyed || exoGen != playbackGeneration) return
                lastExoErrorText = (error.message ?: "") + " " +
                    (error.cause?.message ?: "")
                plog(
                    activeEngine,
                    "PLAYER ERROR code=${error.errorCode} msg=${error.message} " +
                        "cause=${error.cause?.javaClass?.simpleName}: ${error.cause?.message}",
                )
                android.util.Log.w("StremBoxEXO", "${engineDisplayName(engine)} error", error)
                // Tracked position only, same as STATE_ENDED: an
                // error-state currentPosition must not move the
                // resume point or fake a finished title.
                handleStreamEnd(activeEngine, exoGen, failed = true)
            }
        })

        if (seekToMs > 1000L) player.setMediaItem(item, seekToMs) else player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = !userPaused
    }

    // Fourth engine "MPV2": Stremio's libmpv-android fork (mpv
    // 0.42.0, FFmpeg 9.0.2), vendored as app/libs/stremio-mpv2.aar
    // with every native lib renamed same-length (libmpv.so ->
    // libstv.so, libavcodec.so -> libstcodec.so, libplayer.so ->
    // libstayer.so, libc++_shared.so -> libst+_shared.so, etc.;
    // SONAME/DT_NEEDED patched in place, readelf-verified) so it
    // cannot collide with the first MPV's identically named libs.
    // Java side is dev.jdtech.mpv.MPVLib, distinct from the first
    // MPV's is.xyz.mpv.MPV, and its JNI symbols are
    // Java_dev_jdtech_mpv_* -- no Java/JNI clash either. The
    // rename must be redone if this AAR is ever updated.
    // Runs inside mpv2Executor only.
    private fun ensureMpv2Locked(): MPVLib {
        mpv2?.let { return it }
        // Stremio default-player rules: their libmpv-android sets no
        // playback options itself (checked in its source), and the
        // Stremio app's own option list is closed, so MPV2 runs on
        // plain mpv defaults like a default player -- no
        // all-codecs hwdec list, no subtitle margin or
        // film-grain tuning copied from the first MPV. Hardware
        // decoding stays on by default (Stremio's documented
        // default); the chain only adds KING's auto SW fallback and
        // actual HW+/HW/SW label. Streaming cache/reconnect and
        // precise seek below are KING's rules, kept as-is.
        // Copies cacert.pem into filesDir (first MPV's library
        // asset) so HTTPS verify works when MPV2 is used first.
        Utils.copyAssets(applicationContext)
        val m = MPVLib.create(applicationContext)
            ?: throw IllegalStateException("MPV2 create failed")
        m.setOptionString("gpu-context", "android")
        // Smooth fix (KING 2026-12-21: MPV2 atk-atk chal raha tha):
        // plain vo=gpu with mpv's default scalers (spline36 etc.)
        // is the one rendering difference from the smooth first
        // MPV, and it drops frames on phone GPU at 1080p/4K.
        // gpu-next (libplacebo is in this AAR, verified) + mpv's
        // own fast profile (bilinear scalers, no dither/peak
        // compute) is the minimum needed for smooth playback;
        // everything else stays Stremio/default. Config/cache
        // dirs let gpu-next keep its shader cache instead of
        // recompiling shaders on every start.
        m.setOptionString("config-dir", filesDir.path)
        m.setOptionString("cache-dir", cacheDir.path)
        m.setOptionString("vo", "gpu-next")
        m.setOptionString("profile", "fast")
        m.setOptionString("force-window", "no")
        m.setOptionString("idle", "yes")
        // HW/SW auto by source. No manual switch.
        m.setOptionString("hwdec", if (PlayerPrefs.getHwDecodeMpv(this)) "mediacodec,mediacodec-copy,no" else "no")
        m.setOptionString("hr-seek", "yes")
        m.setOptionString("hr-seek-framedrop", "yes")
        m.setOptionString("framedrop", "decoder+vo")
        m.setOptionString("vd-lavc-threads", "0")
        m.setOptionString("demuxer-seekable-cache", "yes")
        m.setOptionString("msg-level", "all=warn")
        m.setOptionString("ytdl", "no")
        m.setOptionString("tls-verify", "yes")
        m.setOptionString("tls-ca-file", "${filesDir.path}/cacert.pem")
        // rtsp/udp included: without them an RTSP stream could
        // never open in this engine at all.
        m.setOptionString("demuxer-lavf-o", "protocol_whitelist=[file,crypto,data,http,https,tcp,tls,rtsp,udp]")
        m.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
        // KING 2026-12-21: MPV family keeps 30s ahead cache.
        // cache-secs is the target; byte cap raised so a high
        // bitrate file can actually hold 30s. No cache-pause:
        // play does not wait for the full bank.
        m.setOptionString("cache", "yes")
        m.setOptionString("cache-secs", "30")
        m.setOptionString("demuxer-readahead-secs", "30")
        m.setOptionString("demuxer-max-bytes", "192MiB")
        m.setOptionString("demuxer-max-back-bytes", "32MiB")
        m.setOptionString("user-agent", DEFAULT_UA)
        // Zoom must not move subtitle position (same as MPV).
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "yes")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        // Subtitles OFF by default: never auto-select a track.
        m.setOptionString("sid", "no")
        m.setOptionString("sub-auto", "no")
        // Full engine volume, same headroom as the first MPV.
        // volume-max only caps; volume=100 is the normal level and
        // must be explicit so nothing can leave MPV2 quiet.
        m.setOptionString("volume-max", "200")
        // Codec volume: decoder-side downmix (AC3/AAC/DTS remix in
        // libavcodec) applies dialnorm-style attenuation, and
        // normalize-downmix would pull the level down further.
        // Keep the native layout and let mpv downmix without
        // normalization; surround gain is added in
        // applyLivePreferences once the track is known.
        m.setOptionString("ad-lavc-downmix", "no")
        m.setOptionString("audio-normalize-downmix", "no")
        m.setOptionString("volume", "100")
        m.init()
        m.setPropertyBoolean("keep-open", true)
        m.setPropertyBoolean("audio-fallback-to-null", true)
        val props = mapOf(
            "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "seeking" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "cache-buffering-state" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "time-pos" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "demuxer-cache-time" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "hwdec-current" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "video-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "audio-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "track-list/count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dwidth" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dheight" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "video-params/rotate" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
        )
        props.forEach { (name, format) -> m.observeProperty(name, format) }
        m.addObserver(mpv2Observer)
        m.addLogObserver(mpv2LogObserver)
        try { m.requestLogMessages("warn") } catch (_: Throwable) {}
        mpv2 = m
        return m
    }

    private val mpv2LogObserver = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level > MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN) return
            val body = text.replace(Regex("https?://\\S+"), "").trim().take(200)
            if (body.isEmpty() || body.contains("ytdl_hook", ignoreCase = true)) return
            mpv2LastErrorLog = if (prefix.isBlank()) body else "[${prefix.trim()}] $body"
            PlayerLogs.log("MPV2", "libmpv warn [${prefix.trim()}] $body")
            android.util.Log.w("StremBoxMPV2", "mpv_log level=$level prefix=$prefix $body")
        }
    }

    private val mpv2Observer = object : MPVLib.EventObserver {
        override fun event(eventId: Int) {
            val gen = mpv2ActiveGen
            if (destroyed || !mpv2Active || gen != playbackGeneration) return
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                    mpv2StartFileSeen = true
                    plog(PlayerPrefs.ENGINE_MPV2, "START_FILE (connecting)")
                    mpv2LastErrorLog = null
                    isBuffering = true
                    handler.post {
                        if (!destroyed && gen == playbackGeneration) {
                            evalJs("UI.buffering(true)")
                            showFreezeFrame()
                        }
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    plog(PlayerPrefs.ENGINE_MPV2, "FILE_LOADED")
                    mpv2FileLoaded = true
                    hasReportedStart = true
                    mpv2Exec { m ->
                        if (destroyed || !mpv2Active || gen != playbackGeneration) return@mpv2Exec
                        if (mpv2PendingSeekMs > 1000L) {
                            val target = mpv2PendingSeekMs
                            mpv2PendingSeekMs = 0L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = mpv2StartTimeApplied &&
                                curMs >= (target - 8000L).coerceAtLeast(1000L)
                            if (alreadyAtTarget) {
                                lastPositionMs = curMs.coerceAtLeast(target)
                            } else {
                                m.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
                            }
                        }
                        if (currentSpeed != 1.0f) m.setPropertyDouble("speed", currentSpeed.toDouble())
                        m.setPropertyBoolean("mute", muted)
                        chapters = try {
                            val n = m.getPropertyInt("chapter-list/count") ?: 0
                            (0 until n).mapNotNull { i ->
                                val t = m.getPropertyString("chapter-list/$i/title") ?: return@mapNotNull null
                                val at = m.getPropertyDouble("chapter-list/$i/time") ?: return@mapNotNull null
                                t to at
                            }
                        } catch (_: Throwable) { emptyList() }
                        var tracks = readMpv2TracksLocked(m)
                        mpv2SurroundBoost = mpv2SurroundBoostLocked(m)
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
                            if (destroyed || !mpv2Active || gen != playbackGeneration) return@post
                            mpv2AudioTracks = tracks.first
                            mpv2SubTracks = tracks.second
                            plog(
                                PlayerPrefs.ENGINE_MPV2,
                                "tracks audio=${tracks.first.size} subs=${tracks.second.size} " +
                                    "surroundBoost=$mpv2SurroundBoost subChoice=${subChoiceLabel ?: "off"}",
                            )
                            isBuffering = true
                            evalJs("UI.buffering(${!userPaused})")
                            syncFreezeFrame()
                            onPlaybackReadyCommon(gen)
                        }
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    plog(PlayerPrefs.ENGINE_MPV2, "PLAYBACK_RESTART (first frame / seek landed)")
                    mpv2Exec { m ->
                        if (destroyed || !mpv2Active || gen != playbackGeneration) return@mpv2Exec
                        if (mpv2PendingSeekMs > 1000L) {
                            val target = mpv2PendingSeekMs
                            mpv2PendingSeekMs = 0L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = mpv2StartTimeApplied &&
                                curMs >= (target - 8000L).coerceAtLeast(1000L)
                            if (!alreadyAtTarget) {
                                m.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
                                handler.post {
                                    if (!destroyed && gen == playbackGeneration) {
                                        isBuffering = true
                                        evalJs("UI.buffering(true)")
                                        showFreezeFrame()
                                    }
                                }
                                return@mpv2Exec
                            }
                        }
                        val stillCaching = m.getPropertyBoolean("paused-for-cache") == true
                        val durSec2 = m.getPropertyDouble("duration") ?: 0.0
                        if (durSec2 > 0.0) lastDurationMs = (durSec2 * 1000.0).toLong()
                        val tracks = readMpv2TracksLocked(m)
                        mpv2SurroundBoost = mpv2SurroundBoostLocked(m)
                        handler.post {
                            if (destroyed || !mpv2Active || gen != playbackGeneration) return@post
                            mpv2AudioTracks = tracks.first
                            mpv2SubTracks = tracks.second
                            mpv2FirstFrameRendered = true
                            isBuffering = stillCaching
                            onRealFrameShown()
                            applyLivePreferences()
                            evalJs("UI.buffering($stillCaching)")
                            syncFreezeFrame()
                            sendState()
                        }
                    }
                }
            }
        }

        override fun eventEndFile(reason: Int, error: Int) {
            val gen = mpv2ActiveGen
            if (destroyed || !mpv2Active || gen != playbackGeneration) return
            plog(PlayerPrefs.ENGINE_MPV2, "END_FILE reason=$reason error=$error lastLog=${mpv2LastErrorLog ?: "-"}")
            if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP) return
            val failed = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR
            if (!mpv2StartFileSeen) {
                // Same stale-end guard as MPV: no START_FILE for
                // the new link yet, so this end is the old file's.
                plog(PlayerPrefs.ENGINE_MPV2, "END_FILE before START_FILE: stale, holding")
                handler.postDelayed({
                    if (!destroyed && gen == playbackGeneration &&
                        mpv2Active && !mpv2StartFileSeen &&
                        !hasReportedStart && !playbackStopped
                    ) {
                        handleStreamEnd(PlayerPrefs.ENGINE_MPV2, gen, eofReached = false, failed = true)
                    }
                }, 10_000L)
                return
            }
            android.util.Log.w("StremBoxMPV2", "END_FILE reason=$reason error=$error log=$mpv2LastErrorLog")
            mpv2Exec { m ->
                val eof = m.getPropertyBoolean("eof-reached") == true
                handler.post {
                    handleStreamEnd(PlayerPrefs.ENGINE_MPV2, gen, eof, failed)
                }
            }
        }

        override fun eventProperty(property: String) {}

        override fun eventProperty(property: String, value: Long) {
            if (property == "track-list/count" && mpv2Active && mpv2FileLoaded) {
                refreshMpv2Tracks()
                return
            }
            if (property == "cache-buffering-state") {
                if (value >= 100L && isBuffering && !userPaused) {
                    plog(PlayerPrefs.ENGINE_MPV2, "cache full, ring off")
                    isBuffering = false
                    handler.post {
                        if (!destroyed && mpv2ActiveGen == playbackGeneration) {
                            evalJs("UI.buffering(false)")
                            hideFreezeFrame()
                        }
                    }
                }
                return
            }
            when (property) {
                "dwidth" -> mpv2DisplayW = value.toInt()
                "dheight" -> mpv2DisplayH = value.toInt()
                "video-params/rotate" -> mpv2VideoRotation = value.toInt()
                else -> return
            }
            if (mpv2DisplayW > 0 && mpv2DisplayH > 0) {
                lastKnownVideoRatio =
                    mpv2DisplayW.toFloat() / mpv2DisplayH.toFloat()
            }
            handler.post { applyFreezeAspect() }
        }

        override fun eventProperty(property: String, value: Double) {
            if (destroyed || !mpv2Active || mpv2ActiveGen != playbackGeneration) return
            when (property) {
                "time-pos" -> if (value >= 0.0 && mpv2FileLoaded) {
                    lastPositionMs = (value * 1000.0).toLong()
                    if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                        lastPositionMs > mpvRetryAtPosMs + 30_000L
                    ) {
                        mpvRetryCount = 0
                        mpvRetryAtPosMs = -1L
                    }
                }
                "duration" -> if (value > 0.0) lastDurationMs = (value * 1000.0).toLong()
                "demuxer-cache-time" -> if (value > 0.0) mpv2CacheTimeMs = (value * 1000.0).toLong()
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (destroyed || !mpv2Active || mpv2ActiveGen != playbackGeneration) return
            when (property) {
                "seeking" -> if (!value && mpv2FileLoaded && !userPaused) {
                    plog(PlayerPrefs.ENGINE_MPV2, "seek landed")
                    mpv2Exec { m ->
                        if (m.getPropertyBoolean("paused-for-cache") != true) {
                            handler.post {
                                if (!destroyed && mpv2ActiveGen == playbackGeneration) {
                                    isBuffering = false
                                    evalJs("UI.buffering(false)")
                                    hideFreezeFrame()
                                }
                            }
                        }
                    }
                }
                "paused-for-cache" -> {
                    plog(PlayerPrefs.ENGINE_MPV2, "buffering=${value} cacheMs=$mpv2CacheTimeMs")
                    isBuffering = value
                    handler.post {
                        if (!destroyed && mpv2ActiveGen == playbackGeneration) {
                            if (value) captureFreezeNow()
                            evalJs("UI.buffering(${value && !userPaused})")
                            syncFreezeFrame()
                        }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: String) {
            if (property == "video-codec" || property == "audio-codec" || property == "hwdec-current") {
                PlayerLogs.log("MPV2", "$property=$value")
            }
            if (property == "hwdec-current") {
                mpv2HwdecCurrent = value
                handler.post { sendState() }
            }
        }
    }

    // Runs inside mpv2Executor only. Same header rule as MPV:
    // User-Agent split out, the rest sorted into http-header-fields.
    private fun applyMpv2HeadersLocked(m: MPVLib) {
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

    private fun attachMpv2SurfaceAndLoad(surface: Surface, w: Int, h: Int) {
        val gen = playbackGeneration
        try {
            mpv2Executor.execute {
                if (destroyed || !mpv2Active || gen != playbackGeneration) return@execute
                try {
                    val m = ensureMpv2Locked()
                    if (!mpv2SurfaceAttached && surface.isValid) {
                        m.attachSurface(surface)
                        mpv2SurfaceAttached = true
                        m.setPropertyString("force-window", "yes")
                        m.setPropertyString("vo", "gpu-next")
                    }
                    if (mpv2SurfaceAttached) {
                        if (w > 0 && h > 0) {
                            m.setPropertyString("android-surface-size", "${w}x${h}")
                        }
                        if (mpv2PendingUrl.isNotBlank()) {
                            val u = mpv2PendingUrl
                            mpv2PendingUrl = ""
                            applyMpv2HeadersLocked(m)
                            m.setPropertyString("hwdec", if (PlayerPrefs.getHwDecodeMpv(this)) "mediacodec,mediacodec-copy,no" else "no")
                            m.setPropertyBoolean("pause", userPaused)
                            m.setPropertyBoolean("mute", muted)
                            m.setPropertyString("aid", "auto")
                            // Start every load with subtitles off;
                            // FILE_LOADED re-applies a panel pick.
                            m.setPropertyString("sid", "no")
                            val startSec = if (mpv2PendingSeekMs > 2000L) {
                                mpv2PendingSeekMs / 1000.0
                            } else {
                                0.0
                            }
                            plog(PlayerPrefs.ENGINE_MPV2, "loadfile source=${PlayerLogs.safeUrl(u)} startSec=$startSec subs=off")
                            mpv2StartTimeApplied = startSec > 0.0
                            if (startSec > 0.0) {
                                val startOption = String.format(Locale.US, "start=+%.3f", startSec)
                                m.command(arrayOf("loadfile", u.toMpvSource(), "replace", "-1", startOption))
                            } else {
                                m.command(arrayOf("loadfile", u.toMpvSource(), "replace"))
                            }
                            m.setPropertyBoolean("pause", userPaused)
                        } else {
                            // Surface recreated by rotation: rebind
                            // VO and undo the surfaceDestroyed pause,
                            // else landscape stays frozen/black.
                            m.setPropertyString("vo", "gpu-next")
                            m.setPropertyBoolean("pause", userPaused)
                        }
                    }
                } catch (t: Throwable) {
                    plog(PlayerPrefs.ENGINE_MPV2, "init/play FAILED ${t.javaClass.simpleName}: ${t.message}")
                    android.util.Log.e("StremBoxMPV2", "MPV2 init/play failed", t)
                    val reason = (t.message ?: t.javaClass.simpleName).replace("'", "").take(48)
                    handler.post {
                        if (destroyed || gen != playbackGeneration) return@post
                        if (!tryAutoFallback(PlayerPrefs.ENGINE_MPV2, lastPositionMs, gen)) {
                            evalJs("window._showToast&&window._showToast('N-MPV: $reason')")
                            isBuffering = false
                            playbackStopped = true
                            evalJs("UI.buffering(false)")
                            showFreezeFrame()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startMpv2(seekToMs: Long, gen: Int) {
        exoSurface.visibility = View.GONE
        exoSubtitleView.visibility = View.GONE
        mpvSurface.visibility = View.GONE
        mpv2Surface.visibility = View.VISIBLE
        mpv2FileLoaded = false
        mpv2StartFileSeen = false
        mpv2FirstFrameRendered = false
        mpv2PendingSeekMs = seekToMs
        mpv2StartTimeApplied = false
        mpv2HwdecCurrent = null
        mpv2PendingUrl = streamUrl
        mpv2Active = true
        mpv2ActiveGen = gen
        val output = mpv2Surface.holder.surface
        if (mpv2SurfaceReady && output?.isValid == true) {
            attachMpv2SurfaceAndLoad(output, mpv2Surface.width, mpv2Surface.height)
        }
        // If the surface is not ready yet, surfaceCreated attaches and loads.
    }

    // Runs inside mpv2Executor only.
    private fun mpv2SurroundBoostLocked(m: MPVLib): Boolean {
        val count = m.getPropertyInt("track-list/count") ?: 0
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "audio") continue
            if (m.getPropertyBoolean("track-list/$i/selected") != true) continue
            val codec = m.getPropertyString("track-list/$i/codec").orEmpty()
            val channels = m.getPropertyInt("track-list/$i/demux-channel-count") ?: 0
            return isSurroundAudio(codec, channels)
        }
        return false
    }

    private fun readMpv2TracksLocked(m: MPVLib): Pair<List<MpvTrackChoice>, List<MpvTrackChoice>> {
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

    private fun refreshMpv2Tracks() {
        if (!mpv2Active) return
        val gen = playbackGeneration
        mpv2Exec { m ->
            var tracks = readMpv2TracksLocked(m)
            mpv2SurroundBoost = mpv2SurroundBoostLocked(m)
            // Late tracks must not auto-turn subtitles on.
            if (subChoiceLabel == null && tracks.second.any { it.selected }) {
                m.setPropertyString("sid", "no")
                tracks = tracks.first to tracks.second.map { it.copy(selected = false) }
            }
            handler.post {
                if (!destroyed && gen == playbackGeneration) {
                    mpv2AudioTracks = tracks.first
                    mpv2SubTracks = tracks.second
                    applyLivePreferences()
                    sendState()
                }
            }
        }
    }

    private fun applyMpv2Aspect() {
        if (!mpv2Active) return
        val mode = formatMode % 5
        mpv2Exec { m ->
            when (mode) {
                0 -> {
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                1 -> {
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 1.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                2 -> {
                    m.setPropertyString("video-aspect-override", "no")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "no")
                }
                3 -> {
                    m.setPropertyString("video-aspect-override", "16:9")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
                4 -> {
                    m.setPropertyString("video-aspect-override", "4:3")
                    m.setPropertyDouble("panscan", 0.0)
                    m.setPropertyString("keepaspect", "yes")
                }
            }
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
    // (centered, container clips overflow), SurfaceView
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
    // Runs inside mpvExecutor only.
    private fun mpvSurroundBoostLocked(m: MPV): Boolean {
        val count = m.getPropertyInt("track-list/count") ?: 0
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "audio") continue
            if (m.getPropertyBoolean("track-list/$i/selected") != true) continue
            val codec = m.getPropertyString("track-list/$i/codec").orEmpty()
            val channels = m.getPropertyInt("track-list/$i/demux-channel-count") ?: 0
            return isSurroundAudio(codec, channels)
        }
        return false
    }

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
            mpvSurroundBoost = mpvSurroundBoostLocked(m)
            // Late tracks must not auto-turn subtitles on.
            if (subChoiceLabel == null && tracks.second.any { it.selected }) {
                m.setPropertyString("sid", "no")
                tracks = tracks.first to tracks.second.map { it.copy(selected = false) }
            }
            handler.post {
                if (!destroyed && gen == playbackGeneration) {
                    mpvAudioTracks = tracks.first
                    mpvSubTracks = tracks.second
                    applyLivePreferences()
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
        if (clamped > 0) {
            lastVolumePct = clamped
            PlayerPrefs.setLastVolumePct(this, clamped)
        }
        val target = ((clamped / 100f) * max).roundToInt().coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && muted) {
                muted = false
                applyLivePreferences()
                sendState()
            }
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
        if (freezeBitmap == null &&
            mpvScreenshotInFlight && activeEngine == PlayerPrefs.ENGINE_MPV) {
            freezeView.visibility = View.GONE
            return
        }
        if (freezeBitmap != null && !(freezeIsPoster && realFrameShown)) {
            applyFreezeAspect()
            freezeView.visibility = View.VISIBLE
        } else if (freezeBitmap == null) {
            // KING 2026-12-21: black screen kabhi nahi. Poster
            // abhi download ho raha ho to bhi khaali kaali
            // surface nahi dikhegi -- app ka dark gradient
            // background ring ke peeche rahega.
            freezeView.setImageDrawable(null)
            freezeView.setBackgroundColor(0xFF101820.toInt())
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

    private fun setFreezeBitmap(
        bmp: Bitmap,
        kind: Int = FREEZE_KIND_NATIVE,
        rotation: Int = 0,
        displayRatio: Float = 0f,
        boxW: Int = 0,
        boxH: Int = 0,
        viewW: Int = 0,
        viewH: Int = 0,
        captureFormatMode: Int = -1,
    ) {
        if (destroyed || isMostlyBlack(bmp)) {
            bmp.recycle()
            return
        }
        val old = freezeBitmap
        freezeBitmap = bmp
        freezeBitmapKind = kind
        freezeRotation = rotation
        freezeDisplayRatio = displayRatio
        freezeCaptureBoxW = boxW
        freezeCaptureBoxH = boxH
        freezeCaptureViewW = viewW
        freezeCaptureViewH = viewH
        freezeCaptureFormatMode = captureFormatMode
        freezeIsPoster = false
        realFrameShown = true
        if (bmp.width > 0 && bmp.height > 0 && kind != FREEZE_KIND_WINDOW) {
            lastKnownVideoRatio = when {
                displayRatio > 0f -> displayRatio
                rotation == 90 || rotation == 270 ->
                    bmp.height.toFloat() / bmp.width.toFloat()
                else -> bmp.width.toFloat() / bmp.height.toFloat()
            }
        }
        if (::freezeView.isInitialized) {
            freezeView.setImageBitmap(bmp)
            applyFreezeAspect()
        }
        if (old != null && old !== bmp) old.recycle()
        syncFreezeFrame()
    }


    // Lay the freeze/poster bitmap on the exact box the live
    // video occupies under the manual format mode, so loading
    // never changes the frame size KING set by hand:
    // Original = fit inside, Fill = cover (box larger than the
    // screen, root clips the overflow, same crop as live),
    // Stretch = whole screen, 16:9/4:3 = that box fit inside.
    // The bitmap fills its box (FIT_XY): a native frame in a
    // Fill box crops exactly like panscan, in a 16:9 box it
    // stretches exactly like video-aspect-override. A window
    // capture already contains the borders/crop, so it stays
    // full-screen; a poster is center-cropped into the box.
    private fun applyFreezeAspect() {
        if (!::freezeView.isInitialized || !::videoContainer.isInitialized) return
        val bmp = freezeBitmap ?: return
        val viewW = videoContainer.width
        val viewH = videoContainer.height
        if (viewW <= 0 || viewH <= 0 || bmp.width <= 0 || bmp.height <= 0) return
        if (freezeBitmapKind == FREEZE_KIND_WINDOW) {
            freezeView.rotation = 0f
            freezeView.scaleType = ImageView.ScaleType.FIT_XY
            setFreezeBox(viewW, viewH)
            return
        }
        val rotated = freezeBitmapKind != FREEZE_KIND_POSTER &&
            (freezeRotation == 90 || freezeRotation == 270)
        // EXO capture with the same manual mode on the same
        // container: reuse the live surface box pixel for pixel.
        if (freezeBitmapKind == FREEZE_KIND_SURFACE &&
            freezeCaptureBoxW > 0 && freezeCaptureBoxH > 0 &&
            freezeCaptureViewW == viewW && freezeCaptureViewH == viewH &&
            freezeCaptureFormatMode == formatMode % 5
        ) {
            freezeView.rotation = if (rotated) freezeRotation.toFloat() else 0f
            freezeView.scaleType = ImageView.ScaleType.FIT_XY
            setFreezeBox(freezeCaptureBoxW, freezeCaptureBoxH)
            return
        }
        val visualRatio = when {
            freezeBitmapKind == FREEZE_KIND_POSTER && lastKnownVideoRatio > 0f ->
                lastKnownVideoRatio
            freezeDisplayRatio > 0f -> freezeDisplayRatio
            rotated -> bmp.height.toFloat() / bmp.width.toFloat()
            else -> bmp.width.toFloat() / bmp.height.toFloat()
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
        // Rotated video: the layout box is swapped and the
        // view rotated, mirroring the live surface exactly.
        freezeView.rotation = if (rotated) freezeRotation.toFloat() else 0f
        freezeView.scaleType = if (freezeBitmapKind == FREEZE_KIND_POSTER) {
            ImageView.ScaleType.CENTER_CROP
        } else {
            ImageView.ScaleType.FIT_XY
        }
        if (rotated) setFreezeBox(targetH, targetW)
        else setFreezeBox(targetW, targetH)
    }

    private fun setFreezeBox(w: Int, h: Int) {
        val lp = freezeView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h || lp.gravity != Gravity.CENTER) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            freezeView.layoutParams = lp
        }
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
        captureSurfaceFreeze(exoSurface, exoVideoRotation, FREEZE_KIND_SURFACE)
    }

    // MPV2 freeze frame: its libmpv build has no screenshot
    // encoder (log evidence 2026-12-21: every screenshot-to-file
    // failed with "Could not open libavcodec encoder"), so the
    // stuck frame never landed and the warn trio flooded the
    // log every 5s. MPV2 renders into a classic full-screen
    // SurfaceView (letterbox/panscan inside it), so PixelCopy
    // of that surface is exactly the live display, manual
    // aspect size and borders included -- FREEZE_KIND_WINDOW
    // lays it back full-screen, no size jump on loading.
    private fun captureMpv2Freeze() {
        if (!mpv2Active || !mpv2FileLoaded || !realFrameShown) return
        if (!::mpv2Surface.isInitialized) return
        captureSurfaceFreeze(mpv2Surface, 0, FREEZE_KIND_WINDOW)
    }

    private fun captureSurfaceFreeze(surface: SurfaceView, rotation: Int, kind: Int) {
        if (surface.visibility != View.VISIBLE) return
        if (surface.holder.surface?.isValid != true) return
        if (freezeCaptureInFlight) return
        val w = surface.width
        val h = surface.height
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
        val captureRotation = rotation
        // Exact surface box only for EXO (its surface is sized to
        // the manual aspect); a window-kind capture already
        // contains the borders/crop and stays full-screen.
        val captureBoxW = if (kind == FREEZE_KIND_SURFACE) surface.width else 0
        val captureBoxH = if (kind == FREEZE_KIND_SURFACE) surface.height else 0
        val captureViewW = videoContainer.width
        val captureViewH = videoContainer.height
        val captureFormatMode = formatMode % 5
        try {
            PixelCopy.request(surface, bmp, { result ->
                freezeCaptureInFlight = false
                if (destroyed || result != PixelCopy.SUCCESS) {
                    bmp.recycle()
                } else {
                    setFreezeBitmap(
                        bmp,
                        kind,
                        captureRotation,
                        boxW = captureBoxW,
                        boxH = captureBoxH,
                        viewW = captureViewW,
                        viewH = captureViewH,
                        captureFormatMode = captureFormatMode,
                    )
                }
            }, handler)
        } catch (_: Throwable) {
            freezeCaptureInFlight = false
            bmp.recycle()
        }
    }

    // Capture the exact frame on screen right now. EXO/N-EXO and
    // MPV2 use PixelCopy on their SurfaceView. MPV uses libmpv's screenshot-to-file
    // (video only), which works with controls up, paused, or
    // buffering -- unlike window PixelCopy, which bakes the overlay
    // in and can come back black from the child layer. The command
    // is queued on the MPV executor before any seek/stop queued
    // after it, so it grabs the frame before teardown.

    // Decode a screenshot file off the mpv executor: the JPEG
    // decode used to run on that single thread, so a seek or
    // loadfile queued right behind a freeze capture waited for
    // it -- part of the seek/switch jhatka. The screenshot
    // command itself stays on the executor (exact stuck frame,
    // before any seek/stop queued after it).
    private fun decodeFreezeAsync(
        file: java.io.File,
        onDone: (Bitmap?) -> Unit,
    ) {
        Thread {
            var bmp: Bitmap? = null
            try {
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
            } catch (_: Throwable) {
            } finally {
                try { file.delete() } catch (_: Throwable) {}
                val captured = bmp?.takeUnless { isMostlyBlack(it) }
                if (bmp != null && captured == null) bmp.recycle()
                handler.post { onDone(captured) }
            }
        }.start()
    }

    private fun captureFreezeNow() {
        if (destroyed || isInPictureInPictureMode) return
        if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
            captureMpv2Freeze()
            return
        }
        if (isExoFamily(activeEngine)) {
            captureExoFreeze()
            return
        }
        if (!mpvActive || !mpvFileLoaded || !realFrameShown) return
        if (mpvScreenshotInFlight || mpv == null) return
        // Crash evidence 2026-12-21: process died right after a
        // seek landed, no finish/decision line. Every
        // PLAYBACK_RESTART (each seek) fired a native
        // screenshot-to-file encode on top of hwdec. Throttle:
        // a fresh freeze (<20s) is reused, screenshot only when
        // there is no freeze or it is old. Log start/done so a
        // native crash inside the encode leaves its name behind.
        if (freezeBitmap != null &&
            System.currentTimeMillis() - lastFreezeCaptureAtMs < 20_000L
        ) return
        mpvScreenshotInFlight = true
        lastFreezeCaptureAtMs = System.currentTimeMillis()
        plog(PlayerPrefs.ENGINE_MPV, "freeze capture start")
        val file = java.io.File(cacheDir, "freeze-frame-${System.nanoTime()}.jpg")
        try {
            mpvExecutor.execute {
                try {
                    val m = mpv
                    if (m != null && mpvActive) {
                        m.command("screenshot-to-file", file.absolutePath, "video")
                    }
                } catch (_: Throwable) {
                }
                val captureRotation = mpvVideoRotation
                val captureRatio = if (mpvDisplayW > 0 && mpvDisplayH > 0) {
                    mpvDisplayW.toFloat() / mpvDisplayH.toFloat()
                } else {
                    0f
                }
                decodeFreezeAsync(file) { captured ->
                    mpvScreenshotInFlight = false
                    plog(PlayerPrefs.ENGINE_MPV, "freeze capture done ok=${captured != null}")
                    if (destroyed) {
                        captured?.recycle()
                    } else if (captured != null) {
                        setFreezeBitmap(
                            captured,
                            FREEZE_KIND_NATIVE,
                            captureRotation,
                            captureRatio,
                        )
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
        if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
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
                    setFreezeBitmap(bmp, FREEZE_KIND_WINDOW)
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
                // Poster must not steal stream bandwidth on every
                // play: disk-cache it, ask TMDB for w780 instead
                // of original, and give up fast. A late poster is
                // dropped anyway once the first frame shows.
                val fetchUrl = url
                    .replace("image.tmdb.org/t/p/original/", "image.tmdb.org/t/p/w780/")
                    .replace("image.tmdb.org/t/p/w1280/", "image.tmdb.org/t/p/w780/")
                val cacheFile = java.io.File(
                    cacheDir,
                    "poster-cache/" + fetchUrl.hashCode().toString(16) + ".img",
                )
                val bytes = if (cacheFile.isFile && cacheFile.length() in 1..2_000_000L) {
                    cacheFile.readBytes()
                } else {
                    val conn = (URL(fetchUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 4000
                        setRequestProperty("User-Agent", DEFAULT_UA)
                    }
                    try {
                        val data = conn.inputStream.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > 2_000_000) break
                            }
                            out.toByteArray()
                        }
                        if (data.isNotEmpty() && data.size <= 2_000_000) {
                            try {
                                cacheFile.parentFile?.mkdirs()
                                cacheFile.writeBytes(data)
                            } catch (_: Throwable) {
                            }
                        }
                        data
                    } finally {
                        try { conn.disconnect() } catch (_: Throwable) {}
                    }
                }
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
                                freezeBitmapKind = FREEZE_KIND_POSTER
                                freezeRotation = 0
                                freezeDisplayRatio = 0f
                                freezeCaptureBoxW = 0
                                freezeCaptureBoxH = 0
                                freezeCaptureFormatMode = -1
                                freezeIsPoster = true
                                if (::freezeView.isInitialized) {
                                    freezeView.setImageBitmap(bmp)
                                    applyFreezeAspect()
                                    freezeView.visibility = View.VISIBLE
                                }
                                if (old != null && old !== bmp) old.recycle()
                            } else {
                                bmp.recycle()
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                if (!destroyed) {
                    if (false) {
                                        } else if (isExoFamily(activeEngine)) {
                        exoPlayer?.let { player ->
                            // ENDED/IDLE report currentPosition as the
                            // full duration; tracking it would fake a
                            // finished title and poison the resume
                            // point before reconnect runs.
                            val state = player.playbackState
                            if (state == Player.STATE_READY ||
                                state == Player.STATE_BUFFERING
                            ) {
                                if (player.currentPosition > 0L) {
                                    lastPositionMs = player.currentPosition
                                }
                                if (player.duration > 0L) {
                                    lastDurationMs = player.duration
                                }
                            }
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
        if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
            for (c in mpv2AudioTracks) {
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
        if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
            for (c in mpv2SubTracks) {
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
            .put(
                "volumeGain",
                when {
                    isExoFamily(activeEngine) -> if (exoSurroundBoost) "+12dB" else "+7dB"
                    activeEngine == PlayerPrefs.ENGINE_MPV2 ->
                        if (mpv2SurroundBoost) "170%" else "130%"
                    else -> if (mpvSurroundBoost) "170%" else "130%"
                },
            )
            .put("formatMode", formatMode)
            .put("engine", activeEngine)
            .put(
                "decoderMode",
                when {
                    isExoFamily(activeEngine) -> exoDecoderMode
                    activeEngine == PlayerPrefs.ENGINE_MPV2 -> when (mpv2HwdecCurrent?.lowercase()) {
                        "mediacodec" -> "HW+"
                        "mediacodec-copy" -> "HW"
                        "no" -> "SW"
                        else -> if (PlayerPrefs.getHwDecodeMpv(this)) "HW" else "SW"
                    }
                    else -> when (mpvHwdecCurrent?.lowercase()) {
                        "mediacodec" -> "HW+"
                        "mediacodec-copy" -> "HW"
                        "no" -> "SW"
                        // Not reported yet: claim only the auto
                        // chain, not a specific HW+ that may not
                        // be running.
                        "", null -> if (PlayerPrefs.getHwDecodeMpv(this)) "HW" else "SW"
                        else -> "HW"
                    }
                },
            )
            .put("audio", buildAudioJson())
            .put("subs", buildSubJson())
            .put("skip", run {
                val posSec = posMs / 1000.0
                val sorted = chapters.sortedBy { it.second }
                var label = ""
                var target = -1.0
                for ((i, ch) in sorted.withIndex()) {
                    val end = sorted.getOrNull(i + 1)?.second ?: (durMs / 1000.0)
                    if (posSec >= ch.second && posSec < end - 1.0) {
                        val name = ch.first.lowercase()
                        when {
                            name.contains("intro") || name.contains("opening") -> { label = "Skip Intro"; target = end }
                            name.contains("credit") || name.contains("outro") || name.contains("ending") -> { label = "Skip Credits"; target = end }
                            name.contains("recap") -> { label = "Skip Recap"; target = end }
                        }
                    }
                }
                JSONObject().put("label", label).put("target", target)
            })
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

    private fun saveCurrentProgress(capture: Boolean = true) {
        if (capture) captureCurrentPosition()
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
        plog("finish: save progress and close player")
        saveCurrentProgress()
        // Band karte hi awaz bhi band: sab engine turant pause+stop.
        try { exoPlayer?.pause(); exoPlayer?.stop() } catch (_: Throwable) {}
        if (mpvActive) mpvExec { it.setPropertyBoolean("pause", true); it.command("stop") }
        if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", true); it.command(arrayOf("stop")) }
        abandonAudioFocus()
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
        // Screen-off/minimize ke baad surface mar jata hai:
        // dobara bandho warna audio chalega, video black
        // (KING 2026-12-22).
        handler.postDelayed({
            if (destroyed || isFinishing) return@postDelayed
            when {
                activeEngine == PlayerPrefs.ENGINE_MPV2 -> {
                    val surf = mpv2Surface.holder.surface
                    if (mpv2Active && surf?.isValid == true && !mpv2SurfaceAttached) {
                        attachMpv2SurfaceAndLoad(surf, mpv2Surface.width, mpv2Surface.height)
                    } else if (mpv2Active) {
                        mpv2Exec {
                            it.setPropertyString("vo", "gpu-next")
                            if (!userPaused) it.setPropertyBoolean("pause", false)
                        }
                    }
                }
                isExoFamily(activeEngine) -> {
                    val surf = exoSurface.holder.surface
                    if (surf?.isValid == true) {
                        try { exoPlayer?.setVideoSurface(surf) } catch (_: Throwable) {}
                    }
                    applyExoAspect()
                }
                mpvActive -> {
                    val out = mpvLayerSurface ?: mpvSurface.holder.surface
                    if (out?.isValid == true && !mpvSurfaceAttached) {
                        attachMpvSurfaceAndLoad(out, mpvSurface.width, mpvSurface.height)
                    } else {
                        mpvExec {
                            it.setPropertyString("vo", "gpu-next")
                            if (!userPaused) it.setPropertyBoolean("pause", false)
                        }
                    }
                }
            }
        }, 350)
        if (wasPlayingBeforePause && !userPaused) {
            wasPlayingBeforePause = false
            if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", false) }
            } else if (isExoFamily(activeEngine)) {
                exoPlayer?.play()
            } else if (mpvActive) {
                mpvExec { it.setPropertyBoolean("pause", false) }
            }
        }
    }

    override fun onPause() {
        plog("onPause pip=$isInPictureInPictureMode")
        super.onPause()
        if (!isInPictureInPictureMode) {
            wasPlayingBeforePause = !userPaused &&
                (hasReportedStart || mpvActive || mpv2Active || exoPlayer != null)
            saveCurrentProgress()
            if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", true) }
            } else if (isExoFamily(activeEngine)) {
                exoPlayer?.pause()
            } else if (mpvActive) {
                mpvExec { it.setPropertyBoolean("pause", true) }
            }
        }
    }

    override fun onStop() {
        plog("onStop finishing=$isFinishing")
        saveCurrentProgress()
        super.onStop()
    }

    override fun onDestroy() {
        abandonAudioFocus()
        plog("onDestroy finishing=$isFinishing")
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
        try {
            mpv2Executor.execute {
                try {
                    mpv2?.removeObserver(mpv2Observer)
                    mpv2?.removeLogObserver(mpv2LogObserver)
                    mpv2?.destroy()
                } catch (_: Throwable) {
                }
                mpv2 = null
            }
            mpv2Executor.shutdown()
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
        .put("sources", sourcesJson)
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
            cs3Launch = obj.optJSONObject("cs3")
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

            "zoom" -> {
                val z = value.coerceIn(1.0, 3.0).toFloat()
                if (::videoContainer.isInitialized) {
                    videoContainer.scaleX = z
                    videoContainer.scaleY = z
                }
            }

            "back" -> {
                plog("user back")
                saveProgressAndFinish()
            }

            "controls" -> {
                controlsVisible = value >= 0.5
            }

            "menu" -> {
                panelOpen = value >= 0.5
            }

            "play" -> {
                plog("user play stopped=$playbackStopped")
                if (playbackStopped) {
                    userPaused = false
                    failedEngines.clear()
                    triedSourceUrls.clear()
                    triedSourceUrls.add(streamUrl)
                    mpvRetryCount = 0
                    mpvRetryAtPosMs = -1L
                    startPlayback(lastPositionMs, activeEngine)
                    return
                }
                userPaused = false
                evalJs("UI.buffering(${isBuffering || !hasReportedStart})")
                syncFreezeFrame()
                if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", false) }
                } else if (isExoFamily(activeEngine)) {
                    exoPlayer?.play()
                } else if (mpvActive) {
                    mpvExec { it.setPropertyBoolean("pause", false) }
                }
                sendState()
            }

            "pause" -> {
                plog("user pause")
                captureFreezeNow()
                userPaused = true
                saveCurrentProgress()
                evalJs("UI.buffering(false)")
                hideFreezeFrame()
                if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", true) }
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
                val inBuffer = if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    mpv2FileLoaded && targetMs <= mpv2CacheTimeMs &&
                        targetMs >= lastPositionMs - 32_000L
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
                plog("user seek targetMs=$targetMs inBuffer=$inBuffer")
                exoPendingResumeMs = 0L
                if (!inBuffer) captureFreezeNow()
                isBuffering = !userPaused && !inBuffer
                evalJs("UI.buffering(${isBuffering})")
                if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    if (mpv2Active && mpv2FileLoaded) {
                        val seekSec = value.toString()
                        mpv2Exec { it.command(arrayOf("seek", seekSec, "absolute")) }
                    } else {
                        mpv2PendingSeekMs = targetMs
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
                // Remember the seek target at once: the 5s ticker
                // save meant an auto-close right after a seek
                // reopened at the pre-seek position.
                if (hasReportedStart && targetMs > 3000L) {
                    saveCurrentProgress(capture = false)
                }
                sendState()
            }

            "engine" -> {
                // Top-bar tap is a manual pick: it sticks across source
                // and episode changes for this player session.
                val next = when (value.roundToInt()) {
                    1 -> PlayerPrefs.ENGINE_EXO
                    2 -> PlayerPrefs.ENGINE_EXN
                    3 -> PlayerPrefs.ENGINE_MPV2
                    else -> PlayerPrefs.ENGINE_MPV
                }
                if (next != activeEngine) {
                    plog("user engine switch ${engineDisplayName(activeEngine)} -> ${engineDisplayName(next)}")
                    val resume = captureCurrentPosition()
                    // All four players share one remembered
                    // position per title/episode: save before
                    // handing over, next engine resumes there.
                    saveCurrentProgress()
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
                if (!muted && getSystemVolumePct() <= 0) {
                    setSystemVolumePct(lastVolumePct)
                    evalJs("UI.update(${getSystemVolumePct()})")
                }
                applyLivePreferences()
                sendState()
            }

            "light" -> {
                val norm = (value.toFloat() / 100f).coerceIn(0.03f, 1.0f)
                window.attributes = window.attributes.apply {
                    screenBrightness = norm
                }
            }

            "source" -> switchSource(value.roundToInt())

            "volume" -> {
                val v = value.roundToInt()
                if (v == -999) {
                    evalJs("UI.update(${getSystemVolumePct()})")
                } else {
                    setSystemVolumePct(v)
                    // Raising the slider unmutes the engine too;
                    // before, system volume rose but a muted engine
                    // stayed silent.
                    if (v > 0 && muted) {
                        muted = false
                        applyLivePreferences()
                        sendState()
                    }
                }
            }

            "format" -> {
                formatMode = value.roundToInt().coerceIn(0, 4)
                applyFreezeAspect()
                applyLivePreferences()
                sendState()
            }

            "audio" -> {
                val idx = value.roundToInt()
                plog(
                    "user audio pick idx=$idx label=" + when {
                        activeEngine == PlayerPrefs.ENGINE_MPV2 ->
                            mpv2AudioTracks.getOrNull(idx)?.label
                        isExoFamily(activeEngine) -> exoAudioTracks.getOrNull(idx)?.label
                        else -> mpvAudioTracks.getOrNull(idx)?.label
                    },
                )
                if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    val choice = mpv2AudioTracks.getOrNull(idx) ?: return
                    if (mpv2Active) mpv2Exec { it.setPropertyInt("aid", choice.id) }
                    refreshMpv2Tracks()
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
                plog(
                    "user subtitle pick idx=$idx label=" + if (idx < 0) {
                        "off"
                    } else {
                        when {
                            activeEngine == PlayerPrefs.ENGINE_MPV2 ->
                                mpv2SubTracks.getOrNull(idx)?.label
                            isExoFamily(activeEngine) -> exoSubTracks.getOrNull(idx)?.label
                            else -> mpvSubTracks.getOrNull(idx)?.label
                        }
                    },
                )
                // Record the panel pick (or Off) so it sticks
                // across source/episode/engine switches; default
                // with no pick is OFF on every engine.
                subChoiceLabel = when {
                    idx < 0 -> null
                    activeEngine == PlayerPrefs.ENGINE_MPV2 ->
                        mpv2SubTracks.getOrNull(idx)?.label
                    isExoFamily(activeEngine) ->
                        exoSubTracks.getOrNull(idx)?.label
                    else -> mpvSubTracks.getOrNull(idx)?.label
                }
                if (activeEngine == PlayerPrefs.ENGINE_MPV2) {
                    if (mpv2Active) {
                        val subId = if (idx < 0) null else mpv2SubTracks.getOrNull(idx)?.id
                        mpv2Exec { m ->
                            if (subId == null) m.setPropertyString("sid", "no")
                            else m.setPropertyInt("sid", subId)
                        }
                    }
                    refreshMpv2Tracks()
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
                plog("user reconnect/refresh")
                val resume = captureCurrentPosition()
                failedEngines.clear()
                triedSourceUrls.clear()
                triedSourceUrls.add(streamUrl)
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
        val cs3 = cs3Launch
        if (cs3 == null && streamAddons.length() == 0) {
            evalJs("window._showToast&&window._showToast('No streaming addons available')")
            return
        }

        plog("episode switch S$nextSeason E$nextEp")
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
            if (cs3 != null) {
                // CS3 episode switch: addon wale hi rules —
                // dedupe, PAGE bahar, remembered last link pehle,
                // cap 60, headers saath.
                val epData = cs3.optJSONObject("episodes")?.optString(nextEpId, "").orEmpty()
                val rows = mutableListOf<JSONArray>()
                if (epData.isNotBlank()) {
                    runCatching {
                        val links = Cs3Host.fetchLinks(
                            this, cs3.optString("pluginId"), cs3.optString("pluginName"),
                            cs3.optString("provider"), epData,
                        )
                        val seen = HashSet<String>()
                        for (j in 0 until links.length()) {
                            val l = links.optJSONObject(j) ?: continue
                            val directUrl = l.optString("url", "").trim()
                            if ((!directUrl.startsWith("http://") &&
                                    !directUrl.startsWith("https://")) ||
                                isLandingPageUrl(directUrl) || !seen.add(directUrl)
                            ) continue
                            val lbl = l.optString("name", cs3.optString("provider"))
                                .replace(Regex("\\s+"), " ").trim().take(300)
                            val sub = (if (l.optInt("quality") > 0) "${l.optInt("quality")}p · " else "") +
                                l.optString("source", "")
                            val srcRow = JSONArray().put(lbl).put(sub.trim().take(500)).put(directUrl).put(0)
                            val hdrs = JSONObject()
                            l.optJSONObject("headers")?.let { h ->
                                h.keys().forEach { k -> hdrs.put(k, h.optString(k)) }
                            }
                            val referer = l.optString("referer", "")
                            if (referer.isNotBlank() && !hdrs.has("Referer")) hdrs.put("Referer", referer)
                            if (hdrs.length() > 0) srcRow.put(hdrs)
                            rows.add(srcRow)
                            if (rows.size >= 60) break
                        }
                    }
                }
                if (destroyed || reqGen != episodeFetchGen) return@Thread
                val foundSources = JSONArray()
                rows.forEach { foundSources.put(it) }
                val firstUrl = rows.firstOrNull()?.optString(2).orEmpty()
                val chosenUrl = if (rememberedUrl.isNotBlank() &&
                    rows.any { it.optString(2) == rememberedUrl }) rememberedUrl else firstUrl
                handler.post {
                    if (destroyed || reqGen != episodeFetchGen) return@post
                    if (chosenUrl.isBlank()) {
                        isBuffering = false
                        playbackStopped = true
                        evalJs("UI.buffering(false)")
                        showFreezeFrame()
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
                    streamHeadersJson = rows.firstOrNull { it.optString(2) == chosenUrl }
                        ?.optJSONObject(4)?.toString().orEmpty()
                    PlayerPrefs.recordLaunch(this, streamKey, streamTitle, streamPoster, streamUrl, activeSourceLabel())
                    lastPositionMs = 0L
                    lastDurationMs = 0L
                    failedEngines.clear()
                    triedSourceUrls.clear()
                    triedSourceUrls.add(chosenUrl)
                    mpvRetryCount = 0
                    mpvRetryAtPosMs = -1L
                    pendingResumeMs = PlayerPrefs.getPositionMs(this, streamKey)
                    userPaused = false
                    realFrameShown = false
                    loadPosterFreeze(nextThumb, replaceExisting = true)
                    evalJs("UI.setup(${buildSetupConfig()})")
                    startPlayback(pendingResumeMs)
                }
                return@Thread
            }
            // Fetch every addon in parallel: sequential fetching
            // meant one slow addon (8s connect + 12s read timeout)
            // stalled the whole episode switch. Results merge back
            // in addon order, so picking stays deterministic.
            val perAddon = arrayOfNulls<MutableList<JSONArray>>(addonsSnapshot.length())
            val workers = (0 until addonsSnapshot.length()).map { i ->
                Thread {
                    val rows = mutableListOf<JSONArray>()
                    perAddon[i] = rows
                    val ad = addonsSnapshot.optJSONObject(i) ?: return@Thread
                    val adName = ad.optString("name", "Addon")
                    val baseUrl = ad.optString("baseUrl", "").trimEnd('/')
                    if (baseUrl.isBlank()) return@Thread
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
                                val st = streams.optJSONObject(j) ?: continue
                                val directUrl = st.optString("url", "").trim()
                                if ((!directUrl.startsWith("http://") &&
                                        !directUrl.startsWith("https://") &&
                                        !directUrl.startsWith("rtsp://")) ||
                                    isLandingPageUrl(directUrl)
                                ) continue
                                val lbl = st.optString("name", adName)
                                    .replace(Regex("\\s+"), " ").trim().take(80)
                                val sub = st.optString(
                                    "title", st.optString("description", adName),
                                ).replace(Regex("\\s+"), " ").trim().take(120)
                                val srcRow = JSONArray().put(lbl).put(sub).put(directUrl).put(0)
                                st.optJSONObject("behaviorHints")
                                    ?.optJSONObject("proxyHeaders")
                                    ?.optJSONObject("request")?.let {
                                        if (it.length() > 0) srcRow.put(it)
                                    }
                                rows.add(srcRow)
                            }
                            if (rows.isNotEmpty()) break
                        } catch (_: Throwable) {
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
            workers.forEach { try { it.join() } catch (_: Throwable) {} }
            if (destroyed || reqGen != episodeFetchGen) return@Thread
            val foundSources = JSONArray()
            val seenUrls = HashSet<String>()
            var firstUrl = ""
            for (rows in perAddon) {
                if (rows == null) continue
                for (srcRow in rows) {
                    val directUrl = srcRow.optString(2)
                    if (!seenUrls.add(directUrl)) continue
                    if (firstUrl.isBlank()) firstUrl = directUrl
                    foundSources.put(srcRow)
                    if (foundSources.length() >= 60) break
                }
                if (foundSources.length() >= 60) break
            }

            // Prefer remembered last-used link if present for this episode!
            val chosenUrl = if (rememberedUrl.isNotBlank() && seenUrls.contains(rememberedUrl)) rememberedUrl else firstUrl

            handler.post {
                if (destroyed || reqGen != episodeFetchGen) return@post
                if (chosenUrl.isBlank()) {
                    plog("episode switch: no direct streams found S$nextSeason E$nextEp")
                    isBuffering = false
                    playbackStopped = true
                    evalJs("UI.buffering(false)")
                    showFreezeFrame()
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
                plog("episode switch: sources=${foundSources.length()} chosen=${PlayerLogs.safeUrl(chosenUrl)}")
                PlayerPrefs.recordLaunch(this, streamKey, streamTitle, streamPoster, streamUrl, activeSourceLabel())
                lastPositionMs = 0L
                lastDurationMs = 0L
                failedEngines.clear()
                triedSourceUrls.clear()
                triedSourceUrls.add(chosenUrl)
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
            plog("source switch label=${row.optString(0).take(60)} source=${PlayerLogs.safeUrl(nextUrl)} resumeMs=$resume")
            streamUrl = nextUrl
            lastDurationMs = 0L
            streamHeadersJson = row.optJSONObject(4)?.toString().orEmpty()
            markActiveSourceInJson(nextUrl)
            // Last link is saved when the source actually
            // starts (onPlaybackReadyCommon), not on pick, so a
            // dead manual pick is not remembered as the best.
            saveCurrentProgress()
            failedEngines.clear()
            triedSourceUrls.clear()
            triedSourceUrls.add(nextUrl)
            mpvRetryCount = 0
            mpvRetryAtPosMs = -1L
            // Manual source change = play karo (KING 2026-12-22):
            // pause state purane source ki thi, nayi link khud chalegi.
            userPaused = false
            startPlayback(if (lastDurationMs > 0L) min(resume, lastDurationMs) else resume, activeEngine)
            // Pakka play: nayi link load hote hi pause hatao
            // (KING 2026-12-22 manual change par play nahi hota tha).
            for (delayMs in longArrayOf(600L, 2_000L, 4_000L)) {
                handler.postDelayed({
                    if (destroyed || userPaused) return@postDelayed
                    plog("source switch force play delay=$delayMs engine=$activeEngine")
                    when {
                        activeEngine == PlayerPrefs.ENGINE_MPV2 -> if (mpv2Active) mpv2Exec { it.setPropertyBoolean("pause", false) }
                        isExoFamily(activeEngine) -> exoPlayer?.play()
                        mpvActive -> mpvExec { it.setPropertyBoolean("pause", false) }
                    }
                    sendState()
                }, delayMs)
            }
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
