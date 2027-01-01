package com.strembox.app

import android.animation.ValueAnimator
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.content.pm.ActivityInfo
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.net.Uri
import android.os.Looper
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import dev.jdtech.mpv.MPVLib
import androidx.media3.common.C
import androidx.media3.common.Player as ExoPlayerState
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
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
        const val EXTRA_LOGO = "logo"
        const val EXTRA_HEADERS = "headers"
        const val EXTRA_EPISODES_TOKEN = "episodes_token"
        const val EXTRA_RESUME_MS = "resume_ms"

        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        // Launch episodes travel through a file, not a
        // static map: the player runs in its own process
        // (KING 2026-12-23), so a companion-object cache
        // written by the home process is invisible there
        // and the episode panel/switch would come up
        // empty. The intent still carries only the token
        // (episodes JSON can be far too big for a Binder
        // transaction). Keep the newest few launches.
        private fun launchEpisodesDir(ctx: Context): java.io.File =
            java.io.File(ctx.filesDir, "launch-episodes").apply { mkdirs() }

        private val mpvCacheSeq = java.util.concurrent.atomic.AtomicInteger(0)
        private val activeMpvCacheDirs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun storeLaunchEpisodes(ctx: Context, key: String, json: String): String {
            val token = "${System.currentTimeMillis()}_${key.hashCode()}"
            try {
                val dir = launchEpisodesDir(ctx)
                java.io.File(dir, "$token.json").writeText(json)
                dir.listFiles()
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(4)
                    ?.forEach { runCatching { it.delete() } }
            } catch (_: Throwable) {
            }
            return token
        }

        private fun getLaunchEpisodes(ctx: Context, token: String): String {
            if (token.isBlank()) return ""
            val safe = token.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return try {
                val f = java.io.File(launchEpisodesDir(ctx), "$safe.json")
                if (f.isFile) f.readText() else ""
            } catch (_: Throwable) {
                ""
            }
        }

    }

    private lateinit var root: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var mpvSurface: SurfaceView
    private lateinit var freezeView: ImageView
    private lateinit var subtitleView: SubtitleView
    // Second engine (KING 2026-12-27): Exo + NextLib.
    // MPV stays the default; this is read once per session
    // from the Settings pick. The mpv* state fields below
    // (active/loaded/first-frame/cache/display) are the
    // shared engine state both engines report into, so
    // overlay, seek, progress and reconnect stay one path.
    private var engineExo = false
    private var exo: ExoEngine? = null
    private var exoAudioRefs: List<Pair<Tracks.Group, Int>> = emptyList()
    private var exoSubRefs: List<Pair<Tracks.Group, Int>> = emptyList()
    private var exoVideoRefs: List<Pair<Tracks.Group, Int>> = emptyList()
    private lateinit var overlay: NativePlayerOverlay

    // Loading starting frame (KING 2026-12-23): blurred
    // poster + breathing logo before the first real frame,
    // plain dark + logo when there is no poster. Once a
    // real frame has shown, loading sits on that frame and
    // the poster never comes back.
    private var lastKnownVideoRatio = 0f
    private var realFrameShown = false
    private var posterBitmap: Bitmap? = null
    private var posterBitmapUrl = ""
    private var posterLoadGen = 0
    private var freezeFading = false
    private var posterFadeAnimator: ValueAnimator? = null
    // Last surface size sent to mpv: re-sending the same size
    // reconfigures the VO and the frame jumps (KING 2026-12-23).
    @Volatile private var lastSurfaceSize = ""
    private var controlsVisible = true

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null

    private var streamKey = ""
    private var streamUrl = ""
    private var streamTitle = ""
    private var sourcesJson = "[]"
    private var imdbId = ""
    private var streamPoster = ""
    private var streamLogo = ""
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
    @Volatile private var switchingEpisode = false

    @Volatile private var playbackGeneration = 0
    private var playbackStopped = false
    @Volatile private var activeTorrentHttpUrl: String? = null
    @Volatile private var torrentWaitingMeta = false
    @Volatile private var chapters: List<Pair<String, Double>> = emptyList()
    // Sources already tried in this title/episode session. When
    // playback fails before the first frame, the source itself
    // is dead (log 2026-12-21: hubcloud landing page,
    // "unrecognized file format"), so the player moves to the
    // next untried source instead of reconnect-looping on it.
    private val triedSourceUrls = mutableSetOf<String>()
    private var lastSelectedSourceIdx = -1
    private var triedZeroRestart = false
    @Volatile private var userPaused = false
    // Paused by a transient audio-focus loss (call/other app):
    // resume on gain, unlike a user pause.
    @Volatile private var focusPaused = false
    @Volatile private var lastPosAdvanceAtMs = 0L
    @Volatile private var lastPosAdvancePosMs = -1L
    @Volatile private var watchdogGen = -1
    private var failedEpisodeIdx = -1
    // sendState source lookup cache: parsing sourcesJson on
    // every 500ms tick was pure churn.
    private var cachedSourcesRef: String? = null
    private var cachedSourceUrl: String? = null
    private var cachedSourceIndex = -1
    private var cachedSourceLabel = ""
    private var wasPlayingBeforePause = false
    private var lastProgressSaveAtMs = 0L
    private var mpvRetryCount = 0
    private var mpvRetryAtPosMs = -1L
    private var overlayReady = false
    private var formatMode = 0
    private var muted = false
    private var lastVolumePct = 50
    private var currentSpeed = 1.0f
    @Volatile private var lastPositionMs = 0L
    @Volatile private var playbackStartedAtMs = 0L
    @Volatile private var lastDurationMs = 0L
    // One seek state for every seek path (seekbar, double
    // tap, transport, horizontal drag, skip chapter,
    // earbuds, resume, source/episode/quality/decoder
    // switch, reconnect, recovery): lastPositionMs +
    // lastDurationMs above are the only truth, and while a
    // seek is pending its target is remembered here so a
    // stale pre-seek time-pos event cannot revert the
    // position another path just seeked to.
    @Volatile private var seekPendingTargetMs = -1L
    @Volatile private var seekPendingFromMs = 0L
    @Volatile private var seekPendingAtMs = 0L
    // Progress-save order: a queued async save from before
    // a seek must never overwrite the seek's own save.
    private val progressSaveSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var isBuffering = true
    private var hasReportedStart = false
    private var pendingResumeMs = 0L
    private var panelOpen = false
    private var screenLocked = false
    // Pinch zoom/pan truth lives native too: an overlay
    // recreated after renderer death must restore it in
    // setup, or JS restarts at 100% and the next pinch
    // snaps the scaled video back.
    private var zoomScale = 1f
    private var panXFrac = 0f
    private var panYFrac = 0f
    // Subtitle timing/appearance from the player panels: the
    // Timing button never showed (no timing in state) and
    // Appearance only styled external cues, so both were
    // dead for embedded tracks. Native owns the values and
    // applies them to mpv.
    private var subDelaySec = 0.0
    private var subStyleSize = 1.0
    private var subStyleColor = 0xFFFFFF
    private var subStyleOpacity = 1.0
    private var subStyleBox = 0x000000
    private var subStyleAlpha = 0.0
    private var subStyleEdge = 1
    // Smooth playback (KING 2026-12-23): video fps drives the
    // surface frame-rate hint so the display refresh matches
    // the content instead of juddering against it.
    @Volatile private var mpvVideoFps = 0.0
    private var lastTickSendAtMs = 0L
    private var lastMemLogAtMs = 0L
    private var lastMemShedAtMs = 0L
    // Seek-fail recovery guard: armed by a user seek and by
    // every loadfile start seek (resume/source/episode
    // switch), because a resume range request can fail the
    // same way a user seek can (KING log 2026-12-26 resume
    // HTTP 429 jumped position to end, no recovery ran).
    @Volatile private var lastUserSeekAtMs = 0L
    @Volatile private var lastUserSeekTargetMs = -1L
    @Volatile private var seekRecoveryForSeekAtMs = 0L
    // Consecutive recovery reloads for one seek chain; the
    // reload re-arms the guard, so this cap is what stops a
    // permanently rate-limited host looping reloads forever.
    @Volatile private var seekRecoveryStreak = 0
    @Volatile private var mpvLastHttpErrorAtMs = 0L
    @Volatile private var mpvLastHttpErrorCode = 0
    // Far-seek coalesce + 429 streak (KING log 2026-12-26):
    // rapid far seeks each fired a range request and the
    // host answered 429, then recovery reload waited only
    // 1.5s inside the same rate-limit window.
    private var pendingFarSeek: Runnable? = null
    @Volatile private var seek429Streak = 0
    @Volatile private var seek429LastAtMs = 0L
    private lateinit var backCallback: OnBackPressedCallback
    @Volatile private var destroyed = false

    // Subtitle choice for this player session: null = OFF (the
    // default, KING 2026-12-21). Playback may never auto-show
    // a subtitle; only a panel pick sets a label, and that
    // label then sticks across source/episode switches.
    @Volatile private var subChoiceLabel: String? = null
    // Manual audio pick sticks across source/episode switches;
    // with no pick, Hindi auto-selects (KING 2026-12-23).
    @Volatile private var audioChoiceLabel: String? = null

    // The one player: MPV (Stremio's libmpv-android fork, as
    // ported, original native lib names). Every
    // call into it is serialized on this single-thread executor
    // so surface attach/detach, loadfile and property writes can
    // never race each other.
    // Lazy: an Exo session never touches this, so the
    // libmpv executor/thread never even exists there.
    private val mpvExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "StremBoxLibmpv").apply { isDaemon = true }
        }
    }
    private val progressExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StremBoxProgressSave").apply { isDaemon = true }
    }
    @Volatile private var mpv: MPVLib? = null
    // HW+ uses zero-copy vo=mediacodec_embed; Auto/HW/SW use vo=gpu
    // (OpenGL ES) for full zoom/aspect/subtitle compatibility.
    @Volatile private var mpvVo = "gpu"
    @Volatile private var mpvDemuxCapMiB = 256
    @Volatile private var mpvDemuxBackMiB = 16
    @Volatile private var capped4kGen = -1
    @Volatile private var mpvActive = false
    @Volatile private var mpvActiveGen = -1
    @Volatile private var mpvSurfaceReady = false
    @Volatile private var mpvSurfaceAttached = false
    @Volatile private var mpvFileLoaded = false
    @Volatile private var mpvStartFileSeen = false
    @Volatile private var mpvFirstFrameRendered = false
    // -1 = none; 0 is a real seek-to-start target.
    @Volatile private var mpvPendingSeekMs = -1L
    @Volatile private var mpvStartTimeApplied = false
    @Volatile private var mpvHwdecCurrent: String? = null
    @Volatile private var mpvDisplayW = 0
    @Volatile private var mpvDisplayH = 0
    @Volatile private var mpvVideoRotation = 0
    @Volatile private var mpvCacheTimeMs = 0L
    @Volatile private var netSpeedBps = 0L
    @Volatile private var mpvPendingUrl = ""
    @Volatile private var mpvLastErrorLog: String? = null
    private var mpvAudioTracks: List<MpvTrackChoice> = emptyList()
    private var mpvSubTracks: List<MpvTrackChoice> = emptyList()
    private var mpvVideoTracks: List<MpvTrackChoice> = emptyList()
    private var mpvQualityAuto = true
    // HLS quality choice (KING 2026-12-23): ffmpeg's HLS
    // demuxer exposes only the one selected variant as a
    // video track, so mpv track-list never carries the other
    // heights and the Quality button stayed hidden on every
    // quality-selection link. The master playlist is parsed
    // here instead; a pick loads that variant playlist at
    // the same position, Auto reloads the master.
    private data class HlsVariant(val height: Int, val bandwidth: Long, val url: String)
    @Volatile private var hlsVariants: List<HlsVariant> = emptyList()
    @Volatile private var hlsMasterUrl = ""
    @Volatile private var hlsPickedHeight = 0
    @Volatile private var qualityLoadUrl: String? = null
    @Volatile private var mpvSurroundBoost = false

    private fun mpvExec(block: (MPVLib) -> Unit) {
        // Engine isolation (KING 2026-12-27): Exo selected
        // means MPV totally sleeps -- no libmpv load, no
        // MPV code, not even the executor thread. Every
        // MPV call funnels through here or
        // attachMpvSurfaceAndLoad, both guarded.
        if (engineExo) return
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

    private data class MpvTrackChoice(
        val id: Int,
        val label: String,
        val selected: Boolean,
        val height: Int = 0,
        val lang: String = "",
        val title: String = "",
        val channels: Int = 0,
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
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                android.app.Activity.OVERRIDE_TRANSITION_CLOSE,
                R.anim.player_fade_in,
                R.anim.player_fade_out,
            )
        }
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
        streamLogo = intent.getStringExtra(EXTRA_LOGO).orEmpty()
        streamHeadersJson = intent.getStringExtra(EXTRA_HEADERS).orEmpty()
        parseEpisodesData(getLaunchEpisodes(this, intent.getStringExtra(EXTRA_EPISODES_TOKEN).orEmpty()))

        engineExo = PlayerPrefs.getPlayerEngine(this) == PlayerPrefs.ENGINE_EXO
        PlayerLogs.init(this)
        // CS3 logs go to App Logs now (KING 2026-12-24:
        // Player Logs only player), including the episode-
        // switch link fetch that runs in this process.
        AppLogs.init(this)
        // CS3 episode-switch link fetch loads the plugin in
        // this process; give plugins the player activity
        // as their host activity (toasts/settings), the
        // same attach the home process does.
        Cs3Host.attach(this)
        triedSourceUrls.add(streamUrl)
        if (streamUrl.isBlank()) {
            PlayerLogs.log("APP", "player opened with blank stream url, finishing")
            finish()
            return
        }

        // Prefer PlayerPrefs whenever an entry exists so a backward seek
        // is never jumped forward by a stale intent EXTRA_RESUME_MS.
        pendingResumeMs = if (PlayerPrefs.hasProgress(this, streamKey)) {
            PlayerPrefs.getPositionMs(this, streamKey)
        } else {
            intent.getLongExtra(EXTRA_RESUME_MS, 0L)
        }
        PlayerLogs.log(
            "APP",
            "session start title=\"${streamTitle.take(80)}\" source=${PlayerLogs.safeUrl(streamUrl)} " +
                "resumeMs=$pendingResumeMs player=${if (engineExo) "EXO" else "MPV"} " +
                "headers=${parseStreamHeaders(streamHeadersJson).size} episode=S$curSeason E$curEpisode",
        )
        buildViews()
        loadPosterFreeze()
        applyImmersive()
        setupMediaSession()
        PlayerKeepAliveService.start(this, streamTitle)
        startPlayback(pendingResumeMs)
        startTicker()

        // Predictive back (KING 2026-12-23): an always-enabled
        // callback blocks the system predictive preview, so the
        // swipe sat still and the player vanished at commit.
        // The callback is now enabled only while a panel is
        // open or the screen is locked (back must close/unlock,
        // not exit); otherwise the system runs its own smooth
        // predictive transition to home. Exit still saves:
        // onPause pauses + saves progress, onStop saves again,
        // and both log with finishing=true, so the evidence
        // trail the always-on callback protected stays.
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                try {
                    if (overlayReady && overlay.handleBack()) {
                        // Handled inside native overlay (close sheet / unlock)
                    } else {
                        plog("system back")
                        saveProgressAndFinish()
                    }
                } catch (t: Throwable) {
                    plog("system back failed, finishing anyway: ${t.message}")
                    try { finish() } catch (_: Throwable) {}
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    // Ask the display to run at a refresh matching the video
    // fps (24/25/30 content on a 120Hz panel judders when the
    // panel stays at an unrelated rate). Hint only: the system
    // picks the closest mode it has.
    private fun applySurfaceFrameRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val fps = mpvVideoFps
        if (fps !in 10.0..120.0 || !::mpvSurface.isInitialized) return
        try {
            val surface = mpvSurface.holder.surface
            if (surface?.isValid == true) {
                surface.setFrameRate(
                    fps.toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                )
            }
        } catch (_: Throwable) {
        }
    }

    // Render-size cap: gfx stayed 107-114MB flat through
    // playback and the vendor killer still landed at PSS
    // 240MB with avail ~2GB (KING log 2026-12-23 21:24,
    // ninth oom_kill) -- the kill is not PSS-driven, the
    // graphics pool is the lever left. The panel is
    // 2400x1080, so every swapchain/HWUI buffer is a
    // 10.4MB full-screen texture; rendering at a 1920
    // long edge (same aspect, SurfaceFlinger upscales)
    // cuts each buffer ~36% with no UI change -- the
    // native overlay stays full resolution.
    private fun renderSize(w: Int, h: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return w to h
        val scale = minOf(1f, 1920f / maxOf(w, h))
        if (scale >= 1f) return w to h
        return (w * scale).toInt().coerceAtLeast(2) to
            (h * scale).toInt().coerceAtLeast(2)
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
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
                if (r - l != orr - ol || b - t != ob - ot) {
                    val (rw, rh) = renderSize(r - l, b - t)
                    if (rw > 0 && rh > 0) holder.setFixedSize(rw, rh)
                }
            }
            holder.addCallback(
                object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        mpvSurfaceReady = true
                        applySurfaceFrameRate()
                        if (!engineExo && mpvActive && holder.surface?.isValid == true) {
                            val (rw, rh) = renderSize(width, height)
                            attachMpvSurfaceAndLoad(holder.surface, rw, rh)
                        }
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        if (engineExo) {
                            applyExoSurfaceLayout()
                        } else if (mpvActive && mpvSurfaceAttached && width > 0 && height > 0) {
                            val (rw, rh) = renderSize(width, height)
                            if (sendSurfaceSize(rw, rh)) applyMpvAspect()
                        }
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        mpvSurfaceReady = false
                        if (engineExo) return
                        // Detach resets the sent size: a recreated
                        // surface at the same size still needs
                        // android-surface-size resent.
                        lastSurfaceSize = ""
                        mpvExec { m ->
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
                        }
                    }
                },
            )
        }
        videoContainer.addView(mpvSurface)

        overlay = NativePlayerOverlay(this) { cmd, value ->
            try {
                handleCommand(cmd, value)
            } catch (t: Throwable) {
                playerErrorToast(cmd, t)
            }
        }

        // Freeze frame sits above the video but below the native overlay,
        // so the loading logo and controls always draw over it.
        freezeView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            // Blurred poster fills the screen, cropped like a
            // backdrop; pure black stays behind it for the
            // no-poster case and the fade-in (no grey frame
            // at play start, KING 2026-12-23).
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
            visibility = View.VISIBLE
        }

        root.addView(
            videoContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(freezeView)
        // Exo renders subtitles as cues (MPV draws its own
        // into the video). Engine isolation (KING
        // 2026-12-27): MPV selected means Exo totally
        // sleeps, so the Media3 SubtitleView is not even
        // created in an MPV session; every use is already
        // ::subtitleView.isInitialized-guarded.
        if (engineExo) {
            subtitleView = SubtitleView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                visibility = View.VISIBLE
                setUserDefaultStyle()
                setUserDefaultTextSize()
            }
            root.addView(subtitleView)
        }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
        handler.post { if (!destroyed) handleCommand("ready", 0.0) }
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
        // Fixed px box sized in portrait must not stick in
        // landscape: reset to full container, then recompute
        // aspect once the new bounds are laid out.
        if (::mpvSurface.isInitialized) {
            mpvSurface.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        root.post {
            if (engineExo) applyExoSurfaceLayout()
            if (!engineExo && mpvActive && mpvSurface.width > 0 && mpvSurface.height > 0) {
                val (w, h) = renderSize(mpvSurface.width, mpvSurface.height)
                if (sendSurfaceSize(w, h)) applyMpvAspect()
            }
            syncFreezeFrame()
            // Pan translation is px from a fraction: rotation
            // changes the size it must be recomputed from.
            applyZoom()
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


    // Player Logs (Settings > Player Logs): every playback
    // event with the tracked position/duration at that moment,
    // so a failure is evidence, not a guess. URLs go through
    // PlayerLogs.safeUrl; headers/tokens are never logged.
    private fun plog(message: String) {
        // Separate player identity (KING 2026-12-27): Exo
        // session lines are [EXO], MPV session lines [MPV] --
        // the tag follows the running engine, never hardcoded.
        PlayerLogs.log(
            if (engineExo) "EXO" else "MPV",
            "$message posMs=$lastPositionMs durMs=$lastDurationMs",
        )
    }

    private fun captureCurrentPosition(): Long {
        // Position/duration come from observed properties; no
        // synchronous mpv call here, so this cannot race the
        // executor. Exo polls on the main thread instead.
        if (engineExo) exoPoll()
        return lastPositionMs
    }

    private fun firstFrameRendered(): Boolean = mpvFirstFrameRendered

    private var audioFocusRequest: AudioFocusRequest? = null

    // Earbuds/headset controls (KING 2026-12-23): there was
    // no MediaSession at all, so Bluetooth/wired earbud taps
    // had nowhere to land and the player never reacted.
    // Audio focus alone does not receive media buttons.
    private var mediaSession: MediaSession? = null
    private var lastNotifKey = ""
    private var noisyReceiver: BroadcastReceiver? = null
    @Volatile private var activityPaused = false
    private var sessionMetaKey = ""

    private fun setupMediaSession() {
        try {
            val session = MediaSession(this, "StremBoxPlayer")
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    handler.post { plog("earbuds play"); handleCommand("play", 0.0) }
                }

                override fun onPause() {
                    handler.post { plog("earbuds pause"); handleCommand("pause", 0.0) }
                }

                override fun onStop() {
                    // Earbuds stop = pause here; closing the
                    // player stays a deliberate on-screen/back
                    // action only.
                    handler.post { plog("earbuds stop"); handleCommand("pause", 0.0) }
                }

                override fun onSeekTo(pos: Long) {
                    handler.post {
                        plog("earbuds seek posMs=$pos")
                        handleCommand("seek", max(0L, pos) / 1000.0)
                    }
                }

                override fun onFastForward() {
                    handler.post {
                        handleCommand("seek", (lastPositionMs + 10_000L) / 1000.0)
                    }
                }

                override fun onRewind() {
                    handler.post {
                        handleCommand("seek", max(0L, lastPositionMs - 10_000L) / 1000.0)
                    }
                }

                override fun onSkipToNext() {
                    handler.post { plog("earbuds next"); skipEpisodeBy(1) }
                }

                override fun onSkipToPrevious() {
                    handler.post { plog("earbuds previous"); skipEpisodeBy(-1) }
                }

                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(
                            Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (event != null && handleMediaKey(event)) return true
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            }, handler)
            session.isActive = true
            mediaSession = session
            // Hand the token + transport actions to the
            // playback notification (KING 2026-12-27):
            // MediaStyle tied to this session is the
            // normal-player signal the generic FGS
            // notification never gave the system.
            PlayerKeepAliveService.sessionToken = session.sessionToken
            PlayerKeepAliveService.actionHandler = { action ->
                handler.post {
                    plog("notification $action")
                    when (action) {
                        "play" -> handleCommand("play", 0.0)
                        "pause" -> handleCommand("pause", 0.0)
                        "next" -> skipEpisodeBy(1)
                        "previous" -> skipEpisodeBy(-1)
                    }
                }
            }
            updateMediaSessionState()
        } catch (_: Throwable) {
        }
        // Earbuds unplugged/disconnected: pause instead of
        // blasting the phone speaker (normal player rule).
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                        !userPaused && mpvActive) {
                        plog("earbuds disconnected, pausing")
                        handleCommand("pause", 0.0)
                    }
                }
            }
            registerReceiver(
                receiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            )
            noisyReceiver = receiver
        } catch (_: Throwable) {
        }
    }

    private fun skipEpisodeBy(delta: Int) {
        if (episodesArray.length() == 0) {
            // Movie: next/previous earbud taps seek like
            // fast-forward/rewind instead of doing nothing.
            val target = if (delta > 0) lastPositionMs + 10_000L
            else max(0L, lastPositionMs - 10_000L)
            handleCommand("seek", target / 1000.0)
            return
        }
        var curIdx = -1
        for (i in 0 until episodesArray.length()) {
            val row = episodesArray.optJSONArray(i) ?: continue
            if (row.optInt(0, 1) == curSeason && row.optInt(1, 0) == curEpisode) {
                curIdx = i
                break
            }
        }
        if (curIdx < 0) return
        switchEpisode(curIdx + delta)
    }

    private fun handleMediaKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> handleCommand("play", 0.0)
            KeyEvent.KEYCODE_MEDIA_PAUSE -> handleCommand("pause", 0.0)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (userPaused || focusPaused || activityPaused) {
                    handleCommand("play", 0.0)
                } else {
                    handleCommand("pause", 0.0)
                }
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> handleCommand("pause", 0.0)
            KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisodeBy(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisodeBy(-1)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                handleCommand("seek", (lastPositionMs + 10_000L) / 1000.0)
            KeyEvent.KEYCODE_MEDIA_REWIND ->
                handleCommand("seek", max(0L, lastPositionMs - 10_000L) / 1000.0)
            else -> return false
        }
        plog("earbuds key ${event.keyCode}")
        return true
    }

    private fun updateMediaSessionState() {
        val session = mediaSession ?: return
        try {
            val metaKey = streamTitle + "|" + lastDurationMs
            if (metaKey != sessionMetaKey) {
                sessionMetaKey = metaKey
                session.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, streamTitle)
                        .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, streamTitle)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, max(0L, lastDurationMs))
                        .build(),
                )
            }
            val paused = userPaused || focusPaused || activityPaused
            val state = when {
                playbackStopped -> PlaybackState.STATE_STOPPED
                paused -> PlaybackState.STATE_PAUSED
                isBuffering || !hasReportedStart -> PlaybackState.STATE_BUFFERING
                else -> PlaybackState.STATE_PLAYING
            }
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_STOP or
                            PlaybackState.ACTION_SEEK_TO or
                            PlaybackState.ACTION_FAST_FORWARD or
                            PlaybackState.ACTION_REWIND or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS,
                    )
                    .setState(
                        state,
                        if (lastDurationMs > 0L) {
                            max(0L, lastPositionMs).coerceAtMost(lastDurationMs)
                        } else {
                            max(0L, lastPositionMs)
                        },
                        currentSpeed,
                    )
                    .build(),
            )
            // Keep the MediaStyle notification and the
            // wake/Wi-Fi locks in step with the session
            // state, only on an actual change (this runs
            // on every ticker sendState).
            val playing = state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
            val notifKey = "$playing|$streamTitle"
            if (notifKey != lastNotifKey) {
                lastNotifKey = notifKey
                PlayerKeepAliveService.update(this, streamTitle, playing)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseMediaSession() {
        try {
            noisyReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {
        }
        noisyReceiver = null
        PlayerKeepAliveService.sessionToken = null
        PlayerKeepAliveService.actionHandler = null
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {
        }
        mediaSession = null
    }

    // Other apps (YouTube etc.) must stop when StremBox plays
    // (KING 2026-12-22): request audio focus on every start.
    private fun requestAudioFocus() {
        // Same request object reused (KING 2026-12-22): a new
        // request sent LOSS to the old one and paused playback
        // on source change. But re-request with that same
        // object on every play: after another app took focus,
        // the stale object alone never won it back.
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            var req = audioFocusRequest
            if (req == null) {
                val attrs = AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener { change ->
                        handler.post {
                            when (change) {
                                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                                    if (!userPaused && mpvActive) {
                                        focusPaused = true
                                        engineSetPaused(true)
                                        overlayBuffering(false)
                                        sendState()
                                    }
                                }
                                AudioManager.AUDIOFOCUS_LOSS -> {
                                    if (!userPaused && mpvActive) {
                                        focusPaused = false
                                        userPaused = true
                                        engineSetPaused(true)
                                        overlayBuffering(false)
                                        sendState()
                                    }
                                }
                                AudioManager.AUDIOFOCUS_GAIN -> {
                                    if (focusPaused && !userPaused && mpvActive) {
                                        focusPaused = false
                                        engineSetPaused(false)
                                        sendState()
                                    }
                                }
                            }
                        }
                    }
                    .build()
                audioFocusRequest = req
            }
            // Diagnostic only (KING 2026-12-27): log the
            // request result (1=granted, 0=failed,
            // 2=delayed); it was never checked before.
            val result = am.requestAudioFocus(req)
            PlayerLogs.log("APP", "audio focus result=$result")
        } catch (_: Throwable) {}
    }

    private fun abandonAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (_: Throwable) {}
        audioFocusRequest = null
    }

    private fun startPlayback(seekToMs: Long, seekRecoveryReload: Boolean = false) {
        if (destroyed) return
        // A coalesced far seek must not land on the new
        // source after a switch/reconnect.
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        requestAudioFocus()
        // Clamp into the known duration, never restart at 0:
        // a seek/resume near the end (or past a shorter
        // cut's end) must keep its remembered position.
        val safeSeek = if (lastDurationMs > 4_000L) {
            max(0L, seekToMs).coerceAtMost(lastDurationMs - 2_000L)
        } else {
            max(0L, seekToMs)
        }
        // Restart (source switch, reconnect, retry): keep the
        // live MPV instance and its surface and just load the
        // new stream, like normal players. Full teardown here
        // (surface detach + vo re-init) was the visible jerk
        // and the slow reconnect on every switch.
        val sameLive = mpvActive && (mpv != null || exo?.isAlive == true)
        if (!sameLive) stopPlayback() else {
            playbackGeneration++
            captureFreezeNow()
            showFreezeFrame()
        }
        val gen = playbackGeneration
        if (TorrentEngine.isMagnet(streamUrl)) {
            val readyProxy = TorrentEngine.activeProxyUrlFor(streamUrl)
            if (readyProxy != null) {
                activeTorrentHttpUrl = readyProxy
                torrentWaitingMeta = false
            } else {
                activeTorrentHttpUrl = null
                torrentWaitingMeta = true
                hlsMasterUrl = streamUrl
                hlsVariants = emptyList()
                hlsPickedHeight = 0
                qualityLoadUrl = null
                lastPositionMs = safeSeek
                lastDurationMs = 0L
                mpvCacheTimeMs = 0L
                netSpeedBps = 0L
                isBuffering = true
                hasReportedStart = false
                chapters = emptyList()
                playbackStopped = false
                playbackStartedAtMs = System.currentTimeMillis()
                lastPosAdvanceAtMs = playbackStartedAtMs
                lastPosAdvancePosMs = -1L
                plog("start torrent gen=$gen seekMs=$safeSeek")
                overlayBuffering(!userPaused)
                showFreezeFrame()
                sendState()
                var lastToastAt = 0L
                TorrentEngine.start(
                    applicationContext,
                    streamUrl,
                    onStatus = { msg ->
                        val now = System.currentTimeMillis()
                        if (now - lastToastAt >= 2500L) {
                            lastToastAt = now
                            val safe = msg.replace("'", "")
                            handler.post {
                                if (!destroyed && gen == playbackGeneration) {
                                    overlayToast(safe)
                                }
                            }
                        }
                    },
                    onReady = { localUrl ->
                        handler.post {
                            if (destroyed || gen != playbackGeneration) return@post
                            torrentWaitingMeta = false
                            activeTorrentHttpUrl = localUrl
                            playbackStartedAtMs = System.currentTimeMillis()
                            lastPosAdvanceAtMs = playbackStartedAtMs
                            plog("torrent proxy ready gen=$gen")
                            // A seek made while waiting for
                            // metadata is the remembered
                            // position, not the original one.
                            startEngine(lastPositionMs, gen, seekRecoveryReload)
                            sendState()
                        }
                    },
                    onError = { err ->
                        handler.post {
                            if (destroyed || gen != playbackGeneration) return@post
                            torrentWaitingMeta = false
                            activeTorrentHttpUrl = null
                            plog("torrent error gen=$gen: $err")
                            val safe = err.replace("'", "").take(64)
                            if (!tryNextSource(lastPositionMs, gen)) {
                                overlayToast(safe)
                                isBuffering = false
                                playbackStopped = true
                                overlayBuffering(false)
                                showFreezeFrame()
                            }
                        }
                    },
                )
                return
            }
        } else {
            activeTorrentHttpUrl = null
            torrentWaitingMeta = false
            TorrentEngine.stopAsync(applicationContext)
        }
        if (hlsMasterUrl != streamUrl) {
            hlsMasterUrl = streamUrl
            hlsVariants = emptyList()
            hlsPickedHeight = 0
            qualityLoadUrl = null
            if (!engineExo && !TorrentEngine.isMagnet(streamUrl)) {
                discoverHlsVariants(streamUrl, streamHeadersJson)
            }
        }
        // Seek bar must show the resume point we are connecting at, not
        // a stale position from the previous source (full bar + 00:00 bug).
        lastPositionMs = safeSeek
        // Duration/cache belong to the previous source until
        // FILE_LOADED reports the new one; keeping them made
        // the seekbar show the old duration and cacheAhead
        // read 55-73s stale after a switch (KING log
        // 2026-12-23 17:20).
        lastDurationMs = 0L
        mpvCacheTimeMs = 0L
        netSpeedBps = 0L
        // Preserve pause across source switches and reconnects,
        // like normal players. A fresh title/episode sets
        // userPaused=false before calling this.
        isBuffering = true
        hasReportedStart = false
        chapters = emptyList()
        playbackStopped = false
        playbackStartedAtMs = System.currentTimeMillis()
        lastPosAdvanceAtMs = playbackStartedAtMs
        lastPosAdvancePosMs = -1L
        plog(
            "start gen=$gen sameLive=$sameLive " +
                "seekMs=$safeSeek paused=$userPaused source=${PlayerLogs.safeUrl(streamUrl)}",
        )
        overlayBuffering(!userPaused)
        showFreezeFrame()
        startEngine(safeSeek, gen, seekRecoveryReload)
        sendState()
    }


    private fun stopPlayback() {
        playbackGeneration++
        captureCurrentPosition()
        // Exact stuck frame before the surface is torn down, so the
        // switch/reconnect loading sits on it, not black.
        captureFreezeNow()
        // Keep the last frame up so a source/episode switch or reconnect
        // never flashes black. No-op before the first frame and in
        // onDestroy (destroyed is already true there).
        showFreezeFrame()

        if (engineExo) exo?.stop()
        val hadMpv = mpvActive && !engineExo
        mpvActive = false
        mpvActiveGen = -1
        mpvFileLoaded = false
        mpvStartFileSeen = false
        mpvPendingUrl = ""
        mpvPendingSeekMs = -1L
        seekPendingTargetMs = -1L
        mpvStartTimeApplied = false
        mpvHwdecCurrent = null
        netSpeedBps = 0L
        if (hadMpv) {
            // Stop, vo=null + force-window=no, detach once. The
            // MPV instance itself stays alive for the next load
            // (idle=yes) and is only destroyed in onDestroy.
            lastSurfaceSize = ""
            mpvExec { m ->
                m.command(arrayOf("stop"))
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
        if (::mpvSurface.isInitialized) mpvSurface.visibility = View.GONE
        mpvAudioTracks = emptyList()
        mpvSubTracks = emptyList()
        mpvVideoTracks = emptyList()
        mpvQualityAuto = true
    }


    private fun handleStreamEnd(
        gen: Int,
        eofReached: Boolean = false,
        failed: Boolean = false,
        definitiveFail: Boolean = false,
    ) {
        if (destroyed || gen != playbackGeneration) return
        // Right after a source change, the old end/error signal
        // looked like the new link had failed; a toast appeared, then it
        // started playing anyway (KING 2026-12-22). START_FILE identifies
        // the old end for certain (END_FILE stops there);
        // even so, hold a fail in the first 5s for 5s before judging --
        // if the position advanced, the signal was old; ignore it.
        // Definitive HTTP answer (403/404/410...) after START_FILE
        // is this file's own failure, not a stale signal: holding
        // it 5s only delayed the next source (KING log
        // 2026-12-25 09:15:26 403, next source at 09:15:31).
        if (failed && !definitiveFail &&
            System.currentTimeMillis() - playbackStartedAtMs < 5_000L
        ) {
            val posAtFail = lastPositionMs
            handler.postDelayed({
                if (!destroyed && gen == playbackGeneration &&
                    lastPositionMs <= posAtFail + 1_000L
                ) {
                    handleStreamEnd(gen, eofReached, failed, definitiveFail)
                } else {
                    plog("stale fail ignored, playback moving")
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
        plog(
            "stream-end event failed=$failed eof=$eofReached started=$hasReportedStart " +
                "playMs=${System.currentTimeMillis() - playbackStartedAtMs} retry=$mpvRetryCount",
        )
        // Auto-exit guard (KING 2026-12-22): close only when the
        // position really is in the last 2 seconds. EOF from a wrong
        // short duration / incomplete stream will not close it;
        // reconnect/source fallback will run.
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
            plog("decision: REAL END, closing player")
            saveProgressAndFinish()
        } else if (!hasReportedStart && lastDurationMs > 60_000L &&
            lastPositionMs >= lastDurationMs - 30_000L && lastPositionMs > 60_000L
        ) {
            // Saved resume is past this cut's end: start from 0 instead
            // of reconnect-looping at a position that cannot play.
            plog("decision: resume past end, restart from 0")
            overlayToast("Starting from beginning")
            startPlayback(0L)
        } else if (!hasReportedStart && qualityLoadUrl != null &&
            qualityLoadUrl != streamUrl
        ) {
            // The picked variant playlist would not load: back
            // to the master (Auto) instead of losing the source.
            plog("decision: quality variant failed, back to master")
            qualityLoadUrl = null
            hlsPickedHeight = 0
            overlayToast("Quality unavailable — Auto")
            startPlayback(resumeMs)
        } else if (!hasReportedStart && tryNextSource(resumeMs, gen)) {
            // Failed before the first frame: this source is dead
            // (landing page / expired / not media). Move to the
            // next untried source at the same position instead of
            // reconnecting the dead one five times.
        } else if (hasReportedStart && mpvRetryCount < 5) {
            // Stream dropped mid-playback: reload the same file at
            // the same position instead of stopping.
            plog("decision: RECONNECT attempt=${mpvRetryCount + 1} resumeMs=$resumeMs delayMs=${400L * (mpvRetryCount + 1)}")
            mpvRetryCount++
            mpvRetryAtPosMs = resumeMs
            isBuffering = true
            overlayBuffering(!userPaused)
            showFreezeFrame()
            overlayToast("Reconnecting…")
            val resume = resumeMs
            handler.postDelayed({
                if (!destroyed && gen == playbackGeneration) startPlayback(resume)
            }, 400L * mpvRetryCount)
        } else if (!tryNextSource(resumeMs, gen)) {
            // Every source failed: the position itself may be the problem.
            // For a dead-format source (landing page / not media),
            // restarting from 0 repeats that same dead source, so not
            // there; otherwise once from the beginning.
            val deadFormat = (mpvLastErrorLog ?: "").let {
                it.contains("unrecognized", true) ||
                    it.contains("could read the stream", true) ||
                    it.contains("Failed to recognize", true)
            }
            if (!hasReportedStart && resumeMs > 3_000L && !triedZeroRestart && !deadFormat) {
                plog("decision: every source failed at resumeMs=$resumeMs, restart from 0")
                triedZeroRestart = true
                mpvRetryCount = 0
                overlayToast("Starting from beginning")
                startPlayback(0L)
                return
            }
            plog(
                if (hasReportedStart) {
                    "decision: PLAYBACK FAILED, player stopped (not closed)"
                } else {
                    "decision: ALL SOURCES FAILED, player stopped (not closed)"
                },
            )
            playbackStopped = true
            isBuffering = false
            overlayBuffering(false)
            // Never black: last frame/poster stays behind toast.
            showFreezeFrame()
            val why = mpvLastErrorLog?.replace("'", "")?.take(90)?.let { ": $it" } ?: ""
            overlayToast(
                if (hasReportedStart) {
                    if (engineExo) "Exo stopped$why — try another Source" else "MPV stopped$why — try another Source"
                } else {
                    "All sources failed — try another Source"
                },
            )
        }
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
            } else if (host.startsWith("hubcloud.") || host.startsWith("hubdrive.") ||
                host.contains(".hubdrive.") || host.startsWith("gdflix.") ||
                host.contains(".gdflix.") || host.startsWith("gdtot.") ||
                host.contains(".gdtot.") || host.startsWith("filepress.") ||
                host.contains(".filepress.") || host.startsWith("driveleech.") ||
                host.contains(".driveleech.")
            ) {
                // Any non-media hubcloud URL is a landing page
                // (log 2026-12-21: non-/drive/ hubcloud source
                // failed as unrecognized format).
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
        val picked = try {
            val arr = JSONArray(sourcesJson)
            var curIdx = -1
            if (lastSelectedSourceIdx in 0 until arr.length()) {
                val r = arr.optJSONArray(lastSelectedSourceIdx)
                if (r != null && r.optString(2).trim() == streamUrl.trim()) {
                    curIdx = lastSelectedSourceIdx
                }
            }
            if (curIdx < 0) {
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONArray(i) ?: continue
                    if (r.optString(2).trim() == streamUrl.trim()) {
                        curIdx = i
                        break
                    }
                }
            }
            val startIdx = if (curIdx >= 0) curIdx + 1 else 0
            var found: Pair<Int, JSONArray>? = null
            for (i in startIdx until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                val url = row.optString(2).trim()
                if (url.isNotBlank() && url !in triedSourceUrls &&
                    (url.startsWith("http://") || url.startsWith("https://") ||
                        url.startsWith("rtsp://") ||
                        url.startsWith("magnet:", ignoreCase = true)) &&
                    !isLandingPageUrl(url)
                ) {
                    found = i to row
                    break
                }
            }
            found
        } catch (_: Throwable) {
            null
        } ?: return false
        val nextIdx = picked.first
        val nextRow = picked.second
        val nextUrl = nextRow.optString(2).trim()
        val label = nextRow.optString(0).take(60)
        plog(
            "decision: source failed, next source idx=$nextIdx " +
                "label=$label source=${PlayerLogs.safeUrl(nextUrl)} resumeMs=$resumeMs",
        )
        triedSourceUrls.add(streamUrl)
        triedSourceUrls.add(nextUrl)
        lastSelectedSourceIdx = nextIdx
        streamUrl = nextUrl
        streamHeadersJson = nextRow.optJSONObject(4)?.toString().orEmpty()
        markActiveSourceInJson(nextUrl)
        mpvRetryCount = 0
        mpvRetryAtPosMs = -1L
        triedZeroRestart = false
        lastDurationMs = 0L
        overlayToast("Source failed — trying next source")
        // Fallback is source-only: same engine, next source below current.
        startPlayback(resumeMs)
        return true
    }

    // Surround codecs (AC3/EAC3/DTS/TrueHD, 5.1/7.1) are mastered
    // quiet: dialogue sits near -27 dBFS (dialnorm) and the stereo
    // downmix on a phone drops the centre channel further, so the
    // same system volume sounds far slower than a stereo AAC track.
    // Normal players compensate with downmix gain; MPV volume
    // 130/170 does the same here.
    private fun isSurroundAudio(codec: String, channels: Int): Boolean {
        if (channels > 2) return true
        val c = codec.lowercase(Locale.ROOT)
        return "ac3" in c || "eac3" in c || "dts" in c ||
            "truehd" in c || "mlp" in c
    }

    private fun applyLivePreferences() {
        if (engineExo) {
            exo?.applyPrefs(currentSpeed, muted)
            applySubtitleStyle()
            applyZoom()
            return
        }
        if (!mpvActive) return
        val speed = currentSpeed.toDouble()
        val isMuted = muted
        val boost = mpvSurroundBoost
        val delay = subDelaySec
        val subSize = subStyleSize
        val subColor = subStyleColor
        val subOpacity = subStyleOpacity
        val subBox = subStyleBox
        val subAlpha = subStyleAlpha
        val subEdge = subStyleEdge
        mpvExec { m ->
            m.setPropertyDouble("speed", speed)
            m.setPropertyDouble("volume", if (boost) 170.0 else 130.0)
            m.setPropertyBoolean("mute", isMuted)
            m.setPropertyDouble("sub-delay", delay)
            m.setPropertyDouble("sub-font-size", 55.0 * subSize)
            m.setPropertyString(
                "sub-color",
                String.format(Locale.US, "#%02X%06X", (subOpacity * 255).toInt().coerceIn(0, 255), subColor),
            )
            m.setPropertyString(
                "sub-back-color",
                String.format(Locale.US, "#%02X%06X", (subAlpha * 255).toInt().coerceIn(0, 255), subBox),
            )
            m.setPropertyDouble("sub-border-size", if (subEdge == 2) 2.5 else 0.0)
            m.setPropertyDouble("sub-shadow-offset", if (subEdge == 1) 1.0 else 0.0)
            // As soon as the file loads, enforce the pause state (KING 2026-12-22:
            // play did not happen on manual source change).
            m.setPropertyBoolean("pause", userPaused)
        }
        applyMpvAspect()
    }


    private fun onPlaybackReadyCommon(gen: Int) {
        if (destroyed || gen != playbackGeneration) return
        hasReportedStart = true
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


    // file: URIs become plain paths for libmpv.
    private fun String.toMpvSource(): String =
        if (!startsWith("file:", ignoreCase = true)) {
            this
        } else {
            runCatching { java.io.File(java.net.URI(this)).absolutePath }.getOrDefault(this)
        }


    // Per-instance disk stream-cache dir (MPV cache-on-disk) so a
    // closing PlayerActivity can never wipe a relaunched session's cache.
    private val mpvCacheDirName =
        "mpv-stream-cache-${mpvCacheSeq.incrementAndGet()}-${System.nanoTime()}"

    private fun mpvStreamCacheDir(): java.io.File =
        java.io.File(cacheDir, mpvCacheDirName)

    private fun ensureMpvLocked(): MPVLib {
        mpv?.let { return it }
        // MPV, ported like the official one: Stremio's
        // libmpv-android sets no playback options itself
        // (checked in its source), and the Stremio app's own
        // option list is closed, so this runs on plain mpv
        // defaults like a default player. Hardware decoding
        // stays on by default (Stremio's documented default);
        // the chain only adds KING's auto SW fallback and the
        // actual HW+/HW/SW label, and his HW/SW switch.
        // Streaming cache/reconnect and precise seek below are
        // KING's rules, kept as-is.
        // The CA bundle ships with the app (assets/cacert.pem);
        // copy it into filesDir so HTTPS verification can work.
        try {
            val ca = java.io.File(filesDir, "cacert.pem")
            if (!ca.isFile || ca.length() == 0L) {
                assets.open("cacert.pem").use { input ->
                    ca.outputStream().use { input.copyTo(it) }
                }
            }
        } catch (_: Throwable) {
        }
        val m = MPVLib.create(applicationContext)
            ?: throw IllegalStateException("MPV create failed")
        m.setOptionString("gpu-context", "android")
        val apiRc = m.setOptionString("gpu-api", "opengl")
        if (apiRc != 0) plog("gpu-api=opengl rejected rc=$apiRc")
        // Use vo=gpu (GLES) + profile=fast + bilinear scalers
        // instead of libplacebo vo=gpu-next to reduce GPU/FBO
        // memory while keeping frame pacing smooth.
        // Disk stream cache (KING 2026-12-27): the demuxer
        // bank lives on disk, not RAM, so playback can bank
        // 2-3 minutes ahead for smooth playback without the
        // RAM growth that fed the oom_kills. Dedicated dir
        // so player exit deletes exactly this cache (and a
        // kill-leftover is cleared here on the next start);
        // the shader cache in the same dir rebuilds cheaply
        // under the fast/bilinear profile.
        cacheDir.listFiles()?.forEach { f ->
            if (f.isDirectory &&
                (f.name == "mpv-stream-cache" || f.name.startsWith("mpv-stream-cache-")) &&
                f.name !in activeMpvCacheDirs
            ) {
                runCatching { f.deleteRecursively() }
            }
        }
        val streamCacheDir = mpvStreamCacheDir()
        try {
            streamCacheDir.deleteRecursively()
            streamCacheDir.mkdirs()
            activeMpvCacheDirs.add(mpvCacheDirName)
        } catch (_: Throwable) {
        }
        m.setOptionString("config-dir", filesDir.path)
        // Option name is demuxer-cache-dir: the old
        // cache-dir alias was removed in mpv 0.39 and
        // does not exist in the bundled 0.42 lib, so
        // setting it was silently rejected and
        // cache-on-disk fell back to a default dir that
        // is not writable on Android -- "Failed to
        // create file cache", bank stayed in RAM
        // (KING log 2026-12-27).
        val dirRc = m.setOptionString("demuxer-cache-dir", streamCacheDir.path)
        if (dirRc != 0) plog("demuxer-cache-dir rejected rc=$dirRc")
        val initLocalProxy = mpvPendingUrl.startsWith("http://127.0.0.1:")
        val diskRc = m.setOptionString("cache-on-disk", if (initLocalProxy) "no" else "yes")
        if (diskRc != 0) plog("cache-on-disk rejected rc=$diskRc")
        mpvVo = PlayerPrefs.voValue(this)
        val voRc = m.setOptionString("vo", mpvVo)
        if (voRc != 0) {
            plog("vo=$mpvVo rejected rc=$voRc")
            if (mpvVo != "gpu") {
                mpvVo = "gpu"
                m.setOptionString("vo", "gpu")
                m.setOptionString("hwdec", "mediacodec-copy")
                plog("vo fallback to gpu + mediacodec-copy")
            }
        }
        m.setOptionString("profile", "fast")
        // Explicit cheap scalers + no peak/tone passes:
        // gfx is the biggest pool at every kill (88MB
        // before the first frame at the sixth, KING
        // 2026-12-23 16:51 log), and libplacebo allocates
        // an FBO per intermediate pass. Bilinear
        // everywhere, no correct/sigmoid/linear scaling
        // passes, no deband, no HDR peak detection and
        // clip tone mapping keep the pass count at the
        // minimum; SDR content is unaffected, manual
        // 4K HDR may clip highlights -- a kill
        // mid-playback is worse.
        m.setOptionString("scale", "bilinear")
        m.setOptionString("cscale", "bilinear")
        m.setOptionString("dscale", "bilinear")
        m.setOptionString("correct-downscaling", "no")
        m.setOptionString("sigmoid-upscaling", "no")
        m.setOptionString("linear-downscaling", "no")
        m.setOptionString("deband", "no")
        val peak = m.setOptionString("hdr-compute-peak", "no")
        if (peak != 0) plog("hdr-compute-peak option rejected rc=$peak")
        val tone = m.setOptionString("tone-mapping", "clip")
        if (tone != 0) plog("tone-mapping option rejected rc=$tone")
        // One frame in flight instead of the default three:
        // each swapchain frame is a full-screen texture held
        // in RAM/GPU memory during the OOM peak. gfx was
        // 104->114MB of the 315MB PSS at the fifth oom_kill
        // (KING 2026-12-23 16:27 log) -- the biggest pool.
        // Bilinear render is ~1-2ms against an 8.3ms vsync
        // on this 120Hz panel, so depth 1 still paces; if
        // BufferQueue forces 2 anyway this is a no-op.
        m.setOptionString("swapchain-depth", "1")
        // Intermediate FBOs at 8-bit: gpu-next's auto format
        // can pick rgba16f, doubling every scaler FBO
        // (1080p FBO 16.6MB vs 8.3MB). SDR/fast profile does
        // not need float precision; manual 4K HDR may band
        // slightly -- a kill mid-playback is worse.
        val fbo = m.setOptionString("fbo-format", "rgba8")
        if (fbo != 0) plog("fbo-format option rejected rc=$fbo")
        // App overlay draws all UI; mpv OSD is never shown,
        // so its full-screen OSD texture/FBO is pure waste.
        // Subtitles are separate from OSD and unaffected.
        m.setOptionString("osd-level", "0")
        // No deinterlace/blend passes: each is another
        // intermediate FBO in the gfx pool (108MB flat at
        // the ninth kill). Progressive sources and
        // unblended subtitles lose nothing.
        m.setOptionString("deinterlace", "no")
        m.setOptionString("blend-subtitles", "no")
        m.setOptionString("vd-lavc-dr", "no")
        m.setOptionString("force-window", "no")
        m.setOptionString("idle", "yes")
        // Decoder switch: keep hwdec aligned with the chosen/fallback VO.
        m.setOptionString(
            "hwdec",
            if (mpvVo == "mediacodec_embed") "mediacodec"
            else if (PlayerPrefs.getDecoderMode(this) == PlayerPrefs.DECODER_SW) "no"
            else "mediacodec-copy",
        )
        m.setOptionString("hr-seek", "yes")
        m.setOptionString("hr-seek-framedrop", "yes")
        m.setOptionString("framedrop", "decoder+vo")
        // Decoder threads capped: 0 = one thread per core,
        // every thread buffers extra frames (mpv's own
        // low-latency profile note). 2 after the second OOM
        // kill (KING 2026-12-23, PSS 241->382MB in a minute
        // on mediacodec-copy, where every queued frame is a
        // full RAM copy).
        m.setOptionString("vd-lavc-threads", "2")
        // Decoded-frame queue caps: mpv defaults hold up to
        // 50 samples / 2GiB / 10s of decoded frames between
        // decoder and VO. With mediacodec-copy every queued
        // frame is a full RAM copy (720p ~1.4MB, 1080p
        // ~3MB), so the queue alone can hold 70-150MB that
        // no cache cap touches -- third OOM kill (KING
        // 2026-12-23 log: PSS stable 271-286MB, cache caps
        // already 32+8MiB, still oom_kill). 8 samples is
        // ~0.3s at 24fps, plenty for display-vdrop pacing.
        val vdq = m.setOptionString("vd-queue-max-samples", "4")
        m.setOptionString("vd-queue-max-bytes", "8MiB")
        m.setOptionString("vd-queue-max-secs", "2")
        if (vdq != 0) plog("vd-queue option rejected rc=$vdq")
        // Smooth playback (KING 2026-12-23), normal-player
        // settings only: display-vdrop paces frames to the
        // display (drop/repeat) instead of audio-clock judder;
        // interpolation stays OFF (expensive, stutters on
        // phone GPU). Direct rendering (vd-lavc-dr) and
        // hwdec-codecs=all were dropped after the OOM kill:
        // dr holds extra frame buffers with mediacodec-copy
        // (the hwdec this phone actually lands on, per log),
        // and codecs=all defeats auto-safe's safe list.
        m.setOptionString("video-sync", "display-vdrop")
        m.setOptionString("interpolation", "no")
        m.setOptionString("stream-buffer-size", "512KiB")
        m.setOptionString("audio-buffer", "0.4")
        // Resume after a stall only with ~3s banked: the 1s
        // default flickered buffering on/off every few
        // seconds on a thin bank (KING log 2026-12-23 17:21).
        m.setOptionString("cache-pause-wait", "3")
        m.setOptionString("demuxer-seekable-cache", "yes")
        m.setOptionString("msg-level", "all=warn")
        m.setOptionString("ytdl", "no")
        m.setOptionString("tls-verify", "yes")
        m.setOptionString("tls-ca-file", "${filesDir.path}/cacert.pem")
        // rtsp/udp included: without them an RTSP stream could
        // never open at all.
        m.setOptionString("demuxer-lavf-o", "protocol_whitelist=[file,crypto,data,http,https,tcp,tls,rtsp,udp]")
        m.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
        // A dead host must fail into source fallback, not hang
        // the loading ring forever (watchdog is the backstop).
        m.setOptionString("network-timeout", "20")
        // HLS Auto cap: variant selection stays at/under
        // ~1080p bitrate; a manual quality pick loads that
        // variant playlist directly and is not capped.
        m.setOptionString("hls-bitrate", "10000000")
        // RAM-era history below, superseded 2026-12-27 by
        // the disk bank (cache-on-disk): those caps bounded
        // RAM when the payload lived in RAM.
        // KING 2026-12-21: MPV keeps 30s ahead cache.
        // cache-secs stays the 30s target; the byte caps are
        // the memory ceiling. 192+32MiB was OOM-killed, then
        // 64+16MiB was killed again (KING 2026-12-23 log:
        // PSS 241->382MB within a minute, oom_kill): the
        // cache filling to its cap is most of that growth,
        // on top of mediacodec-copy frame copies (direct
        // mediacodec needs the mediacodec_embed VO, so with
        // gpu-next copy is the only hardware path). 32MiB
        // still holds 30s of a ~8.5Mbps stream, which covers
        // the 3GB pick cap for a typical episode/movie; a
        // fatter stream just banks fewer seconds. No
        // cache-pause: play does not wait for the full bank.
        // Fourth kill (KING 2026-12-23 16:01 log): PSS
        // 358MB (gfx 126, native 104) killed with avail
        // 1909MB and lowMem=false -- this phone's vendor
        // killer caps the app itself near ~350MB, system
        // headroom does not save it. Peak must sit well
        // under that: demuxer ceiling 16+4MiB (still ~15s
        // of an 8.5Mbps stream banked), frame queue 12MiB.
        // Fifth kill (16:27 log) still landed at PSS 315MB
        // (gfx 114, native 72, cacheAhead 26s): native grew
        // 30->72MB as the caps filled, so demuxer drops to
        // 12+2MiB and the frame queue to 8MiB. Banked
        // seconds shrink on fat streams -- re-buffer beats
        // process death.
        // Disk bank (KING 2026-12-27): cache-on-disk above
        // puts the payload on disk, so the old RAM-era caps
        // (18s / 8+1MiB, shrunk kill after kill) no longer
        // bound RAM -- they only starved the buffer ahead.
        // 180s readahead target, 256MiB forward disk ceiling
        // (~3-4 min of a typical 1080p stream; fatter
        // streams bank fewer seconds), 16MiB back bank for
        // small backward seeks. Packet metadata stays in
        // RAM but is a small fraction of the payload. The
        // shed paths below still shrink these ceilings
        // under PSS pressure so the bank drains gradually.
        m.setOptionString("cache", "yes")
        m.setOptionString("cache-secs", "180")
        m.setOptionString("demuxer-readahead-secs", "180")
        m.setOptionString("demuxer-max-bytes", "256MiB")
        m.setOptionString("demuxer-max-back-bytes", "16MiB")
        m.setOptionString("user-agent", DEFAULT_UA)
        // Avoid upscaling bitmap subs (PGS/VobSub) to full 4K/1080p textures.
        m.setOptionString("image-subs-video-resolution", "no")
        // Zoom must not move subtitle position.
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "yes")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        // Auto Hindi audio (KING 2026-12-23): mpv prefers a
        // Hindi track on load; FILE_LOADED also picks by title
        // for tracks whose lang tag is missing/wrong.
        m.setOptionString("alang", "hi,hin,hindi")
        // Subtitles OFF by default: never auto-select a track.
        m.setOptionString("sid", "no")
        m.setOptionString("sub-auto", "no")
        // Full volume headroom. volume-max only caps;
        // volume=100 is the normal level and must be explicit
        // so nothing can leave playback quiet.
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
            "cache-speed" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "hwdec-current" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "video-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "audio-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "track-list/count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dwidth" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dheight" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "video-params/rotate" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "container-fps" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
        )
        props.forEach { (name, format) -> m.observeProperty(name, format) }
        m.addObserver(mpvObserver)
        m.addLogObserver(mpvLogObserver)
        try { m.requestLogMessages("warn") } catch (_: Throwable) {}
        mpv = m
        return m
    }

    // Lazy: an Exo session must not instantiate any MPV
    // observer (MPV totally sleeps, KING 2026-12-27).
    private val mpvLogObserver by lazy { object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level > MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN) return
            val body = text.replace(Regex("https?://\\S+"), "").trim().take(200)
            if (body.isEmpty() || body.contains("ytdl_hook", ignoreCase = true)) return
            mpvLastErrorLog = if (prefix.isBlank()) body else "[${prefix.trim()}] $body"
            Regex("HTTP error (\\d{3})\\b").find(body)?.let {
                mpvLastHttpErrorCode = it.groupValues[1].toIntOrNull() ?: 0
                mpvLastHttpErrorAtMs = System.currentTimeMillis()
            }
            PlayerLogs.log("MPV", "libmpv warn [${prefix.trim()}] $body")
            android.util.Log.w("StremBoxMPV", "mpv_log level=$level prefix=$prefix $body")
        }
    } }

    private val mpvObserver by lazy { object : MPVLib.EventObserver {
        override fun event(eventId: Int) {
            val gen = mpvActiveGen
            if (destroyed || !mpvActive || gen != playbackGeneration) return
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                    mpvStartFileSeen = true
                    plog("START_FILE (connecting)")
                    mpvLastErrorLog = null
                    isBuffering = true
                    handler.post {
                        if (!destroyed && gen == playbackGeneration) {
                            overlayBuffering(true)
                            showFreezeFrame()
                        }
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    plog("FILE_LOADED")
                    mpvFileLoaded = true
                    hasReportedStart = true
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != playbackGeneration) return@mpvExec
                        val loadedDurSec = m.getPropertyDouble("duration") ?: 0.0
                        if (loadedDurSec > 0.0) {
                            lastDurationMs = (loadedDurSec * 1000.0).toLong()
                        }
                        if (mpvPendingSeekMs >= 0L) {
                            val target = mpvPendingSeekMs
                            mpvPendingSeekMs = -1L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            // Already there only inside a
                            // bounded window around the target:
                            // a position far past it is a
                            // different (stale) position, not
                            // the remembered seek.
                            val alreadyAtTarget = (mpvStartTimeApplied || target == 0L) &&
                                curMs in (target - 8_000L).coerceAtLeast(0L)..(target + 8_000L)
                            if (alreadyAtTarget) {
                                seekPendingTargetMs = -1L
                                lastPositionMs = curMs
                            } else {
                                seekPendingFromMs = curMs
                                seekPendingTargetMs = target
                                seekPendingAtMs = System.currentTimeMillis()
                                lastPositionMs = target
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
                        addExternalSubsLocked(m)
                        var tracks = readMpvTracksLocked(m)
                        tracks = applyAudioChoiceLocked(m, tracks.first) to tracks.second
                        val video = capAutoVideoLocked(m, readMpvVideoTracksLocked(m))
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
                            mpvVideoTracks = video.first
                            mpvQualityAuto = video.second
                            plog(
                                "tracks audio=${tracks.first.size} subs=${tracks.second.size} " +
                                    "video=${video.first.size} hlsVariants=${hlsVariants.size} " +
                                    "surroundBoost=$mpvSurroundBoost subChoice=${subChoiceLabel ?: "off"}",
                            )
                            isBuffering = true
                            overlayBuffering(!userPaused)
                            syncFreezeFrame()
                            onPlaybackReadyCommon(gen)
                        }
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    plog("PLAYBACK_RESTART (first frame / seek landed)")
                    // Seek landed; a pending loadfile seek
                    // below re-arms if it still must apply.
                    seekPendingTargetMs = -1L
                    mpvExec { m ->
                        if (destroyed || !mpvActive || gen != playbackGeneration) return@mpvExec
                        if (mpvPendingSeekMs >= 0L) {
                            val target = mpvPendingSeekMs
                            mpvPendingSeekMs = -1L
                            val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
                            val alreadyAtTarget = (mpvStartTimeApplied || target == 0L) &&
                                curMs in (target - 8_000L).coerceAtLeast(0L)..(target + 8_000L)
                            if (alreadyAtTarget) {
                                seekPendingTargetMs = -1L
                                lastPositionMs = curMs
                            } else {
                                seekPendingFromMs = curMs
                                seekPendingTargetMs = target
                                seekPendingAtMs = System.currentTimeMillis()
                                lastPositionMs = target
                                m.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
                                handler.post {
                                    if (!destroyed && gen == playbackGeneration) {
                                        isBuffering = true
                                        overlayBuffering(true)
                                        showFreezeFrame()
                                    }
                                }
                                return@mpvExec
                            }
                        }
                        val stillCaching = m.getPropertyBoolean("paused-for-cache") == true
                        val durSec2 = m.getPropertyDouble("duration") ?: 0.0
                        if (durSec2 > 0.0) lastDurationMs = (durSec2 * 1000.0).toLong()
                        var tracks = readMpvTracksLocked(m)
                        tracks = applyAudioChoiceLocked(m, tracks.first) to tracks.second
                        val video = capAutoVideoLocked(m, readMpvVideoTracksLocked(m))
                        mpvSurroundBoost = mpvSurroundBoostLocked(m)
                        handler.post {
                            if (destroyed || !mpvActive || gen != playbackGeneration) return@post
                            mpvAudioTracks = tracks.first
                            mpvSubTracks = tracks.second
                            mpvVideoTracks = video.first
                            mpvQualityAuto = video.second
                            mpvFirstFrameRendered = true
                            isBuffering = stillCaching
                            onRealFrameShown()
                            applyLivePreferences()
                            overlayBuffering(stillCaching)
                            syncFreezeFrame()
                            sendState()
                        }
                    }
                }
            }
        }

        override fun eventEndFile(reason: Int, error: Int) {
            val gen = mpvActiveGen
            if (destroyed || !mpvActive || gen != playbackGeneration) return
            plog("END_FILE reason=$reason error=$error lastLog=${mpvLastErrorLog ?: "-"}")
            if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP) return
            val failed = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR
            if (!mpvStartFileSeen) {
                // Stale-end guard: no START_FILE for
                // the new link yet, so this end is the old file's.
                plog("END_FILE before START_FILE: stale, holding")
                handler.postDelayed({
                    if (!destroyed && gen == playbackGeneration &&
                        mpvActive && !mpvStartFileSeen &&
                        !hasReportedStart && !playbackStopped
                    ) {
                        handleStreamEnd(gen, eofReached = false, failed = true)
                    }
                }, 10_000L)
                return
            }
            android.util.Log.w("StremBoxMPV", "END_FILE reason=$reason error=$error log=$mpvLastErrorLog")
            val definitiveFail = failed && Regex(
                "HTTP error (400|401|403|404|405|410|451)\\b",
            ).containsMatchIn(mpvLastErrorLog ?: "")
            mpvExec { m ->
                val eof = m.getPropertyBoolean("eof-reached") == true
                handler.post {
                    handleStreamEnd(gen, eof, failed, definitiveFail)
                }
            }
        }

        override fun eventProperty(property: String) {}

        override fun eventProperty(property: String, value: Long) {
            if (property == "track-list/count" && mpvActive && mpvFileLoaded) {
                refreshMpvTracks()
                return
            }
            if (property == "cache-speed") {
                netSpeedBps = value.coerceAtLeast(0L)
                return
            }
            if (property == "cache-buffering-state") {
                if (value >= 100L && isBuffering && !userPaused) {
                    plog("cache full, ring off")
                    isBuffering = false
                    handler.post {
                        if (!destroyed && mpvActiveGen == playbackGeneration) {
                            overlayBuffering(false)
                            hideFreezeFrame()
                        }
                    }
                }
                return
            }
            when (property) {
                "dwidth" -> mpvDisplayW = value.toInt()
                "dheight" -> {
                    mpvDisplayH = value.toInt()
                    // 4K on mediacodec-copy holds ~4x larger RAM frame copies;
                    // tighten demuxer and decoded-frame queues immediately.
                    if (mpvDisplayH >= 1440 && mpvHwdecCurrent == "mediacodec-copy" &&
                        mpvVo == "gpu" && capped4kGen != playbackGeneration
                    ) {
                        capped4kGen = playbackGeneration
                        plog("4k copy-mode tight cap h=$mpvDisplayH")
                        mpvExec { m ->
                            try {
                                m.setPropertyString("demuxer-max-bytes", "128MiB")
                                m.setPropertyString("demuxer-max-back-bytes", "8MiB")
                                m.setPropertyString("vd-queue-max-samples", "1")
                                m.setPropertyString("vd-queue-max-bytes", "4MiB")
                            } catch (_: Throwable) {}
                        }
                    }
                }
                "video-params/rotate" -> mpvVideoRotation = value.toInt()
                else -> return
            }
            if (mpvDisplayW > 0 && mpvDisplayH > 0) {
                lastKnownVideoRatio =
                    mpvDisplayW.toFloat() / mpvDisplayH.toFloat()
            }
            handler.post {
                applyFreezeAspect()
                applyZoom()
            }
        }

        override fun eventProperty(property: String, value: Double) {
            if (destroyed || !mpvActive || mpvActiveGen != playbackGeneration) return
            when (property) {
                "time-pos" -> if (value >= 0.0 && mpvFileLoaded) {
                    val rawPosMs = (value * 1000.0).toLong()
                    // Position past the known duration by more
                    // than EOF slack is a stale/mismatched
                    // reading (old file, wrong cut): never let
                    // it become the remembered position.
                    if (lastDurationMs > 0L && rawPosMs > lastDurationMs + 5_000L) {
                        return
                    }
                    val newPosMs = if (lastDurationMs > 0L) {
                        rawPosMs.coerceAtMost(lastDurationMs)
                    } else {
                        rawPosMs
                    }
                    // Stale pre-seek event: while a seek is
                    // pending, a time-pos still near where the
                    // seek started (and far from its target)
                    // must not revert the seek every other
                    // path already remembers. Landing near or
                    // crossing the target clears the pending
                    // seek; seeking=false / PLAYBACK_RESTART
                    // clear it too, and 20s is the hard cap so
                    // a failed seek cannot freeze position.
                    val pendingTarget = seekPendingTargetMs
                    // A failed-seek end jump must reach the
                    // recovery guard below, not be swallowed
                    // here as a stale event.
                    val endJumpSuspect = lastDurationMs > 60_000L &&
                        newPosMs >= lastDurationMs - 2_000L &&
                        lastUserSeekTargetMs in 0 until lastDurationMs - 30_000L &&
                        mpvLastHttpErrorAtMs >= lastUserSeekAtMs
                    if (pendingTarget >= 0L && !endJumpSuspect) {
                        val landed = kotlin.math.abs(newPosMs - pendingTarget) <= 2_000L ||
                            (pendingTarget > seekPendingFromMs && newPosMs > pendingTarget) ||
                            (pendingTarget < seekPendingFromMs && newPosMs < pendingTarget)
                        if (landed ||
                            System.currentTimeMillis() - seekPendingAtMs > 20_000L
                        ) {
                            seekPendingTargetMs = -1L
                        } else if (kotlin.math.abs(newPosMs - pendingTarget) > 2_000L) {
                            return
                        }
                    }
                    // A big backward jump with no user seek is a
                    // stale artifact (shed seek in KING log
                    // 2026-12-23 17:20 reset pos to the loadfile
                    // start while audio/cache stayed ~60s ahead:
                    // resume, seekbar and A/V sync all broke).
                    // Ignore it; real position keeps arriving.
                    if (lastPositionMs - newPosMs > 15_000L &&
                        System.currentTimeMillis() - lastUserSeekAtMs > 10_000L &&
                        System.currentTimeMillis() - playbackStartedAtMs > 10_000L
                    ) {
                        return
                    }
                    // Seek range request failed (HTTP 429 in KING
                    // log 2026-12-25 09:22:56): mpv reported the
                    // seek target, then position jumped straight
                    // to duration with no END_FILE, so no recovery
                    // ran and progress would save as finished.
                    // Reload the same source at the seek target
                    // instead of accepting end (bounded by the
                    // recovery streak cap below).
                    val nowMs = System.currentTimeMillis()
                    val seekEndJump = lastDurationMs > 60_000L &&
                        newPosMs >= lastDurationMs - 2_000L &&
                        lastUserSeekTargetMs in 0 until lastDurationMs - 30_000L &&
                        nowMs - lastUserSeekAtMs in 0..15_000L &&
                        mpvLastHttpErrorAtMs >= lastUserSeekAtMs
                    if (seekEndJump) {
                        // Never accept the end position from a
                        // failed seek, not even repeat events
                        // while the recovery reload is pending:
                        // progress must save the seek target,
                        // never finished.
                        val targetMs = lastUserSeekTargetMs
                        lastPositionMs = targetMs
                        if (seekRecoveryForSeekAtMs == lastUserSeekAtMs) return
                        seekRecoveryForSeekAtMs = lastUserSeekAtMs
                        if (seekRecoveryStreak >= 3) {
                            plog(
                                "seek failed HTTP $mpvLastHttpErrorCode again, " +
                                    "recovery cap reached; keeping targetMs=$targetMs",
                            )
                            return
                        }
                        seekRecoveryStreak++
                        val gen = playbackGeneration
                        // 429 backoff grows per consecutive
                        // rate-limited seek (3s/6s/12s cap) so
                        // the reload lands after the host
                        // window instead of inside it again.
                        val delayMs = if (mpvLastHttpErrorCode == 429) {
                            // Streak only counts 429s inside a
                            // minute; a lone one later starts
                            // back at 3s.
                            if (nowMs - seek429LastAtMs > 60_000L) seek429Streak = 0
                            seek429LastAtMs = nowMs
                            seek429Streak++
                            minOf(12_000L, 3_000L shl (seek429Streak - 1).coerceAtMost(2))
                        } else {
                            400L
                        }
                        plog(
                            "seek failed HTTP $mpvLastHttpErrorCode, " +
                                "position jumped to end; reload at targetMs=$targetMs delayMs=$delayMs",
                        )
                        handler.postDelayed({
                            if (!destroyed && gen == playbackGeneration &&
                                seekRecoveryForSeekAtMs == lastUserSeekAtMs
                            ) {
                                isBuffering = true
                                overlayBuffering(!userPaused)
                                showFreezeFrame()
                                overlayToast("Seek failed — reconnecting…")
                                startPlayback(targetMs, seekRecoveryReload = true)
                            }
                        }, delayMs)
                        return
                    }
                    if (lastPosAdvancePosMs < 0L ||
                        kotlin.math.abs(newPosMs - lastPosAdvancePosMs) >= 500L
                    ) {
                        lastPosAdvancePosMs = newPosMs
                        lastPosAdvanceAtMs = System.currentTimeMillis()
                    }
                    lastPositionMs = newPosMs
                    // Playback moved well past the recovered
                    // target: the seek chain is healthy again.
                    if (seekRecoveryStreak > 0 &&
                        lastUserSeekTargetMs >= 0L &&
                        newPosMs > lastUserSeekTargetMs + 30_000L
                    ) {
                        seekRecoveryStreak = 0
                    }
                    if (mpvRetryCount > 0 && mpvRetryAtPosMs >= 0L &&
                        lastPositionMs > mpvRetryAtPosMs + 30_000L
                    ) {
                        mpvRetryCount = 0
                        mpvRetryAtPosMs = -1L
                    }
                }
                // Only the loaded file's duration counts; a
                // late event from the previous source would
                // mismatch every seekbar/seek computation.
                // FILE_LOADED / PLAYBACK_RESTART read it too.
                "duration" -> if (value > 0.0 && mpvFileLoaded) {
                    lastDurationMs = (value * 1000.0).toLong()
                    if (lastPositionMs > lastDurationMs) {
                        lastPositionMs = lastDurationMs
                    }
                }
                "demuxer-cache-time" -> if (value > 0.0) mpvCacheTimeMs = (value * 1000.0).toLong()
                "container-fps" -> if (value in 10.0..120.0 &&
                    kotlin.math.abs(value - mpvVideoFps) > 0.5
                ) {
                    mpvVideoFps = value
                    handler.post { applySurfaceFrameRate() }
                }
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (destroyed || !mpvActive || mpvActiveGen != playbackGeneration) return
            when (property) {
                "seeking" -> if (!value && mpvFileLoaded) {
                    seekPendingTargetMs = -1L
                    if (!userPaused) {
                        plog("seek landed")
                        mpvExec { m ->
                            if (m.getPropertyBoolean("paused-for-cache") != true) {
                                handler.post {
                                    if (!destroyed && mpvActiveGen == playbackGeneration) {
                                        isBuffering = false
                                        overlayBuffering(false)
                                        hideFreezeFrame()
                                    }
                                }
                            }
                        }
                    }
                }
                "paused-for-cache" -> {
                    plog("buffering=${value} cacheMs=$mpvCacheTimeMs")
                    isBuffering = value
                    handler.post {
                        if (!destroyed && mpvActiveGen == playbackGeneration) {
                            if (value) {
                                captureFreezeNow()
                                if (hasReportedStart && lastPositionMs >= 3000L) {
                                    saveCurrentProgress(capture = false, async = true, updateLastLink = false)
                                }
                            }
                            overlayBuffering(value && !userPaused)
                            syncFreezeFrame()
                        }
                    }
                }
            }
        }

        override fun eventProperty(property: String, value: String) {
            if (destroyed || !mpvActive || mpvActiveGen != playbackGeneration) return
            if (property == "video-codec" || property == "audio-codec" || property == "hwdec-current") {
                PlayerLogs.log("MPV", "$property=$value")
            }
            if (property == "hwdec-current") {
                mpvHwdecCurrent = value
                if (value == "no" && mpvActive) {
                    // SW decode fallback (e.g. AV1) holds ~100MB+ extra native
                    // decoder RAM; tighten demuxer and decoded-frame queues now.
                    mpvExec { m ->
                        try {
                            m.setPropertyString("demuxer-max-bytes", "128MiB")
                            m.setPropertyString("demuxer-max-back-bytes", "8MiB")
                            m.setPropertyString("vd-queue-max-samples", "2")
                            m.setPropertyString("vd-queue-max-bytes", "4MiB")
                        } catch (_: Throwable) {}
                    }
                    handler.post {
                        if (!destroyed) {
                            if (::overlay.isInitialized) overlay.trimCaches()
                            if (realFrameShown) clearPosterBitmap()
                        }
                    }
                } else if (value.startsWith("mediacodec") && mpvActive) {
                    val is4kCopy = mpvDisplayH >= 1440 && value == "mediacodec-copy" && mpvVo == "gpu"
                    if (is4kCopy) capped4kGen = playbackGeneration
                    mpvExec { m ->
                        try {
                            m.setPropertyString("demuxer-max-bytes", if (is4kCopy) "128MiB" else "256MiB")
                            m.setPropertyString("demuxer-max-back-bytes", if (is4kCopy) "8MiB" else "16MiB")
                            m.setPropertyString("vd-queue-max-samples", if (is4kCopy) "1" else "4")
                            m.setPropertyString("vd-queue-max-bytes", if (is4kCopy) "4MiB" else "8MiB")
                        } catch (_: Throwable) {}
                    }
                }
                handler.post { if (!destroyed) sendState() }
            }
        }
    } }

    // Runs inside mpvExecutor only. Header rule: User-Agent and
    // Referer split to their native mpv properties (so curl and
    // lavf/dash/hls sub-requests all forward them); the rest go
    // sorted into http-header-fields.
    private fun applyMpvHeadersLocked(m: MPVLib, isLocalProxy: Boolean = false) {
        if (isLocalProxy) {
            m.setPropertyString("user-agent", DEFAULT_UA)
            m.setPropertyString("referrer", "")
            m.setPropertyString("http-header-fields", "")
            return
        }
        val hdrs = parseStreamHeaders(streamHeadersJson)
        var ua: String? = null
        var ref: String? = null
        val other = LinkedHashMap<String, String>()
        hdrs.forEach { (rawKey, rawValue) ->
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (key.isEmpty() || value.isEmpty()) return@forEach
            when {
                key.equals("User-Agent", ignoreCase = true) -> ua = value
                key.equals("Referer", ignoreCase = true) -> ref = value
                else -> other[key] = value
            }
        }
        m.setPropertyString("user-agent", ua ?: DEFAULT_UA)
        m.setPropertyString("referrer", ref ?: "")
        val fields = other.entries
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(",") { (key, value) ->
                "$key: $value".replace("\\", "\\\\").replace(",", "\\,")
            }
        m.setPropertyString("http-header-fields", fields)
    }

    private fun attachMpvSurfaceAndLoad(surface: Surface, w: Int, h: Int) {
        // Exo selected: MPV sleeps, libmpv never loads.
        if (engineExo) return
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
                        m.setPropertyString("vo", mpvVo)
                    }
                    if (mpvSurfaceAttached) {
                        if (w > 0 && h > 0 && lastSurfaceSize != "${w}x${h}") {
                            lastSurfaceSize = "${w}x${h}"
                            m.setPropertyString("android-surface-size", lastSurfaceSize)
                        }
                        if (mpvPendingUrl.isNotBlank()) {
                            val u = mpvPendingUrl
                            mpvPendingUrl = ""
                            val isLocalProxy = u.startsWith("http://127.0.0.1:")
                            applyMpvHeadersLocked(m, isLocalProxy)
                            // Avoid double-caching local P2P proxy streams on disk.
                            runCatching {
                                m.setPropertyString("cache-on-disk", if (isLocalProxy) "no" else "yes")
                            }
                            // Fast-start probe for local P2P proxy only (normal HTTP streams keep MPV defaults).
                            if (isLocalProxy) {
                                m.setPropertyString("demuxer-lavf-probesize", "1048576")
                                m.setPropertyString("demuxer-lavf-analyzeduration", "1.5")
                            } else {
                                m.setPropertyString("demuxer-lavf-probesize", "5000000")
                                m.setPropertyString("demuxer-lavf-analyzeduration", "0")
                            }
                            m.setPropertyString(
                                "hwdec",
                                if (mpvVo == "mediacodec_embed") "mediacodec"
                                else if (PlayerPrefs.getDecoderMode(this) == PlayerPrefs.DECODER_SW) "no"
                                else "mediacodec-copy",
                            )
                            m.setPropertyBoolean("pause", userPaused)
                            m.setPropertyBoolean("mute", muted)
                            m.setPropertyString("alang", "hi,hin,hindi")
                            m.setPropertyString("aid", "auto")
                            // Start every load with subtitles off;
                            // FILE_LOADED re-applies a panel pick.
                            m.setPropertyString("sid", "no")
                            // Any remembered position counts,
                            // including 0-2s: the old >2s gate
                            // silently dropped short resumes.
                            val startSec = if (mpvPendingSeekMs > 0L) {
                                mpvPendingSeekMs / 1000.0
                            } else {
                                0.0
                            }
                            // Shed may have shrunk the ceilings on
                            // the previous title; a fresh load
                            // starts from the normal bank again.
                            mpvDemuxCapMiB = 256
                            mpvDemuxBackMiB = 16
                            m.setPropertyString("demuxer-max-bytes", "256MiB")
                            m.setPropertyString("demuxer-max-back-bytes", "16MiB")
                            plog("loadfile source=${PlayerLogs.safeUrl(u)} startSec=$startSec subs=off")
                            mpvStartTimeApplied = startSec > 0.0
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
                            m.setPropertyString("vo", mpvVo)
                            m.setPropertyBoolean("pause", userPaused)
                        }
                    }
                } catch (t: Throwable) {
                    plog("init/play FAILED ${t.javaClass.simpleName}: ${t.message}")
                    android.util.Log.e("StremBoxMPV", "MPV init/play failed", t)
                    val reason = (t.message ?: t.javaClass.simpleName).replace("'", "").take(48)
                    handler.post {
                        if (destroyed || gen != playbackGeneration) return@post
                        if (!tryNextSource(lastPositionMs, gen)) {
                            overlayToast("MPV: $reason")
                            isBuffering = false
                            playbackStopped = true
                            overlayBuffering(false)
                            showFreezeFrame()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startEngine(seekToMs: Long, gen: Int, seekRecoveryReload: Boolean = false) {
        if (engineExo) startExo(seekToMs, gen) else startMpv(seekToMs, gen, seekRecoveryReload)
    }

    // Exo start: same remembered-position contract as
    // startMpv -- resume/source/episode/reconnect all load
    // at seekToMs, pause state preserved, subtitles OFF
    // until a panel pick, Hindi auto-audio on tracks.
    private fun startExo(seekToMs: Long, gen: Int) {
        seekRecoveryStreak = 0
        lastUserSeekAtMs = System.currentTimeMillis()
        lastUserSeekTargetMs = if (seekToMs > 2_000L) seekToMs else -1L
        seekPendingFromMs = 0L
        seekPendingTargetMs = if (seekToMs > 0L) seekToMs else -1L
        seekPendingAtMs = lastUserSeekAtMs
        mpvSurface.visibility = View.VISIBLE
        if (::subtitleView.isInitialized) subtitleView.visibility = View.VISIBLE
        mpvFileLoaded = false
        mpvStartFileSeen = true
        mpvFirstFrameRendered = false
        mpvPendingSeekMs = -1L
        mpvHwdecCurrent = "exo"
        mpvPendingUrl = activeTorrentHttpUrl ?: streamUrl
        mpvQualityAuto = true
        mpvActive = true
        mpvActiveGen = gen
        val engine = exo ?: ExoEngine(this, mpvSurface, exoListener).also { exo = it }
        val headers = parseStreamHeaders(streamHeadersJson)
            .filterKeys {
                !it.equals("User-Agent", true) && !it.equals("Range", true) &&
                    !it.equals("Host", true)
            }
        val ua = parseStreamHeaders(streamHeadersJson).entries
            .firstOrNull { it.key.equals("User-Agent", true) }?.value ?: DEFAULT_UA
        plog("exo load gen=$gen seekMs=$seekToMs")
        engine.load(
            url = mpvPendingUrl,
            headers = headers,
            userAgent = ua,
            startMs = seekToMs,
            playWhenReady = !userPaused && !focusPaused,
            swDecoder = PlayerPrefs.getDecoderMode(this) == PlayerPrefs.DECODER_SW,
            externalSubs = externalSubsForSource(),
        )
        engine.applyPrefs(currentSpeed, muted)
        applySubtitleStyle()
    }

    private fun externalSubsForSource(): List<Triple<String, String, String>> {
        val out = mutableListOf<Triple<String, String, String>>()
        try {
            val arr = JSONArray(sourcesJson)
            var subs: JSONArray? = null
            for (i in 0 until arr.length()) {
                val r = arr.optJSONArray(i) ?: continue
                if (r.optString(2) == streamUrl) {
                    subs = r.optJSONArray(6)
                    break
                }
            }
            if (subs == null) return out
            val seen = HashSet<String>()
            for (i in 0 until subs.length()) {
                if (out.size >= 20) break
                val o = subs.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (!(url.startsWith("http://") || url.startsWith("https://"))) continue
                if (!seen.add(url)) continue
                val lang = o.optString("lang").ifBlank { "Subtitle" }
                val mime = when {
                    url.contains(".vtt", true) -> "text/vtt"
                    url.contains(".ass", true) || url.contains(".ssa", true) -> "text/x-ssa"
                    url.contains(".ttml", true) -> "application/ttml+xml"
                    else -> "application/x-subrip"
                }
                out.add(Triple(url, lang, mime))
            }
        } catch (_: Throwable) {
        }
        return out
    }

    // Lazy: an MPV session must not instantiate any Exo
    // listener (Exo totally sleeps, KING 2026-12-27).
    private val exoListener by lazy { object : ExoEngine.Listener {
        override fun onExoState(state: Int) {
            if (destroyed || !engineExo) return
            val gen = mpvActiveGen
            when (state) {
                ExoPlayerState.STATE_BUFFERING -> {
                    if (!userPaused) {
                        isBuffering = true
                        overlayBuffering(true)
                        showFreezeFrame()
                    }
                }
                ExoPlayerState.STATE_READY -> {
                    mpvFileLoaded = true
                    isBuffering = false
                    overlayBuffering(false)
                    exoPoll()
                    if (!hasReportedStart) {
                        plog(
                            "exo ready seekable=${exo?.isSeekable()} " +
                                "estimate=${exo?.estimateSeekActive} " +
                                "durMs=$lastDurationMs posMs=$lastPositionMs",
                        )
                    }
                    refreshExoTracks()
                    if (!hasReportedStart) onPlaybackReadyCommon(gen)
                    hideFreezeFrame()
                    sendState()
                }
                ExoPlayerState.STATE_ENDED -> {
                    exoPoll()
                    handleStreamEnd(gen, eofReached = true)
                }
                ExoPlayerState.STATE_IDLE -> Unit
            }
        }

        override fun onExoError(message: String, httpCode: Int) {
            if (destroyed || !engineExo) return
            plog("exo error http=$httpCode: $message")
            mpvLastErrorLog = message
            mpvLastHttpErrorCode = httpCode
            mpvLastHttpErrorAtMs = System.currentTimeMillis()
            // Definitive HTTP answer = dead source, skip the
            // stale-signal hold; 408/429 are transient.
            val definitive = httpCode in 400..499 && httpCode != 408 && httpCode != 429
            handleStreamEnd(mpvActiveGen, failed = true, definitiveFail = definitive)
        }

        override fun onExoFirstFrame() {
            if (destroyed || !engineExo) return
            mpvFirstFrameRendered = true
            onRealFrameShown()
            sendState()
        }

        override fun onExoVideoSize(width: Int, height: Int, rotation: Int, fps: Double) {
            if (width > 0 && height > 0) {
                mpvDisplayW = width
                mpvDisplayH = height
                mpvVideoRotation = rotation
                lastKnownVideoRatio = width.toFloat() / height.toFloat()
                applyExoSurfaceLayout()
                applyZoom()
            }
        }

        override fun onExoTracks(tracks: Tracks) {
            if (destroyed || !engineExo) return
            refreshExoTracks()
        }

        override fun onExoCues(cues: CueGroup) {
            if (::subtitleView.isInitialized) subtitleView.setCues(cues.cues)
        }

        override fun onExoSeekProcessed() {
            seekPendingTargetMs = -1L
            exoPoll()
            sendState()
        }
    } }

    // Exo position into the one shared seek state. A stale
    // pre-seek reading must not revert a seek another path
    // just made -- same pending-target guard as MPV.
    private fun exoPoll() {
        val engine = exo ?: return
        val dur = engine.durationMs()
        if (dur > 0L) lastDurationMs = dur
        mpvCacheTimeMs = engine.bufferedMs().coerceAtLeast(0L)
        val pos = engine.positionMs()
        if (pos < 0L) return
        val pending = seekPendingTargetMs
        if (pending >= 0L) {
            val landed = kotlin.math.abs(pos - pending) <= 8_000L ||
                (seekPendingFromMs < pending && pos >= pending) ||
                (seekPendingFromMs > pending && pos <= pending)
            val stale = System.currentTimeMillis() - seekPendingAtMs > 20_000L
            if (!landed && !stale) return
            if (landed || stale) seekPendingTargetMs = -1L
        }
        if (pos != lastPositionMs) {
            lastPositionMs = pos
            lastPosAdvanceAtMs = System.currentTimeMillis()
            lastPosAdvancePosMs = pos
        }
    }

    private fun refreshExoTracks() {
        val tracks = exo?.tracks() ?: return
        val audio = mutableListOf<MpvTrackChoice>()
        val subs = mutableListOf<MpvTrackChoice>()
        val video = mutableListOf<MpvTrackChoice>()
        val audioRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        val subRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        val videoRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        for (group in tracks.groups) {
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i)
                val lang = format.language.orEmpty().uppercase()
                val title = format.label.orEmpty()
                val label = when {
                    title.isNotBlank() && lang.isNotBlank() -> "$title ($lang)"
                    title.isNotBlank() -> title
                    lang.isNotBlank() -> lang
                    group.type == C.TRACK_TYPE_AUDIO -> "Track ${audio.size + 1}"
                    group.type == C.TRACK_TYPE_TEXT -> "Subtitle ${subs.size + 1}"
                    else -> "${format.height}p"
                }
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        audio.add(
                            MpvTrackChoice(
                                audio.size, label, selected, 0, lang, title,
                                format.channelCount.coerceAtLeast(0),
                            ),
                        )
                        audioRefs.add(group to i)
                    }
                    C.TRACK_TYPE_TEXT -> {
                        subs.add(MpvTrackChoice(subs.size, label, selected, 0, lang, title))
                        subRefs.add(group to i)
                    }
                    C.TRACK_TYPE_VIDEO -> {
                        if (format.height > 0) {
                            video.add(
                                MpvTrackChoice(
                                    video.size, "${format.height}p", selected, format.height,
                                ),
                            )
                            videoRefs.add(group to i)
                        }
                    }
                }
            }
        }
        mpvAudioTracks = audio
        mpvSubTracks = subs
        mpvVideoTracks = video
        exoAudioRefs = audioRefs
        exoSubRefs = subRefs
        exoVideoRefs = videoRefs
        mpvSurroundBoost = audio.any {
            it.selected && isSurroundAudio("", it.channels)
        }
        applyExoTrackChoices()
        sendState()
    }

    // Manual pick sticks; otherwise Hindi auto-selects;
    // subtitles stay OFF with no pick. Same rules as MPV.
    private fun applyExoTrackChoices() {
        val engine = exo ?: return
        val wantedAudio = audioChoiceLabel
        val manualAudio = if (wantedAudio != null) {
            mpvAudioTracks.filter { it.label == wantedAudio }.singleOrNull()
        } else {
            null
        }
        if (wantedAudio == null || manualAudio != null) {
            fun hindiScore(t: MpvTrackChoice): Int = when {
                t.lang.lowercase(Locale.ROOT) in setOf("hi", "hin", "hindi") -> 2
                Regex("(?i)\\b(hindi|hin)\\b").containsMatchIn(t.title) -> 1
                else -> 0
            }
            val pick = manualAudio ?: mpvAudioTracks.filter { hindiScore(it) > 0 }
                .sortedWith(
                    compareByDescending<MpvTrackChoice> { hindiScore(it) }
                        .thenByDescending { it.channels },
                )
                .firstOrNull()
            if (pick != null && !pick.selected) {
                exoAudioRefs.getOrNull(pick.id)?.let { (group, idx) ->
                    engine.selectTrack(C.TRACK_TYPE_AUDIO, group, idx)
                    plog("exo audio auto-pick label=${pick.label} manual=${manualAudio != null}")
                }
            }
        }
        val wantedSub = subChoiceLabel
        if (wantedSub == null) {
            if (mpvSubTracks.any { it.selected }) {
                engine.selectTrack(C.TRACK_TYPE_TEXT, null, 0)
            }
        } else if (mpvSubTracks.none { it.selected }) {
            val matches = mpvSubTracks.filter { it.label == wantedSub }
            if (matches.size == 1) {
                exoSubRefs.getOrNull(matches[0].id)?.let { (group, idx) ->
                    engine.selectTrack(C.TRACK_TYPE_TEXT, group, idx)
                }
            }
        }
        if (mpvQualityAuto) engine.setAutoQualityCap(autoHeightCap())
    }

    // Exo does not letterbox a raw SurfaceView, so the
    // surface box itself is fit to the video aspect inside
    // the container; format modes then scale the container
    // in applyZoom, exactly like MPV HW+ view-scaling.
    private fun applyExoSurfaceLayout() {
        if (!engineExo || !::mpvSurface.isInitialized || !::videoContainer.isInitialized) return
        val cw = videoContainer.width
        val ch = videoContainer.height
        if (cw <= 0 || ch <= 0) return
        val rawW = if (mpvVideoRotation % 180 != 0) mpvDisplayH else mpvDisplayW
        val rawH = if (mpvVideoRotation % 180 != 0) mpvDisplayW else mpvDisplayH
        if (rawW <= 0 || rawH <= 0) return
        val videoAR = rawW.toFloat() / rawH.toFloat()
        val screenAR = cw.toFloat() / ch.toFloat()
        val w: Int
        val h: Int
        if (videoAR >= screenAR) {
            w = cw
            h = (cw / videoAR).roundToInt().coerceAtLeast(2)
        } else {
            h = ch
            w = (ch * videoAR).roundToInt().coerceAtLeast(2)
        }
        val lp = mpvSurface.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            mpvSurface.layoutParams = lp
        }
    }

    private fun applySubtitleStyle() {
        if (!::subtitleView.isInitialized) return
        val fg = (subStyleOpacity * 255).toInt().coerceIn(0, 255) shl 24 or subStyleColor
        val bg = (subStyleAlpha * 255).toInt().coerceIn(0, 255) shl 24 or subStyleBox
        subtitleView.setStyle(
            CaptionStyleCompat(
                fg, bg, Color.TRANSPARENT,
                when (subStyleEdge) {
                    2 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
                    1 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
                    else -> CaptionStyleCompat.EDGE_TYPE_NONE
                },
                Color.BLACK, null,
            ),
        )
        subtitleView.setFixedTextSize(
            android.util.TypedValue.COMPLEX_UNIT_SP,
            (20.0 * subStyleSize).toFloat(),
        )
    }

    private fun engineSetPaused(paused: Boolean) {
        if (engineExo) {
            exo?.setPlayWhenReady(!paused)
        } else if (mpvActive) {
            mpvExec { it.setPropertyBoolean("pause", paused) }
        }
    }

    private fun startMpv(seekToMs: Long, gen: Int, seekRecoveryReload: Boolean = false) {
        // Arm the seek-fail recovery guard for the loadfile
        // start seek (resume, source/episode switch,
        // reconnect): its range request can fail with HTTP
        // 429 and jump position to end exactly like a user
        // seek. A recovery reload keeps the streak so the
        // cap bounds the chain; any fresh load resets it.
        if (!seekRecoveryReload) seekRecoveryStreak = 0
        lastUserSeekAtMs = System.currentTimeMillis()
        lastUserSeekTargetMs = if (seekToMs > 2_000L) seekToMs else -1L
        // The loadfile start seek is a pending seek like
        // any other: stale time-pos must not revert it.
        seekPendingFromMs = 0L
        seekPendingTargetMs = if (seekToMs > 0L) seekToMs else -1L
        seekPendingAtMs = lastUserSeekAtMs
        mpvSurface.visibility = View.VISIBLE
        mpvFileLoaded = false
        mpvStartFileSeen = false
        mpvFirstFrameRendered = false
        mpvPendingSeekMs = if (seekToMs > 0L) seekToMs else -1L
        mpvStartTimeApplied = false
        mpvHwdecCurrent = null
        mpvPendingUrl = activeTorrentHttpUrl ?: qualityLoadUrl ?: streamUrl
        mpvActive = true
        mpvActiveGen = gen
        val output = mpvSurface.holder.surface
        if (mpvSurfaceReady && output?.isValid == true) {
            val (rw, rh) = renderSize(mpvSurface.width, mpvSurface.height)
            attachMpvSurfaceAndLoad(output, rw, rh)
        }
        // If the surface is not ready yet, surfaceCreated attaches and loads.
    }

    // Runs inside mpvExecutor only.
    private fun mpvSurroundBoostLocked(m: MPVLib): Boolean {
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

    private fun readMpvTracksLocked(m: MPVLib): Pair<List<MpvTrackChoice>, List<MpvTrackChoice>> {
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
            val channels = if (type == "audio") {
                m.getPropertyInt("track-list/$i/demux-channel-count") ?: 0
            } else {
                0
            }
            when (type) {
                "audio" -> audio.add(
                    MpvTrackChoice(id, label, selected, 0, lang, title, channels),
                )
                "sub" -> subs.add(MpvTrackChoice(id, label, selected, 0, lang, title))
            }
        }
        return audio to subs
    }

    // Auto Hindi audio (KING 2026-12-23): a manual panel pick
    // sticks; otherwise the Hindi track wins -- lang tag first,
    // then title, more channels first among equals. Runs on
    // the mpv executor; returns tracks with selected updated.
    private fun applyAudioChoiceLocked(
        m: MPVLib,
        audio: List<MpvTrackChoice>,
    ): List<MpvTrackChoice> {
        if (audio.isEmpty()) return audio
        val wanted = audioChoiceLabel
        val manual = if (wanted != null) {
            audio.filter { it.label == wanted }.singleOrNull()
        } else {
            null
        }
        // Manual pick exists but its label is duplicated on
        // this source: keep whatever is selected instead of
        // letting Hindi auto-select override the user's pick.
        if (wanted != null && manual == null) return audio
        fun hindiScore(t: MpvTrackChoice): Int = when {
            t.lang.lowercase(Locale.ROOT) in setOf("hi", "hin", "hindi") -> 2
            Regex("(?i)\\b(hindi|hin)\\b").containsMatchIn(t.title) -> 1
            else -> 0
        }
        val pick = manual ?: audio.filter { hindiScore(it) > 0 }
            .sortedWith(
                compareByDescending<MpvTrackChoice> { hindiScore(it) }
                    .thenByDescending { it.channels },
            )
            .firstOrNull()
            ?: return audio
        if (audio.any { it.id == pick.id && it.selected }) return audio
        m.setPropertyInt("aid", pick.id)
        plog(
            "audio auto-pick id=${pick.id} label=${pick.label} " +
                "manual=${manual != null}",
        )
        return audio.map { it.copy(selected = it.id == pick.id) }
    }

    // HLS/DASH variants surface as separate video tracks in
    // mpv; more than one distinct height means the stream
    // really offers a quality choice (KING 2026-12-23).
    private fun readMpvVideoTracksLocked(m: MPVLib): Pair<List<MpvTrackChoice>, Boolean> {
        val count = m.getPropertyInt("track-list/count") ?: 0
        val video = mutableListOf<MpvTrackChoice>()
        val heightRe = Regex("(\\d{3,4})p\\b", RegexOption.IGNORE_CASE)
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "video") continue
            val id = m.getPropertyInt("track-list/$i/id") ?: continue
            val selected = m.getPropertyBoolean("track-list/$i/selected") ?: false
            var h = m.getPropertyInt("track-list/$i/demux-h") ?: 0
            if (h <= 0) {
                val title = m.getPropertyString("track-list/$i/title").orEmpty()
                h = heightRe.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
            if (h <= 0) continue
            video.add(MpvTrackChoice(id, "${h}p", selected, h))
        }
        val auto = m.getPropertyString("vid")?.lowercase() == "auto"
        return video to auto
    }

    // Auto quality cap for multi-track (DASH) streams: vid
    // auto picks the tallest track (4K decode on a 1080p
    // phone). Cap at display/1080p; a manual pick (vid id)
    // is never touched.
    @Volatile private var cachedHeightCap = 0
    private fun autoHeightCap(): Int {
        if (cachedHeightCap > 0) return cachedHeightCap
        val dm = resources.displayMetrics
        val shortSide = min(dm.widthPixels, dm.heightPixels)
        cachedHeightCap = if (shortSide > 0) min(1080, shortSide) else 1080
        return cachedHeightCap
    }

    private fun capAutoVideoLocked(
        m: MPVLib,
        video: Pair<List<MpvTrackChoice>, Boolean>,
    ): Pair<List<MpvTrackChoice>, Boolean> {
        if (!video.second) return video
        val cap = autoHeightCap()
        val selected = video.first.firstOrNull { it.selected } ?: return video
        if (selected.height <= cap) return video
        val pick = video.first.filter { it.height in 1..cap }
            .maxByOrNull { it.height } ?: return video
        m.setPropertyInt("vid", pick.id)
        plog("quality auto-cap ${selected.height}p -> ${pick.height}p cap=$cap")
        return video.first.map { it.copy(selected = it.id == pick.id) } to true
    }

    // External subtitles (CS3/addon) for the active source,
    // row index 6: added cached (not selected — subtitles
    // stay OFF until a panel pick), then they show in the
    // subtitle panel like embedded tracks.
    private fun addExternalSubsLocked(m: MPVLib) {
        try {
            val arr = JSONArray(sourcesJson)
            var subs: JSONArray? = null
            for (i in 0 until arr.length()) {
                val r = arr.optJSONArray(i) ?: continue
                if (r.optString(2) == streamUrl) {
                    subs = r.optJSONArray(6)
                    break
                }
            }
            if (subs == null) return
            val seen = HashSet<String>()
            var added = 0
            for (i in 0 until subs.length()) {
                if (added >= 20) break
                val o = subs.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (!(url.startsWith("http://") || url.startsWith("https://"))) continue
                if (!seen.add(url)) continue
                val lang = o.optString("lang").ifBlank { "Subtitle" }
                m.command(arrayOf("sub-add", url, "cached", lang, lang))
                added++
            }
            if (added > 0) plog("external subs added=$added")
        } catch (_: Throwable) {
        }
    }

    private fun refreshMpvTracks() {
        if (!mpvActive) return
        val gen = playbackGeneration
        mpvExec { m ->
            var tracks = readMpvTracksLocked(m)
            tracks = applyAudioChoiceLocked(m, tracks.first) to tracks.second
            val video = capAutoVideoLocked(m, readMpvVideoTracksLocked(m))
            mpvSurroundBoost = mpvSurroundBoostLocked(m)
            // Late tracks must not auto-turn subtitles on.
            if (subChoiceLabel == null && tracks.second.any { it.selected }) {
                m.setPropertyString("sid", "no")
                tracks = tracks.first to tracks.second.map { it.copy(selected = false) }
            }
            // A subtitle pick re-applies only on a unique label;
            // duplicates keep the current selection untouched.
            val wantedSub = subChoiceLabel
            if (wantedSub != null && tracks.second.none { it.selected }) {
                val matches = tracks.second.filter { it.label == wantedSub }
                if (matches.size == 1) {
                    m.setPropertyInt("sid", matches[0].id)
                    tracks = tracks.first to tracks.second.map {
                        it.copy(selected = it.id == matches[0].id)
                    }
                }
            }
            handler.post {
                if (!destroyed && gen == playbackGeneration) {
                    mpvAudioTracks = tracks.first
                    mpvSubTracks = tracks.second
                    mpvVideoTracks = video.first
                    mpvQualityAuto = video.second
                    applyLivePreferences()
                    sendState()
                }
            }
        }
    }

    // True only when the size really changed: the frame keeps
    // its exact size/position through loading and resume, no
    // VO reconfigure jump on a same-size callback.
    private fun sendSurfaceSize(w: Int, h: Int): Boolean {
        val size = "${w}x${h}"
        if (size == lastSurfaceSize) return false
        lastSurfaceSize = size
        mpvExec { it.setPropertyString("android-surface-size", size) }
        return true
    }

    private fun applyMpvAspect() {
        if (engineExo) {
            applyExoSurfaceLayout()
            handler.post { applyZoom() }
            return
        }
        if (!mpvActive) return
        val mode = formatMode % 5
        val viewScaled = mpvVo == "mediacodec_embed"
        mpvExec { m ->
            if (viewScaled) {
                // Keep mediacodec_embed at clean baseline fit; View transform handles all modes at 0 extra RAM.
                m.setPropertyString("video-aspect-override", "no")
                m.setPropertyDouble("panscan", 0.0)
                m.setPropertyString("keepaspect", "yes")
            } else {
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
        handler.post { applyZoom() }
    }

    // Zoom scales the video container AND the freeze/poster
    // frame above it: scaling only the container left the
    // freeze frame unzoomed, so pinch during loading/pause
    // looked dead and then jumped when the frame faded.
    // On HW+ (mediacodec_embed), aspect modes (Fill/Stretch/16:9/4:3)
    // are also applied via View scaleX/scaleY at zero extra GPU RAM.
    private fun applyZoom() {
        if (!::videoContainer.isInitialized) return
        if (isInPictureInPictureMode) {
            videoContainer.scaleX = 1f
            videoContainer.scaleY = 1f
            videoContainer.translationX = 0f
            videoContainer.translationY = 0f
            if (::freezeView.isInitialized) {
                freezeView.scaleX = 1f
                freezeView.scaleY = 1f
                freezeView.translationX = 0f
                freezeView.translationY = 0f
            }
            return
        }
        val z = zoomScale.coerceIn(1f, 3f)
        zoomScale = z
        if (z <= 1.001f) {
            panXFrac = 0f
            panYFrac = 0f
        }
        val maxFrac = (z - 1f) / 2f
        panXFrac = panXFrac.coerceIn(-maxFrac, maxFrac)
        panYFrac = panYFrac.coerceIn(-maxFrac, maxFrac)

        var ax = 1f
        var ay = 1f
        if (mpvVo == "mediacodec_embed" || engineExo) {
            val cw = videoContainer.width.takeIf { it > 0 } ?: root.width
            val ch = videoContainer.height.takeIf { it > 0 } ?: root.height
            val rawW = if (mpvVideoRotation % 180 != 0) mpvDisplayH else mpvDisplayW
            val rawH = if (mpvVideoRotation % 180 != 0) mpvDisplayW else mpvDisplayH
            val videoAR = if (rawW > 0 && rawH > 0) rawW.toFloat() / rawH.toFloat() else lastKnownVideoRatio
            if (cw > 0 && ch > 0 && videoAR > 0f) {
                val screenAR = cw.toFloat() / ch.toFloat()
                when (formatMode % 5) {
                    1 -> { // Fill (uniform cover)
                        val cover = if (videoAR >= screenAR) videoAR / screenAR else screenAR / videoAR
                        ax = cover
                        ay = cover
                    }
                    2 -> { // Stretch
                        if (videoAR >= screenAR) ay = videoAR / screenAR
                        else ax = screenAR / videoAR
                    }
                    3, 4 -> { // 16:9 or 4:3
                        val targetAR = if (formatMode % 5 == 3) 16f / 9f else 4f / 3f
                        val fitW = if (videoAR >= screenAR) 1f else videoAR / screenAR
                        val fitH = if (videoAR >= screenAR) screenAR / videoAR else 1f
                        val tgtW = if (targetAR >= screenAR) 1f else targetAR / screenAR
                        val tgtH = if (targetAR >= screenAR) screenAR / targetAR else 1f
                        ax = (tgtW / fitW).coerceIn(0.25f, 4f)
                        ay = (tgtH / fitH).coerceIn(0.25f, 4f)
                    }
                }
            }
        }
        videoContainer.scaleX = ax * z
        videoContainer.scaleY = ay * z
        videoContainer.translationX = panXFrac * videoContainer.width
        videoContainer.translationY = panYFrac * videoContainer.height
        if (::freezeView.isInitialized) {
            freezeView.scaleX = z
            freezeView.scaleY = z
            freezeView.translationX = panXFrac * freezeView.width
            freezeView.translationY = panYFrac * freezeView.height
        }
    }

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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Wired headset hook / some OEM earbuds deliver media
        // keys straight to the foreground activity instead of
        // the session; catch those here too (KING 2026-12-23).
        if (handleMediaKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && muted) {
                muted = false
                applyLivePreferences()
                sendState()
            }
            handler.postDelayed({ overlayUpdateVolume(getSystemVolumePct()) }, 60)
        }
        return super.onKeyDown(keyCode, event)
    }

    // Loading starting frame (KING 2026-12-23): before the
    // first real frame, a blurred poster (poster quality is
    // low, so blur is what makes it look right) with the
    // breathing logo over it; no poster = plain dark + logo.
    // The poster fades in over the dark backdrop and fades
    // out over the first real frame, so neither swap flashes.
    // Once a real frame has shown, loading sits on that
    // frame itself and the poster never comes back.
    private fun showFreezeFrame() {
        if (destroyed || !::freezeView.isInitialized) return
        if (isInPictureInPictureMode) {
            forceHideFreezeFrame()
            return
        }
        if (realFrameShown) {
            fadeOutFreezeFrame()
            return
        }
        freezeView.animate().cancel()
        freezeFading = false
        freezeView.alpha = 1f
        freezeView.setBackgroundColor(Color.BLACK)
        val bmp = posterBitmap
        if (bmp != null && !bmp.isRecycled) {
            if (freezeView.tag != posterBitmapUrl) {
                freezeView.tag = posterBitmapUrl
                val drawable = BitmapDrawable(resources, bmp)
                drawable.alpha = 0
                freezeView.setImageDrawable(drawable)
                posterFadeAnimator?.cancel()
                posterFadeAnimator = ValueAnimator.ofInt(0, 255).apply {
                    duration = 320L
                    addUpdateListener { drawable.alpha = it.animatedValue as Int }
                    start()
                }
            }
        } else if (freezeView.tag != null) {
            posterFadeAnimator?.cancel()
            freezeView.tag = null
            freezeView.setImageDrawable(null)
        }
        val lp = freezeView.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && (lp.width != FrameLayout.LayoutParams.MATCH_PARENT ||
                lp.height != FrameLayout.LayoutParams.MATCH_PARENT)) {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.CENTER
            freezeView.layoutParams = lp
        }
        freezeView.visibility = View.VISIBLE
    }

    private fun fadeOutFreezeFrame() {
        if (!::freezeView.isInitialized) return
        if (freezeView.visibility != View.VISIBLE || freezeFading) return
        freezeFading = true
        posterFadeAnimator?.cancel()
        freezeView.animate().cancel()
        freezeView.animate()
            .alpha(0f)
            .setDuration(340L)
            .withEndAction {
                // A cancelled fade (episode switch mid-fade)
                // must not hide the backdrop show() just put up.
                if (freezeFading) {
                    freezeFading = false
                    freezeView.visibility = View.GONE
                    freezeView.alpha = 1f
                    // Release the full-screen poster texture
                    // HWUI holds for this view; the small
                    // bitmap itself stays for reuse. gfx is
                    // the biggest pool at the OOM peak.
                    freezeView.tag = null
                    freezeView.setImageDrawable(null)
                }
            }
            .start()
    }

    private fun forceHideFreezeFrame() {
        if (!::freezeView.isInitialized) return
        posterFadeAnimator?.cancel()
        freezeView.animate().cancel()
        freezeFading = false
        freezeView.alpha = 1f
        freezeView.visibility = View.GONE
    }

    private fun hideFreezeFrame() {
        if (!::freezeView.isInitialized) return
        if (destroyed || isInPictureInPictureMode) {
            forceHideFreezeFrame()
            return
        }
        // Before the first frame the poster/dark backdrop is
        // the starting frame: pausing or a seek landing must
        // not strip it to black. It only leaves, fading,
        // once a real frame is on screen.
        if (!realFrameShown) return
        fadeOutFreezeFrame()
    }

    private fun syncFreezeFrame() {
        val loading = isBuffering || !hasReportedStart || !firstFrameRendered()
        if (loading) showFreezeFrame() else hideFreezeFrame()
    }


    private fun applyFreezeAspect() {
        // Poster backdrop is CENTER_CROP full screen: no
        // aspect layout to apply.
    }


    private fun onRealFrameShown() {
        realFrameShown = true
        // Fade the blurred poster out over the real frame,
        // even if buffering continues on that frame.
        fadeOutFreezeFrame()
    }

    private fun captureFreezeNow() {
        // Freeze-frame capture stays off (KING 2026-12-23):
        // loading sits on the frame as it is, no flash.
    }

    private fun maybeCaptureFreezeFrame() {
        // Off with the freeze frame (KING 2026-12-23).
    }


    private fun loadPosterFreeze(
        url: String = streamPoster,
        replaceExisting: Boolean = false,
    ) {
        val clean = url.trim()
        if (clean.isBlank() ||
            !(clean.startsWith("http://", true) || clean.startsWith("https://", true))
        ) {
            if (replaceExisting) clearPosterBitmap()
            syncFreezeFrame()
            return
        }
        if (clean == posterBitmapUrl && posterBitmap != null) {
            syncFreezeFrame()
            return
        }
        // A different title/episode must not keep showing the
        // old poster while the new one loads: dark + logo
        // until it lands, then it fades in.
        clearPosterBitmap()
        val gen = ++posterLoadGen
        syncFreezeFrame()
        Thread {
            val bmp = runCatching { fetchBlurredPoster(clean) }.getOrNull()
            handler.post {
                if (destroyed || gen != posterLoadGen) {
                    bmp?.recycle()
                    return@post
                }
                if (bmp != null) {
                    posterBitmap = bmp
                    posterBitmapUrl = clean
                    if (::freezeView.isInitialized) freezeView.tag = null
                }
                syncFreezeFrame()
            }
        }.apply { isDaemon = true; start() }
    }

    private fun clearPosterBitmap() {
        posterLoadGen++
        posterFadeAnimator?.cancel()
        if (::freezeView.isInitialized) {
            freezeView.tag = null
            freezeView.setImageDrawable(null)
        }
        posterBitmap?.recycle()
        posterBitmap = null
        posterBitmapUrl = ""
    }

    // Download, shrink hard and box-blur: the small bitmap
    // scaled back up full screen is the blur, and poster
    // quality stops mattering. A dark wash keeps the logo
    // and controls readable over it.
    private fun fetchBlurredPoster(url: String): Bitmap? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 5_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", DEFAULT_UA)
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 4 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 128 &&
                bounds.outHeight / (sample * 2) >= 72
            ) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null
            val smallW = 72
            val smallH = max(24, (72f * decoded.height / decoded.width).roundToInt())
                .coerceAtMost(160)
            val small = Bitmap.createScaledBitmap(decoded, smallW, smallH, true)
            if (small !== decoded) decoded.recycle()
            val blurred = boxBlur(small, radius = 3, passes = 2)
            if (blurred !== small) small.recycle()
            val out = blurred.copy(Bitmap.Config.ARGB_8888, true) ?: return blurred
            if (out !== blurred) blurred.recycle()
            Canvas(out).drawColor(Color.argb(96, 0, 0, 0))
            return out
        } finally {
            conn.disconnect()
        }
    }

    private fun boxBlur(src: Bitmap, radius: Int, passes: Int): Bitmap {
        var current = src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val w = current.width
        val h = current.height
        if (w <= 2 || h <= 2) return current
        val pixels = IntArray(w * h)
        val tmp = IntArray(w * h)
        repeat(passes) {
            current.getPixels(pixels, 0, w, 0, 0, w, h)
            // Horizontal pass.
            for (y in 0 until h) {
                var r = 0; var g = 0; var b = 0; var count = 0
                for (x in -radius until w) {
                    val addX = x + radius
                    if (addX in 0 until w) {
                        val c = pixels[y * w + addX]
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); count++
                    }
                    val subX = x - radius - 1
                    if (subX in 0 until w) {
                        val c = pixels[y * w + subX]
                        r -= Color.red(c); g -= Color.green(c); b -= Color.blue(c); count--
                    }
                    if (x in 0 until w && count > 0) {
                        tmp[y * w + x] = Color.rgb(r / count, g / count, b / count)
                    }
                }
            }
            // Vertical pass.
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var count = 0
                for (y in -radius until h) {
                    val addY = y + radius
                    if (addY in 0 until h) {
                        val c = tmp[addY * w + x]
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c); count++
                    }
                    val subY = y - radius - 1
                    if (subY in 0 until h) {
                        val c = tmp[subY * w + x]
                        r -= Color.red(c); g -= Color.green(c); b -= Color.blue(c); count--
                    }
                    if (y in 0 until h && count > 0) {
                        pixels[y * w + x] = Color.rgb(r / count, g / count, b / count)
                    }
                }
            }
            current.setPixels(pixels, 0, w, 0, 0, w, h)
        }
        return current
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                var nextTickMs = 500L
                try {
                if (!destroyed && !(activityPaused && !isInPictureInPictureMode)) {
                    maybeCaptureFreezeFrame()
                    syncFreezeFrame()
                }
                if (!destroyed && engineExo && mpvActive) exoPoll()
                if (!destroyed && overlayReady && !(activityPaused && !isInPictureInPictureMode)) {
                    val nowMs = System.currentTimeMillis()
                    // Fast 500ms cadence only while UI/state is actively changing;
                    // skip hidden-HUD JS updates when there are no chapter skip pills.
                    val fastCadence = panelOpen || userPaused ||
                        isBuffering || !hasReportedStart
                    val needsOverlayTick = !isInPictureInPictureMode &&
                        (controlsVisible || fastCadence || chapters.isNotEmpty())
                    if (needsOverlayTick && (fastCadence || nowMs - lastTickSendAtMs >= 1_000L)) {
                        lastTickSendAtMs = nowMs
                        sendState()
                    }
                    nextTickMs = if (fastCadence) 500L else 1_000L
                    // Loading watchdog: no first frame in 40s, or
                    // buffering with no position advance for 45s,
                    // falls into the same reconnect/next-source
                    // path as a stream error instead of hanging.
                    if (mpvActive && !playbackStopped && !userPaused &&
                        !focusPaused && !torrentWaitingMeta && watchdogGen != playbackGeneration
                    ) {
                        val noFrameLimitMs = if (activeTorrentHttpUrl != null) 90_000L else 40_000L
                        val noFrame = !mpvFirstFrameRendered &&
                            nowMs - playbackStartedAtMs > noFrameLimitMs
                        val stalled = hasReportedStart && isBuffering &&
                            lastPosAdvanceAtMs > 0L &&
                            nowMs - lastPosAdvanceAtMs > 45_000L &&
                            // Bank ahead means the stream is alive;
                            // a stuck position reading alone must
                            // not auto-switch/close (KING log
                            // 2026-12-23: switches at stale resume).
                            mpvCacheTimeMs <= lastPositionMs + 2_000L
                        if (noFrame || stalled) {
                            watchdogGen = playbackGeneration
                            plog("watchdog fallback noFrame=$noFrame stalled=$stalled")
                            // No frame at all: next source first,
                            // reconnecting the same dead load last.
                            if (!(noFrame && tryNextSource(lastPositionMs, playbackGeneration))) {
                                handleStreamEnd(playbackGeneration, false, true)
                            }
                        }
                    }
                    // Save resume point every 5s while playing, so a crash
                    // or force-stop does not lose the whole session.
                    val now = System.currentTimeMillis()
                    // Memory evidence + self-shed: sixth
                    // oom_kill (KING 2026-12-23 16:51 log)
                    // landed ~10s after the first frame with
                    // the last sample at PSS 222MB (gfx 88,
                    // native 41, avail 1386MB) -- the 20s
                    // cadence never saw the peak: cache caps
                    // filling, codec buffers and libplacebo
                    // FBOs all allocate in that first window.
                    // Sample every 3s for the first 90s, then
                    // 20s; and shed before the killer does:
                    // at PSS >= 285MB drop the demuxer bank,
                    // overlay cache and poster (re-buffer
                    // beats process death), at >= 310MB also
                    // shrink the cache ceiling live. Trim
                    // callbacks never arrived before any of
                    // the six kills, so waiting for the
                    // system is waiting too long.
                    val memIntervalMs =
                        if (now - playbackStartedAtMs < 90_000L) 5_000L else 15_000L
                    if (hasReportedStart && now - lastMemLogAtMs >= memIntervalMs) {
                        lastMemLogAtMs = now
                        val mi = android.os.Debug.MemoryInfo()
                        android.os.Debug.getMemoryInfo(mi)
                        val st = mi.memoryStats
                        fun mb(k: String) = (st[k]?.toLongOrNull() ?: 0L) / 1024
                        val am = getSystemService(android.content.Context.ACTIVITY_SERVICE)
                            as android.app.ActivityManager
                        val sys = android.app.ActivityManager.MemoryInfo()
                        am.getMemoryInfo(sys)
                        val aheadSec = ((mpvCacheTimeMs - lastPositionMs) / 1000)
                            .coerceAtLeast(0)
                        val pssMb = mi.totalPss / 1024
                        val (rssMb, procSnap) = readProcMemSnapshot()
                        plog(
                            "memory pssMb=$pssMb rssMb=$rssMb " +
                                "otherMb=${mi.otherPss / 1024} " +
                                "gfxMb=${mb("summary.graphics")} " +
                                "nativeMb=${mb("summary.native-heap")} " +
                                "javaMb=${mb("summary.java-heap")} " +
                                "codeMb=${mb("summary.code")} " +
                                "systemMb=${mb("summary.system")} " +
                                "availMb=${sys.availMem / 1048576} " +
                                "lowMem=${sys.lowMemory} " +
                                "hwdec=${mpvHwdecCurrent ?: "-"} " +
                                "cacheAheadSec=$aheadSec " +
                                "video=${mpvDisplayW}x${mpvDisplayH} " +
                                "pip=$isInPictureInPictureMode " +
                                "paused=$activityPaused " +
                                procSnap,
                        )
                        if (pssMb >= 260 && mpvActive &&
                            now - lastMemShedAtMs >= 30_000L
                        ) {
                            lastMemShedAtMs = now
                            plog("memory shed pssMb=$pssMb")
                            if (::overlay.isInitialized) overlay.trimCaches()
                            if (realFrameShown) clearPosterBitmap()
                            // No drop-buffers: it seeks, and in
                            // KING log 2026-12-23 17:19-17:22 every
                            // shed reset position to the loadfile
                            // start, desynced audio ~60s, rebuffered
                            // and saved a stale resume. Shrinking
                            // the ceilings lets the bank drain as
                            // playback consumes it, no seek.
                            val nextCap = minOf(mpvDemuxCapMiB, if (pssMb >= 285) 64 else 128)
                            val nextBack = minOf(mpvDemuxBackMiB, if (pssMb >= 285) 8 else 16)
                            mpvDemuxCapMiB = nextCap
                            mpvDemuxBackMiB = nextBack
                            val ceil = "${nextCap}MiB"
                            val back = "${nextBack}MiB"
                            val qSamples = if (pssMb >= 285) "2" else "4"
                            val qBytes = if (pssMb >= 285) "4MiB" else "8MiB"
                            mpvExec { m ->
                                try {
                                    m.setPropertyString("demuxer-max-bytes", ceil)
                                    m.setPropertyString("demuxer-max-back-bytes", back)
                                    m.setPropertyString("vd-queue-max-samples", qSamples)
                                    m.setPropertyString("vd-queue-max-bytes", qBytes)
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                    if (hasReportedStart && !userPaused && lastPositionMs > 3000L &&
                        now - lastProgressSaveAtMs >= 3_000L
                    ) {
                        lastProgressSaveAtMs = now
                        saveCurrentProgress(capture = true, async = true, updateLastLink = false)
                    }
                } else if (activityPaused && !isInPictureInPictureMode) {
                    nextTickMs = 2_000L
                }
                } catch (t: Throwable) {
                    plog("ticker failed: ${t.javaClass.simpleName}: ${t.message}")
                }
                handler.postDelayed(this, nextTickMs)
            }
        }
        tickRunnable = r
        handler.postDelayed(r, 300)
    }

    private fun buildAudioJson(): JSONArray {
        val arr = JSONArray()
        for (c in mpvAudioTracks) {
            arr.put(JSONObject().put("name", c.label).put("on", c.selected))
        }
        return arr
    }


    private fun buildSubJson(): JSONArray {
        val arr = JSONArray()
        for (c in mpvSubTracks) {
            arr.put(JSONObject().put("name", c.label).put("on", c.selected))
        }
        return arr
    }


    // Background probe via app DoH DNS client: only a master
    // playlist body (#EXTM3U + #EXT-X-STREAM-INF) yields variants.
    // Avoids forcing Range (some HLS hosts reject it) and caps read
    // at 256 KB so probing a direct file never pulls the whole body.
    private fun discoverHlsVariants(url: String, headersJson: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        Thread {
            try {
                val hdrs = parseStreamHeaders(headersJson)
                val client = DnsSettings.client(this).newBuilder()
                    .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .cache(null)
                    .build()
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .header("Accept", "*/*")
                    .header(
                        "User-Agent",
                        hdrs.entries.firstOrNull {
                            it.key.equals("User-Agent", ignoreCase = true)
                        }?.value ?: DEFAULT_UA,
                    )
                hdrs.forEach { (k, v) ->
                    val lk = k.trim().lowercase(Locale.ROOT)
                    if (lk.isNotEmpty() && v.isNotBlank() &&
                        lk !in setOf("user-agent", "range", "host", "content-length", "connection", "transfer-encoding")
                    ) {
                        runCatching { req.header(k.trim(), v.trim()) }
                    }
                }
                client.newCall(req.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val stream = resp.body?.byteStream() ?: return@Thread
                    val buf = ByteArray(262144)
                    var total = 0
                    while (total < buf.size) {
                        val n = stream.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    val body = String(buf, 0, total, Charsets.UTF_8)
                    val variants = parseHlsMaster(body, resp.request.url.toString())
                    if (variants.size < 2) return@Thread
                    handler.post {
                        if (!destroyed && hlsMasterUrl == url) {
                            hlsVariants = variants
                            plog(
                                "hls variants heights=" +
                                    variants.joinToString(",") { "${it.height}p" },
                            )
                            sendState()
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }
    }

    private fun parseHlsMaster(body: String, baseUrl: String): List<HlsVariant> {
        val text = body.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        if (!text.startsWith("#EXTM3U") || !text.contains("#EXT-X-STREAM-INF")) {
            return emptyList()
        }
        val byHeight = LinkedHashMap<Int, HlsVariant>()
        var pendingAttrs: String? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingAttrs = line.substringAfter(':', "")
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            val attrs = pendingAttrs ?: continue
            pendingAttrs = null
            val resolution = Regex("RESOLUTION=(\\d+)x(\\d+)", RegexOption.IGNORE_CASE)
                .find(attrs)
            val nameAttr = Regex("NAME=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1).orEmpty()
            val height = resolution?.groupValues?.get(2)?.toIntOrNull()
                ?: Regex("(\\d{3,4})p\\b", RegexOption.IGNORE_CASE)
                    .find(nameAttr + " " + line)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            if (height <= 0) continue
            val bandwidth = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val variantUrl = try {
                URL(URL(baseUrl), line).toString()
            } catch (_: Throwable) {
                continue
            }
            val old = byHeight[height]
            if (old == null || bandwidth > old.bandwidth) {
                byHeight[height] = HlsVariant(height, bandwidth, variantUrl)
            }
        }
        return byHeight.values.sortedByDescending { it.height }
    }

    private fun buildQualityJson(): JSONArray {
        val arr = JSONArray()
        // One entry per height, highest first; a single height
        // is not a choice, so the Quality option stays hidden.
        val byHeight = mpvVideoTracks.groupBy { it.height }
        if (byHeight.size <= 1) {
            // HLS: variants come from the master playlist, not
            // from mpv tracks (see hlsVariants).
            val variants = hlsVariants
            if (variants.size < 2) return arr
            arr.put(
                JSONObject().put("name", "Auto").put("height", 0)
                    .put("on", hlsPickedHeight <= 0),
            )
            for (v in variants) {
                arr.put(
                    JSONObject().put("name", "${v.height}p")
                        .put("height", v.height)
                        .put("on", hlsPickedHeight == v.height),
                )
            }
            return arr
        }
        arr.put(
            JSONObject().put("name", "Auto").put("height", 0)
                .put("on", mpvQualityAuto),
        )
        for (h in byHeight.keys.sortedDescending()) {
            val on = !mpvQualityAuto && byHeight[h].orEmpty().any { it.selected }
            arr.put(JSONObject().put("name", "${h}p").put("height", h).put("on", on))
        }
        return arr
    }

    private fun sendState() {
        updateMediaSessionState()
        if (!overlayReady) return
        val durMs = max(0L, lastDurationMs)
        // One clamped pair for overlay, seekbar, remaining
        // time and episode progress: t never exceeds d.
        val posMs = if (durMs > 0L) {
            max(0L, lastPositionMs).coerceAtMost(durMs)
        } else {
            max(0L, lastPositionMs)
        }
        val paused = userPaused || focusPaused

        val qualityJson = buildQualityJson()
        val obj = JSONObject()
            .put("t", posMs / 1000.0)
            .put("d", if (durMs > 0) durMs / 1000.0 else 0.0)
            .put("paused", paused)
            .put("wait", switchingEpisode || ((isBuffering || !hasReportedStart) && !userPaused))
            .put("lost", false)
            .put("rate", currentSpeed.toDouble())
            .put("allowRate", true)
            .put("muted", muted)
            .put("volumeGain", if (engineExo) "100%" else if (mpvSurroundBoost) "170%" else "130%")
            .put("formatMode", formatMode)
            .put(
                "decoderMode",
                when {
                    engineExo -> "EXO"
                    mpvHwdecCurrent?.lowercase() == "mediacodec" -> "HW+"
                    mpvHwdecCurrent?.lowercase() == "mediacodec-copy" -> "HW"
                    mpvHwdecCurrent?.lowercase() == "no" -> "SW"
                    // Not reported yet: label follows the
                    // decoder pick, never a guess.
                    else -> if (PlayerPrefs.getHwDecodeMpv(this)) "HW" else "SW"
                },
            )
            .put("decoderPick", PlayerPrefs.getDecoderMode(this))
            .put("audio", buildAudioJson())
            .put("subs", buildSubJson())
            .put("quality", qualityJson)
            .put(
                "height",
                mpvVideoTracks.firstOrNull { it.selected }?.height
                    ?.takeIf { it > 0 } ?: hlsPickedHeight,
            )
            .put("hasMenu", qualityJson.length() > 1)
            .put("checked", true)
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
            .put(
                "timing",
                JSONObject().put("min", -30).put("max", 30)
                    .put("step", 0.5).put("value", subDelaySec),
            )
            .put("started", mpvFirstFrameRendered)
            .put("sourceIndex", activeSourceIndex())
            .put(
                "speedBps",
                when {
                    torrentWaitingMeta || activeTorrentHttpUrl != null -> TorrentEngine.activeDownloadRateBps()
                    engineExo -> exo?.speedBps() ?: 0L
                    else -> netSpeedBps
                },
            )
            .put(
                "bufAheadSec",
                if (mpvCacheTimeMs > posMs) (mpvCacheTimeMs - posMs) / 1000.0 else 0.0,
            )
        overlayUpdateState(obj)
    }

    private fun runOnOverlay(block: NativePlayerOverlay.() -> Unit) {
        if (destroyed || !::overlay.isInitialized) return
        try {
            handler.post {
                try {
                    if (!destroyed && ::overlay.isInitialized) overlay.block()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun overlaySetup(cfg: JSONObject) = runOnOverlay { setup(cfg) }
    private fun overlayUpdateState(st: JSONObject) = runOnOverlay { updateState(st) }
    private fun overlayUpdateVolume(pct: Int) = runOnOverlay { updateVolume(pct) }
    private fun overlayBuffering(buffering: Boolean) = runOnOverlay { setBuffering(buffering) }
    private fun overlayShowReload() = runOnOverlay { showReload() }
    private fun overlayHideReload() = runOnOverlay { hideReload() }
    private fun overlayToast(msg: String, durationMs: Long = 2200L) = runOnOverlay { showToast(msg, durationMs) }

    // No button may crash/close the player (KING 2026-12-23):
    // a failing command shows an error message, playback keeps
    // running. Only the intentional back/close path finishes.
    private fun playerErrorToast(cmd: String, t: Throwable) {
        plog("command failed cmd=$cmd error=${t.javaClass.simpleName}: ${t.message}")
        val safe = (t.message ?: t.javaClass.simpleName)
            .replace("\\", " ").replace("'", " ").replace("\n", " ").take(120)
        overlayToast("Error: $safe", 2600L)
        try { sendState() } catch (_: Throwable) {}
    }

    private fun refreshSourceCache() {
        if (cachedSourcesRef === sourcesJson && cachedSourceUrl === streamUrl) return
        cachedSourcesRef = sourcesJson
        cachedSourceUrl = streamUrl
        cachedSourceIndex = -1
        cachedSourceLabel = ""
        try {
            val arr = JSONArray(sourcesJson)
            for (i in 0 until arr.length()) {
                val r = arr.optJSONArray(i) ?: continue
                if (r.optString(2) == streamUrl) {
                    cachedSourceIndex = i
                    cachedSourceLabel = r.optString(0)
                    break
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun activeSourceIndex(): Int {
        refreshSourceCache()
        return cachedSourceIndex
    }

    private fun activeSourceLabel(): String {
        refreshSourceCache()
        return cachedSourceLabel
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

    private fun saveCurrentProgress(
        capture: Boolean = true,
        async: Boolean = false,
        updateLastLink: Boolean = true,
        allowNearZeroReset: Boolean = false,
    ) {
        if (capture) captureCurrentPosition()
        val key = streamKey
        val durMs = lastDurationMs
        val posMs = if (durMs > 0L) {
            max(0L, lastPositionMs).coerceAtMost(durMs)
        } else {
            max(0L, lastPositionMs)
        }
        // Newest save wins: any queued async save captured
        // before this one (e.g. pre-seek) is stale.
        val saveSeq = progressSaveSeq.incrementAndGet()
        val title = streamTitle
        val poster = streamPoster
        val url = streamUrl
        val label = activeSourceLabel()
        val appCtx = applicationContext
        val write = Runnable {
            if (saveSeq != progressSaveSeq.get()) return@Runnable
            // Never overwrite a real saved resume position with <3s unless explicitly requested.
            val existingMs = PlayerPrefs.getPositionMs(appCtx, key)
            if (!allowNearZeroReset && posMs < 3000L && existingMs >= 3000L) {
                return@Runnable
            }
            PlayerPrefs.saveProgress(
                appCtx,
                key,
                posMs,
                durMs,
                title,
                poster,
                url,
                label,
                updateLastLink,
                allowNearZeroReset,
            )
        }
        if (async) {
            try {
                progressExecutor.execute(write)
            } catch (_: Throwable) {
            }
        } else {
            write.run()
        }
    }

    private fun updateBackCallback() {
        if (::backCallback.isInitialized) {
            backCallback.isEnabled = overlayReady && (panelOpen || screenLocked)
        }
    }

    private fun saveProgressAndFinish() {
        plog("finish: save progress and close player")
        try { saveCurrentProgress() } catch (t: Throwable) {
            plog("save on close failed: ${t.message}")
        }
        // On close, sound stops too: pause+stop immediately.
        if (engineExo) {
            exo?.setPlayWhenReady(false)
            exo?.stop()
        } else if (mpvActive) {
            mpvExec { it.setPropertyBoolean("pause", true); it.command(arrayOf("stop")) }
        }
        try { abandonAudioFocus() } catch (_: Throwable) {}
        PlayerKeepAliveService.stop(this)
        finish()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.player_fade_in, R.anim.player_fade_out)
        }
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
        if (::overlay.isInitialized) overlay.setPipMode(isInPictureInPictureMode)
        // PiP window shows only the video; never the freeze frame.
        if (isInPictureInPictureMode) {
            hideFreezeFrame()
            applyZoom()
        } else {
            syncFreezeFrame()
            applyZoom()
            if (overlayReady) sendState()
        }
    }

    override fun onResume() {
        super.onResume()
        activityPaused = false
        updateMediaSessionState()
        applyImmersive()
        // After screen-off/minimize the surface dies:
        // rebind it, otherwise audio will play and video stays black
        // (KING 2026-12-22).
        handler.postDelayed({
            if (destroyed || isFinishing || !::mpvSurface.isInitialized) {
                return@postDelayed
            }
            val surf = mpvSurface.holder.surface
            if (engineExo) {
                if (!userPaused && mpvActive) engineSetPaused(false)
            } else if (mpvActive && surf?.isValid == true && !mpvSurfaceAttached) {
                attachMpvSurfaceAndLoad(surf, mpvSurface.width, mpvSurface.height)
            } else if (mpvActive) {
                // Surface stayed attached; avoid redundant VO reconfigure.
                if (!userPaused) mpvExec { it.setPropertyBoolean("pause", false) }
            }
        }, 350)
        if (wasPlayingBeforePause && !userPaused) {
            wasPlayingBeforePause = false
            if (mpvActive) engineSetPaused(false)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The player is the foreground memory peak, so the
        // trim callback must shed here too, not only in
        // MainActivity (second OOM kill, KING 2026-12-23).
        // Critical: drop the demuxer bank before the
        // low-memory killer takes the whole process; play
        // re-buffers from the network instead of dying.
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            plog("trim memory level=$level pssMb=${android.os.Debug.getPss() / 1024}")
            if (::overlay.isInitialized) overlay.trimCaches()
            DnsSettings.evictIdleConnections()
            if (realFrameShown) clearPosterBitmap()
        }
        // Drop the bank at RUNNING_LOW, not CRITICAL: at
        // the third kill no trim callback arrived before
        // LMK at all, so waiting for critical is waiting
        // too long. Re-buffer beats process death.
        if (level >= TRIM_MEMORY_RUNNING_LOW && mpvActive) {
            // Ceiling shrink only — never raise a lower cap already set by PSS shed.
            val nextCap = minOf(mpvDemuxCapMiB, 128)
            val nextBack = minOf(mpvDemuxBackMiB, 16)
            mpvDemuxCapMiB = nextCap
            mpvDemuxBackMiB = nextBack
            mpvExec { m ->
                try {
                    m.setPropertyString("demuxer-max-bytes", "${nextCap}MiB")
                    m.setPropertyString("demuxer-max-back-bytes", "${nextBack}MiB")
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onPause() {
        plog("onPause pip=$isInPictureInPictureMode")
        super.onPause()
        activityPaused = !isInPictureInPictureMode
        updateMediaSessionState()
        if (!isInPictureInPictureMode) {
            wasPlayingBeforePause = !userPaused && (hasReportedStart || mpvActive)
            saveCurrentProgress()
            if (mpvActive) engineSetPaused(true)
        }
    }

    override fun onStop() {
        plog("onStop finishing=$isFinishing")
        saveCurrentProgress()
        if (!isInPictureInPictureMode && !isChangingConfigurations) {
            if (::overlay.isInitialized) overlay.trimCaches()
            DnsSettings.evictIdleConnections()
        }
        super.onStop()
    }

    private fun readProcMemSnapshot(): Pair<Long, String> {
        val oomAdj = try {
            java.io.File("/proc/self/oom_score_adj").readText().trim()
        } catch (_: Throwable) { "?" }
        var rssMb = 0L
        var vmSwapMb = -1L
        var threads = -1
        try {
            java.io.File("/proc/self/status").useLines { lines ->
                for (line in lines) {
                    when {
                        line.startsWith("VmRSS:") ->
                            rssMb = line.filter { it.isDigit() }.toLongOrNull()?.div(1024) ?: 0L
                        line.startsWith("VmSwap:") ->
                            vmSwapMb = line.filter { it.isDigit() }.toLongOrNull()?.div(1024) ?: -1L
                        line.startsWith("Threads:") ->
                            threads = line.filter { it.isDigit() }.toIntOrNull() ?: -1
                    }
                }
            }
        } catch (_: Throwable) {}
        var memFreeMb = -1L
        var cachedMb = -1L
        var shmemMb = -1L
        var swapFreeMb = -1L
        var swapTotalMb = -1L
        try {
            java.io.File("/proc/meminfo").useLines { lines ->
                for (line in lines) {
                    fun kb() = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()?.div(1024) ?: -1L
                    when {
                        line.startsWith("MemFree:") -> memFreeMb = kb()
                        line.startsWith("Cached:") -> cachedMb = kb()
                        line.startsWith("Shmem:") -> shmemMb = kb()
                        line.startsWith("SwapFree:") -> swapFreeMb = kb()
                        line.startsWith("SwapTotal:") -> swapTotalMb = kb()
                    }
                }
            }
        } catch (_: Throwable) {}
        val fds = try {
            java.io.File("/proc/self/fd").list()?.size ?: -1
        } catch (_: Throwable) { -1 }
        return rssMb to ("oomAdj=$oomAdj vmSwapMb=$vmSwapMb threads=$threads fds=$fds " +
            "memFreeMb=$memFreeMb cachedMb=$cachedMb shmemMb=$shmemMb " +
            "swapFreeMb=$swapFreeMb/${swapTotalMb}")
    }

    override fun onDestroy() {
        releaseMediaSession()
        abandonAudioFocus()
        plog("onDestroy finishing=$isFinishing")
        destroyed = true
        posterLoadGen++
        posterFadeAnimator?.cancel()
        if (::freezeView.isInitialized) {
            freezeView.animate().cancel()
            freezeView.setImageDrawable(null)
        }
        posterBitmap?.recycle()
        posterBitmap = null
        posterBitmapUrl = ""
        episodeFetchGen++
        tickRunnable?.let { handler.removeCallbacks(it) }
        stopPlayback()
        exo?.release()
        exo = null
        TorrentEngine.stopAsync(applicationContext)
        PlayerKeepAliveService.stop(this)
        // Destroy libmpv on its own thread after the
        // stop/detach queued above. Exo session: MPV slept
        // the whole session, so do not touch its executor
        // or observers here either.
        if (!engineExo) try {
            mpvExecutor.execute {
                try {
                    mpv?.removeObserver(mpvObserver)
                    mpv?.removeLogObserver(mpvLogObserver)
                    mpv?.destroy()
                } catch (_: Throwable) {
                }
                mpv = null
                // Player exit: disk stream cache auto-delete
                // (KING 2026-12-27), after libmpv is gone so
                // no cache file is still open.
                try {
                    mpvStreamCacheDir().deleteRecursively()
                    activeMpvCacheDirs.remove(mpvCacheDirName)
                    plog("mpv disk cache deleted")
                } catch (_: Throwable) {
                }
            }
            mpvExecutor.shutdown()
        } catch (_: Throwable) {
        }
        try { progressExecutor.shutdown() } catch (_: Throwable) {}
        if (::overlay.isInitialized) overlay.release()
        super.onDestroy()
    }

    private fun buildSetupConfig(): JSONObject = JSONObject()
        .put("title", streamTitle)
        .put("logo", streamLogo)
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
        .put("decoderPick", PlayerPrefs.getDecoderMode(this))
        .put(
            "decoderMode",
            when {
                engineExo -> "EXO"
                mpvHwdecCurrent?.lowercase() == "mediacodec" -> "HW+"
                mpvHwdecCurrent?.lowercase() == "mediacodec-copy" -> "HW"
                mpvHwdecCurrent?.lowercase() == "no" -> "SW"
                else -> if (PlayerPrefs.getHwDecodeMpv(this)) "HW" else "SW"
            },
        )
        .put("formatMode", formatMode)
        .put("locked", screenLocked)
        .put("zoom", zoomScale.toDouble())
        .put("panX", panXFrac.toDouble())
        .put("panY", panYFrac.toDouble())
        .put(
            "brightness",
            window.attributes.screenBrightness
                .takeIf { it >= 0f }?.let { (it * 100).toInt().coerceIn(3, 100) }
                ?: runCatching {
                    val sys = android.provider.Settings.System.getInt(
                        contentResolver,
                        android.provider.Settings.System.SCREEN_BRIGHTNESS,
                    )
                    (sys * 100 / 255).coerceIn(3, 100)
                }.getOrDefault(0),
        )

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
        try {
            handleCommandInner(cmd, value)
        } catch (t: Throwable) {
            if (cmd == "back") {
                // Intentional close: a save failure must not trap
                // the user in the player either.
                plog("back failed, finishing anyway: ${t.message}")
                try { finish() } catch (_: Throwable) {}
            } else {
                playerErrorToast(cmd, t)
            }
        }
    }

    private fun handleCommandInner(cmd: String, value: Double) {
        when (cmd) {
            "ready" -> {
                overlayReady = true
                updateBackCallback()
                overlaySetup(buildSetupConfig())
                overlayUpdateVolume(getSystemVolumePct())
                overlayBuffering(isBuffering)
                sendState()
            }

            "zoom" -> {
                zoomScale = value.coerceIn(1.0, 3.0).toFloat()
                applyZoom()
            }

            "panX" -> {
                panXFrac = value.toFloat()
                applyZoom()
            }

            "panY" -> {
                panYFrac = value.toFloat()
                applyZoom()
            }

            "back" -> {
                plog("user back")
                saveProgressAndFinish()
            }

            "controls" -> {
                val show = value >= 0.5
                controlsVisible = show
                if (show && overlayReady) sendState()
            }

            "menu" -> {
                panelOpen = value >= 0.5
                updateBackCallback()
            }

            "lock" -> {
                screenLocked = value >= 0.5
                updateBackCallback()
            }

            "delay" -> {
                subDelaySec = value.coerceIn(-30.0, 30.0)
                applyLivePreferences()
                sendState()
            }

            "subSize" -> {
                subStyleSize = value.coerceIn(0.5, 2.0)
                applyLivePreferences()
            }

            "subColor" -> {
                subStyleColor = value.toInt() and 0xFFFFFF
                applyLivePreferences()
            }

            "subOpacity" -> {
                subStyleOpacity = value.coerceIn(0.0, 1.0)
                applyLivePreferences()
            }

            "subBox" -> {
                subStyleBox = value.toInt() and 0xFFFFFF
                applyLivePreferences()
            }

            "subAlpha" -> {
                subStyleAlpha = value.coerceIn(0.0, 1.0)
                applyLivePreferences()
            }

            "subEdge" -> {
                subStyleEdge = value.roundToInt().coerceIn(0, 2)
                applyLivePreferences()
            }

            "play" -> {
                plog("user play stopped=$playbackStopped")
                requestAudioFocus()
                focusPaused = false
                if (failedEpisodeIdx >= 0) {
                    val retryEp = failedEpisodeIdx
                    failedEpisodeIdx = -1
                    switchEpisode(retryEp)
                    return
                }
                if (playbackStopped) {
                    overlayHideReload()
                    userPaused = false
                    triedSourceUrls.clear()
                    triedSourceUrls.add(streamUrl)
                    mpvRetryCount = 0
                    mpvRetryAtPosMs = -1L
                    startPlayback(lastPositionMs)
                    return
                }
                userPaused = false
                overlayBuffering(isBuffering || !hasReportedStart)
                syncFreezeFrame()
                engineSetPaused(false)
                sendState()
            }

            "pause" -> {
                plog("user pause")
                captureFreezeNow()
                focusPaused = false
                userPaused = true
                saveCurrentProgress()
                overlayBuffering(false)
                hideFreezeFrame()
                engineSetPaused(true)
                sendState()
            }

            "seek" -> {
                // Every seek path lands here (seekbar, double
                // tap, transport, drag, skip, earbuds): one
                // clamp against the one duration, so no path
                // can seek past the end or below zero while
                // another remembers a different target.
                val rawTargetMs = max(0L, (value * 1000.0).toLong())
                val targetMs = if (lastDurationMs > 0L) {
                    rawTargetMs.coerceAtMost(lastDurationMs)
                } else {
                    rawTargetMs
                }
                // Jump inside already-buffered media is instant in
                // normal players: no ring, no freeze frame over it.
                val inBuffer = (mpvFileLoaded || engineExo) && targetMs <= mpvCacheTimeMs &&
                    targetMs >= lastPositionMs - 32_000L
                plog("user seek targetMs=$targetMs inBuffer=$inBuffer")
                seekRecoveryStreak = 0
                lastUserSeekAtMs = System.currentTimeMillis()
                lastUserSeekTargetMs = targetMs
                seekPendingFromMs = lastPositionMs
                seekPendingTargetMs = targetMs
                seekPendingAtMs = lastUserSeekAtMs
                lastPosAdvanceAtMs = lastUserSeekAtMs
                lastPosAdvancePosMs = targetMs
                if (!inBuffer) captureFreezeNow()
                isBuffering = !userPaused && !inBuffer
                overlayBuffering(isBuffering)
                if (engineExo && mpvActive) {
                    plog("exo seek seekable=${exo?.isSeekable()}")
                    val farSeek = !inBuffer &&
                        kotlin.math.abs(targetMs - lastPositionMs) > 60_000L
                    val hadPendingFarSeek = pendingFarSeek != null
                    pendingFarSeek?.let { handler.removeCallbacks(it) }
                    pendingFarSeek = null
                    if (farSeek || (!inBuffer && hadPendingFarSeek)) {
                        val seekTargetMs = targetMs
                        val runnable = Runnable {
                            pendingFarSeek = null
                            if (!destroyed && lastUserSeekTargetMs == seekTargetMs) {
                                plog("exo far seek coalesced targetMs=$seekTargetMs")
                                exo?.seekTo(seekTargetMs, inBuffer = false, farSeek = true)
                            }
                        }
                        pendingFarSeek = runnable
                        handler.postDelayed(runnable, 300L)
                    } else {
                        exo?.seekTo(targetMs, inBuffer, farSeek)
                    }
                } else if (mpvActive && mpvFileLoaded) {
                    val seekSec = (targetMs / 1000.0).toString()
                    // Far out-of-buffer seek: land on the nearest
                    // keyframe instead of exact-frame decode from
                    // an earlier keyframe over HTTP (KING log
                    // 2026-12-25 09:24:19 seek landed in 17.3s,
                    // cacheAhead stayed 0; reload at same spot
                    // landed in 6.1s). Small/in-buffer seeks stay
                    // exact. Position may sit a GOP before target.
                    val farSeek = !inBuffer &&
                        kotlin.math.abs(targetMs - lastPositionMs) > 60_000L
                    // Coalesce rapid far seeks (KING log
                    // 2026-12-26): each one fired its own
                    // range request and the host 429'd.
                    // Only the last target inside 300ms is
                    // sent; in-buffer/small seeks stay
                    // immediate and cancel any pending far
                    // seek. Tradeoff: a lone far seek waits
                    // 300ms before the request goes out.
                    val hadPendingFarSeek = pendingFarSeek != null
                    pendingFarSeek?.let { handler.removeCallbacks(it) }
                    pendingFarSeek = null
                    val flags = if (farSeek || hadPendingFarSeek) {
                        "absolute+keyframes"
                    } else {
                        "absolute"
                    }
                    if (farSeek || (!inBuffer && hadPendingFarSeek)) {
                        val seekTargetMs = targetMs
                        val runnable = Runnable {
                            pendingFarSeek = null
                            if (!destroyed && mpvActive && mpvFileLoaded &&
                                lastUserSeekTargetMs == seekTargetMs
                            ) {
                                plog("far seek coalesced targetMs=$seekTargetMs")
                                mpvExec { it.command(arrayOf("seek", seekSec, flags)) }
                            }
                        }
                        pendingFarSeek = runnable
                        handler.postDelayed(runnable, 300L)
                    } else {
                        mpvExec { it.command(arrayOf("seek", seekSec, flags)) }
                    }
                } else if (!engineExo) {
                    mpvPendingSeekMs = targetMs
                }
                if (isBuffering) showFreezeFrame() else hideFreezeFrame()
                lastPositionMs = targetMs
                // Remember the seek target at once (even before first frame or on backward seeks).
                if (targetMs >= 3000L || hasReportedStart) {
                    saveCurrentProgress(
                        capture = false,
                        async = false,
                        updateLastLink = false,
                        allowNearZeroReset = hasReportedStart && targetMs < 3000L,
                    )
                }
                sendState()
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
                    overlayUpdateVolume(getSystemVolumePct())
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
                    overlayUpdateVolume(getSystemVolumePct())
                } else {
                    setSystemVolumePct(v)
                    // Slider to zero is mute: without this the
                    // next state packet flipped the mute icon
                    // back to sound while volume stayed at 0.
                    if (v <= 0 && !muted) {
                        muted = true
                        applyLivePreferences()
                        sendState()
                    }
                    // Raising the slider unmutes playback too;
                    // before, system volume rose but muted
                    // playback stayed silent.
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
                    "user audio pick idx=$idx label=" +
                        mpvAudioTracks.getOrNull(idx)?.label,
                )
                val choice = mpvAudioTracks.getOrNull(idx) ?: return
                audioChoiceLabel = choice.label
                if (engineExo) {
                    exoAudioRefs.getOrNull(idx)?.let { (group, trackIdx) ->
                        exo?.selectTrack(C.TRACK_TYPE_AUDIO, group, trackIdx)
                    }
                    refreshExoTracks()
                } else {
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
                        mpvSubTracks.getOrNull(idx)?.label
                    },
                )
                // Record the panel pick (or Off) so it sticks
                // across source/episode switches; default with
                // no pick is OFF.
                subChoiceLabel = if (idx < 0) {
                    null
                } else {
                    mpvSubTracks.getOrNull(idx)?.label
                }
                if (engineExo) {
                    if (idx < 0) {
                        exo?.selectTrack(C.TRACK_TYPE_TEXT, null, 0)
                    } else {
                        exoSubRefs.getOrNull(idx)?.let { (group, trackIdx) ->
                            exo?.selectTrack(C.TRACK_TYPE_TEXT, group, trackIdx)
                        }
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
                overlayHideReload()
                requestAudioFocus()
                if (failedEpisodeIdx >= 0) {
                    val retryEp = failedEpisodeIdx
                    failedEpisodeIdx = -1
                    switchEpisode(retryEp)
                    return
                }
                val resume = captureCurrentPosition()
                triedSourceUrls.clear()
                triedSourceUrls.add(streamUrl)
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                startPlayback(resume)
            }

            "decoder" -> {
                val prevVo = mpvVo
                val mode = when (value.roundToInt()) {
                    1 -> PlayerPrefs.DECODER_HW
                    2 -> PlayerPrefs.DECODER_SW
                    3 -> PlayerPrefs.DECODER_HW_PLUS
                    else -> PlayerPrefs.DECODER_AUTO
                }
                PlayerPrefs.setDecoderMode(this, mode)
                if (engineExo) {
                    plog("user decoder pick=$mode engine=exo")
                    if (mpvActive) startPlayback(captureCurrentPosition())
                    sendState()
                    return
                }
                val nextVo = PlayerPrefs.voValue(this)
                val nextHwdec = PlayerPrefs.hwdecValue(this)
                mpvVo = nextVo
                plog("user decoder pick=$mode vo=$nextVo hwdec=$nextHwdec")
                if (mpvActive) {
                    if (nextVo != prevVo) {
                        // Switching between vo=gpu and vo=mediacodec_embed needs
                        // a clean VO + decoder reload at the same position.
                        val pos = captureCurrentPosition()
                        saveCurrentProgress(capture = false)
                        mpvExec { m ->
                            runCatching { m.setPropertyString("vo", nextVo) }
                            runCatching { m.setPropertyString("hwdec", nextHwdec) }
                        }
                        startPlayback(pos)
                    } else {
                        mpvExec { it.setPropertyString("hwdec", nextHwdec) }
                    }
                }
                sendState()
            }

            "qualityHeight" -> {
                val h = value.roundToInt()
                plog("user quality pick height=$h")
                val mpvHeights = mpvVideoTracks.map { it.height }.distinct()
                if (engineExo) {
                    if (h <= 0) {
                        mpvQualityAuto = true
                        exo?.setAutoQualityCap(autoHeightCap())
                    } else {
                        val pickIdx = mpvVideoTracks.indexOfFirst { it.height == h }
                        val ref = exoVideoRefs.getOrNull(pickIdx)
                        if (ref == null) {
                            overlayToast("Quality unavailable")
                        } else {
                            mpvQualityAuto = false
                            exo?.selectTrack(C.TRACK_TYPE_VIDEO, ref.first, ref.second)
                        }
                    }
                    refreshExoTracks()
                } else if (mpvHeights.size <= 1 && hlsVariants.size >= 2) {
                    // HLS pick: load the variant playlist (or the
                    // master for Auto) at the same position, on
                    // the frame as it is -- no source change.
                    val variant = hlsVariants.firstOrNull { it.height == h }
                    if (h > 0 && variant == null) {
                        overlayToast("Quality unavailable")
                    } else if (h != hlsPickedHeight) {
                        hlsPickedHeight = if (h <= 0) 0 else h
                        qualityLoadUrl = variant?.url
                        startPlayback(captureCurrentPosition())
                    }
                } else if (mpvActive) {
                    if (h <= 0) {
                        mpvExec { it.setPropertyString("vid", "auto") }
                    } else {
                        val choice = mpvVideoTracks.firstOrNull { it.height == h }
                        if (choice != null) mpvExec { it.setPropertyInt("vid", choice.id) }
                    }
                    refreshMpvTracks()
                }
                sendState()
            }

            "discover" -> {
                if (engineExo) refreshExoTracks() else refreshMpvTracks()
                sendState()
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
            overlayToast("Episode ID unavailable")
            return
        }
        val cs3 = cs3Launch
        if (cs3 == null && streamAddons.length() == 0) {
            overlayToast("No streaming addons available")
            return
        }

        plog("episode switch S$nextSeason E$nextEp")
        // A coalesced far seek for the old episode must not
        // fire during the fetch and move its position.
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        saveCurrentProgress()
        failedEpisodeIdx = -1

        val reqGen = ++episodeFetchGen
        // Fetch time purana frame/poster rakho: pause the old
        // episode in place instead of stopping (stop tore the
        // surface down to black for the whole fetch).
        userPaused = true
        switchingEpisode = true
        if (mpvActive) engineSetPaused(true)
        isBuffering = true
        showFreezeFrame()
        sendState()
        overlayBuffering(true)
        overlayToast("Loading S$nextSeason E$nextEp…", 2500L)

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
            val cs3Rows = mutableListOf<JSONArray>()
            // CS3 and addon fetch start together: serial meant a
            // slow CS3 load delayed even starting addon fetch.
            val cs3Thread = Thread {
            if (cs3 != null) {
                // CS3 episode switch: the same rules as addons —
                // dedupe, PAGE out, remembered last link first,
                // cap 60, headers included.
                val epData = cs3.optJSONObject("episodes")?.let { it.optString(nextEpId, "").ifBlank { it.optString("s${nextSeason}e$nextEp", "") } }.orEmpty()
                val rows = cs3Rows
                if (epData.isNotBlank()) {
                    runCatching {
                        val linksResult = Cs3Host.fetchLinks(
                            this, cs3.optString("pluginId"), cs3.optString("pluginName"),
                            cs3.optString("provider"), epData,
                        )
                        val links = linksResult.optJSONArray("links") ?: JSONArray()
                        val cs3Subs = linksResult.optJSONArray("subs")
                        for (j in 0 until links.length()) {
                            val l = links.optJSONObject(j) ?: continue
                            val directUrl = l.optString("url", "").trim()
                            if ((!directUrl.startsWith("http://") &&
                                    !directUrl.startsWith("https://")) ||
                                isLandingPageUrl(directUrl)
                            ) continue
                            // Mismatch episode links out (the same rule as the
                            // addon/CS3 link box).
                            val epText = l.optString("name", "") + " " + l.optString("source", "")
                            val epM = Regex("(?i)\\bs(\\d{1,2})[ ._-]?e(\\d{1,3})\\b|\\b(\\d{1,2})x(\\d{1,3})\\b").find(epText)
                            if (epM != null &&
                                ((epM.groupValues[1].ifBlank { epM.groupValues[3] }).toInt() != nextSeason ||
                                    (epM.groupValues[2].ifBlank { epM.groupValues[4] }).toInt() != nextEp)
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
                            // Headers at index 4 (null when none),
                            // origin at 5 for the player source
                            // label (KING 2026-12-23).
                            srcRow.put(if (hdrs.length() > 0) hdrs else JSONObject.NULL)
                            srcRow.put("CloudStream")
                            srcRow.put(
                                if (cs3Subs != null && cs3Subs.length() > 0) cs3Subs
                                else JSONObject.NULL,
                            )
                            synchronized(rows) { rows.add(srcRow) }
                            if (rows.size >= 60) break
                        }
                    }
                }
            }
            }.apply { isDaemon = true; start() }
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
                    val addonEpId = if (nextEpId.startsWith("tt")) nextEpId
                        else cs3?.optString("imdbId", "")?.takeIf { it.isNotBlank() }
                            ?.let { "$it:$nextSeason:$nextEp" } ?: nextEpId
                    val candidates = linkedSetOf(
                        "$baseUrl/stream/series/$addonEpId.json",
                        "$baseUrl/stream/series/${URLEncoder.encode(addonEpId, "UTF-8")}.json",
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
                                val epText = st.optString("name", "") + " " + st.optString("title", "")
                                val epM = Regex("(?i)\\bs(\\d{1,2})[ ._-]?e(\\d{1,3})\\b|\\b(\\d{1,2})x(\\d{1,3})\\b").find(epText)
                                if (epM != null &&
                                    ((epM.groupValues[1].ifBlank { epM.groupValues[3] }).toInt() != nextSeason ||
                                        (epM.groupValues[2].ifBlank { epM.groupValues[4] }).toInt() != nextEp)
                                ) continue
                                val lbl = st.optString("name", adName)
                                    .replace(Regex("\\s+"), " ").trim().take(300)
                                val sub = st.optString(
                                    "title", st.optString("description", adName),
                                 ).replace(Regex("\\s+"), " ").trim().take(500)
                                val srcRow = JSONArray().put(lbl).put(sub).put(directUrl).put(0)
                                val reqHdrs = st.optJSONObject("behaviorHints")
                                    ?.optJSONObject("proxyHeaders")
                                    ?.optJSONObject("request")
                                // Headers at index 4 (null when
                                // none), origin at 5 for the player
                                // source label (KING 2026-12-23).
                                srcRow.put(
                                    if (reqHdrs != null && reqHdrs.length() > 0) reqHdrs
                                    else JSONObject.NULL,
                                )
                                srcRow.put("Stremio")
                                val stSubs = st.optJSONArray("subtitles")
                                srcRow.put(
                                    if (stSubs != null && stSubs.length() > 0) stSubs
                                    else JSONObject.NULL,
                                )
                                rows.add(srcRow)
                            }
                            if (rows.isNotEmpty()) break
                        } catch (_: Throwable) {
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
            // Wait for fetching to actually finish (KING
            // 2026-12-23: links were incomplete, loading ended
            // early); 60s is only a hang guard so one dead
            // source cannot stall the switch forever.
            val joinDeadline = System.currentTimeMillis() + 60000L
            workers.forEach {
                try { it.join(maxOf(1L, joinDeadline - System.currentTimeMillis())) }
                catch (_: Throwable) {}
            }
            try { cs3Thread.join(maxOf(1L, joinDeadline - System.currentTimeMillis())) }
            catch (_: Throwable) {}
            if (destroyed || reqGen != episodeFetchGen) return@Thread
            val foundSources = JSONArray()
            val seenUrls = HashSet<String>()
            var firstUrl = ""
            // Cross links: CS3 + addons in one list, CAM last,
            // quality first, dedupe, remembered first (below).
            val mergedRows = mutableListOf<JSONArray>()
            synchronized(cs3Rows) { mergedRows.addAll(cs3Rows) }
            for (rows in perAddon) if (rows != null) mergedRows.addAll(rows)
            // Same rules as JS auto-pick: CAM last, over-height
            // (4K) after capped quality, 3GB cap (remembered
            // link exempt), quality/Hindi/size score. Duplicate
            // URL: the headers copy wins.
            val capBytes = 3L * 1024 * 1024 * 1024
            val heightCap = autoHeightCap()
            val dedupedRows = LinkedHashMap<String, JSONArray>()
            for (r in mergedRows) {
                val u = r.optString(2)
                val old = dedupedRows[u]
                val newHdrs = r.optJSONObject(4)?.length() ?: 0
                val oldHdrs = old?.optJSONObject(4)?.length() ?: -1
                if (old == null || newHdrs > oldHdrs) dedupedRows[u] = r
            }
            val sortedRows = dedupedRows.values.sortedWith(compareBy(
                { r: JSONArray -> if (isCamRow(r)) 1 else 0 },
                { r: JSONArray ->
                    if (sourceHeight(r) > heightCap &&
                        r.optString(2) != rememberedUrl
                    ) 1 else 0
                },
                { r: JSONArray ->
                    val sz = sourceSizeBytes(r)
                    if (sz > capBytes && r.optString(2) != rememberedUrl) 1 else 0
                },
                { r: JSONArray -> -sourceScore(r) },
            ))
            for (srcRow in sortedRows) {
                val directUrl = srcRow.optString(2)
                if (!seenUrls.add(directUrl)) continue
                if (firstUrl.isBlank()) firstUrl = directUrl
                foundSources.put(srcRow)
                if (foundSources.length() >= 60) break
            }
            for (rows in emptyList<List<JSONArray>>()) {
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
                    switchingEpisode = false
                    isBuffering = false
                    playbackStopped = true
                    // Paused on the old frame + Reload at once;
                    // Reload/Play retries this episode fetch.
                    userPaused = true
                    failedEpisodeIdx = epIdx
                    overlayBuffering(false)
                    showFreezeFrame()
                    sendState()
                    overlayShowReload()
                    overlayToast("No direct streams found for S$nextSeason E$nextEp", 2600L)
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
                    triedSourceUrls.clear()
                triedSourceUrls.add(chosenUrl)
                lastSelectedSourceIdx = -1
                mpvRetryCount = 0
                mpvRetryAtPosMs = -1L
                pendingResumeMs = PlayerPrefs.getPositionMs(this, streamKey)
                userPaused = false
                switchingEpisode = false
                playbackStopped = false
                // Loading sits on the old frame when one is up;
                // poster only when no real frame has shown yet.
                if (!realFrameShown) {
                    loadPosterFreeze(nextThumb, replaceExisting = true)
                }
                val safeEpTitle = nextEpTitle.replace("\\", "").replace("'", "").replace("\n", " ").take(42)
                overlayHideReload()
                overlaySetup(buildSetupConfig())
                overlayToast("S$nextSeason E$nextEp · $safeEpTitle", 1800L)
                PlayerKeepAliveService.start(this, streamTitle)
                startPlayback(pendingResumeMs)
            }
        }.start()
    }

    private fun isCamRow(r: JSONArray): Boolean =
        Regex("(?i)\\b(cam(rip)?|hdcam|hqcam|hd[- ]?ts|telesync|telecine|dvdscr|predvd|scr|r5)\\b|\\btc\\b")
            .containsMatchIn(r.optString(0) + " " + r.optString(1) + " " + r.optString(2))

    private fun sourceSizeBytes(r: JSONArray): Long {
        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(GiB|GB|MiB|MB)\\b", RegexOption.IGNORE_CASE)
            .find(r.optString(0) + " " + r.optString(1)) ?: return 0L
        val n = m.groupValues[1].toDoubleOrNull() ?: return 0L
        return (n * if (m.groupValues[2].startsWith("g", true)) 1073741824.0 else 1048576.0).toLong()
    }

    private fun sourceHeight(r: JSONArray): Int {
        val txt = r.optString(0) + " " + r.optString(1)
        if (Regex("(?i)\\b(2160p|4k|uhd)\\b").containsMatchIn(txt)) return 2160
        return Regex("(?i)\\b(1440|1080|720|576|480|360)p\\b")
            .find(txt)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun sourceScore(r: JSONArray): Double {
        val txt = r.optString(0) + " " + r.optString(1)
        var score = sourceSizeBytes(r).toDouble() / 1073741824.0
        score += when {
            sourceHeight(r) > autoHeightCap() -> -60.0
            Regex("(?i)\\b1080p\\b").containsMatchIn(txt) -> 20.0
            Regex("(?i)\\b720p\\b").containsMatchIn(txt) -> 10.0
            else -> 0.0
        }
        if (Regex("(?i)\\b(hindi|hin|dual[- .]?audio|multi[- .]?audio)\\b")
                .containsMatchIn(txt)) score += 15.0
        if (isCamRow(r)) score -= 100.0
        return score
    }

    private fun httpGetString(urlStr: String): String? {
        // Retry only transient failures (IO / 5xx). A 404 will
        // not heal, and retrying it doubled candidate wait.
        val (first, retryable) = httpGetStringOnce(urlStr)
        if (first != null || !retryable) return first
        return httpGetStringOnce(urlStr).first
    }

    private fun httpGetStringOnce(urlStr: String): Pair<String?, Boolean> {
        return try {
            val client = DnsSettings.client(this).newBuilder()
                .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val req = okhttp3.Request.Builder()
                .url(urlStr)
                .header("Accept", "application/json")
                .header("User-Agent", "StremBox/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                if (code !in 200..299) {
                    return null to (code in 500..504 || code == 408)
                }
                resp.body?.string() to false
            }
        } catch (_: Throwable) {
            null to true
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
            lastSelectedSourceIdx = idx
            streamHeadersJson = row.optJSONObject(4)?.toString().orEmpty()
            markActiveSourceInJson(nextUrl)
            // Last link is saved when the source actually
            // starts (onPlaybackReadyCommon), not on pick, so a
            // dead manual pick is not remembered as the best.
            saveCurrentProgress()
            triedSourceUrls.clear()
            triedSourceUrls.add(nextUrl)
            mpvRetryCount = 0
            mpvRetryAtPosMs = -1L
            // Manual source change = play (KING 2026-12-22):
            // the pause state belonged to the old source; the new link plays on its own.
            userPaused = false
            // Duration still known here, so startPlayback
            // clamps the remembered position into it before
            // resetting duration for the new source.
            startPlayback(resume)
            val switchGen = playbackGeneration
            // Guaranteed play: remove pause as soon as the new link loads
            // (KING 2026-12-22: play did not happen on manual change).
            for (delayMs in longArrayOf(600L, 2_000L, 4_000L)) {
                handler.postDelayed({
                    try {
                        if (destroyed || userPaused || switchGen != playbackGeneration || torrentWaitingMeta) return@postDelayed
                        plog("source switch force play delay=$delayMs")
                        if (mpvActive) engineSetPaused(false)
                        sendState()
                    } catch (t: Throwable) {
                        playerErrorToast("source", t)
                    }
                }, delayMs)
            }
        } catch (t: Throwable) {
            playerErrorToast("source", t)
        }
    }
}

