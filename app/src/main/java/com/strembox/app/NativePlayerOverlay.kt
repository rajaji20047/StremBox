package com.strembox.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure native Android View player overlay (zero WebView / Chromium).
 * Eliminates the hidden Chromium sandboxed_process and WebView engine memory
 * inside com.strembox.app:player while preserving full control/sheet parity.
 */
class NativePlayerOverlay(
    context: Context,
    private val onCommand: (cmd: String, value: Double) -> Unit,
) : FrameLayout(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "player-thumb").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val thumbCache = object : LruCache<String, Bitmap>(12) {}
    private var logoBitmap: Bitmap? = null
    private var logoUrlLoaded = ""
    // True only while the current title logo bitmap is in
    // hand. Until then (no logo, still loading, or load
    // failed) the loading centre falls back to the app logo
    // between the seek buttons; no text title is shown.
    private var titleLogoReady = false
    private var appLogoBitmap: Bitmap? = null
    private var released = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    // Setup state
    private var streamTitle = ""
    private var streamLogo = ""
    private var sourcesList = JSONArray()
    private var sourceIndex = -1
    private var episodesList = JSONArray()
    private var curSeason = 0
    private var curEpisode = 0
    private var currentEpIdx = -1

    // Live playback state
    private var posSec = 0.0
    private var durSec = 0.0
    // When posSec was last synced from the activity. The
    // ticker does not send state while controls are hidden,
    // so seek math must extrapolate from this stamp instead
    // of seeking from a frozen position.
    private var posSyncedAtMs = 0L
    private var isPaused = false
    private var isWaiting = true
    private var hasStarted = false
    private var playbackRate = 1.0
    private var isMuted = false
    private var formatMode = 0
    private var decoderMode = "HW+"
    private var decoderPick = "hwplus"
    private var brightnessPct = 75
    private var volumePct = 50
    private var volumeGainLabel = "130%"
    private var currentHeight = 0
    private var audioTracks = JSONArray()
    private var subTracks = JSONArray()
    private var qualityTracks = JSONArray()
    private var skipLabel = ""
    private var skipTargetSec = -1.0
    private var timingMin = -30.0
    private var timingMax = 30.0
    private var timingStep = 0.5
    private var subDelaySec = 0.0
    private var controlsShown = true
    private var screenLocked = false
    private var panelOpen = false
    private var activePane = ""
    private var prevPane = ""
    private var lastSeasonShown = 0
    private var zoomScale = 1.0f
    private var panXFrac = 0.0f
    private var panYFrac = 0.0f
    private var draggingSeek = false
    private var seekDragTargetSec = 0.0
    private var inPip = false

    // Subtitle appearance draft
    private var lookSize = 1.0
    private var lookColor = "#ffffff"
    private var lookOpacity = 1.0
    private var lookBox = "#000000"
    private var lookAlpha = 0.0
    private var lookEdge = 1 // 0=None, 1=Shadow, 2=Outline

    // Safe inset values for display cutouts / system bars
    private var insetL = 0
    private var insetR = 0
    private var insetT = 0
    private var insetB = 0

    // Root UI layers
    private val touchLayer: View
    private val loadingLayer: FrameLayout
    private val loadingInner: LinearLayout
    private val loadingLogoView: ImageView
    private val loadingFallbackRow: LinearLayout
    private val appLogoView: ImageView
    private val netSpeedPill: TextView
    private var speedBps = 0L
    private var bufAheadSec = 0.0
    private val controlsLayer: FrameLayout
    private val topBar: LinearLayout
    private val captionView: TextView
    private val decoderBtn: TextView
    private val muteBtn: ImageView
    private val lockBtn: ImageView
    private val centerRow: LinearLayout
    private val rewindBtn: ImageView
    private val playBtn: ImageView
    private val forwardBtn: ImageView
    private val footBar: LinearLayout
    private val curTimeView: TextView
    private val remTimeView: TextView
    private val seekBar: SeekBar
    private val actionsScroll: HorizontalScrollView
    private val actionsRow: LinearLayout
    private val speedBtn: TextView
    private val episodesBtn: TextView
    private val formatBtn: TextView
    private val qualityBtn: TextView
    private val sourcesBtn: TextView
    private val audioBtn: TextView
    private val subsBtn: TextView
    private val nextBtn: TextView

    // Persistent floating elements
    private val bufferSpinner: ProgressBar
    private val reloadPill: TextView
    private val skipPill: TextView
    private val toastPill: TextView
    private val gesturePill: TextView
    private val unlockPill: TextView
    private val brightMeter: LinearLayout
    private val brightFill: View
    private val brightPctView: TextView
    private val volMeter: LinearLayout
    private val volFill: View
    private val volPctView: TextView
    private val volGainView: TextView

    // Modal picker sheet
    private val modalScrim: FrameLayout
    private val modalCard: LinearLayout
    private val modalHeader: LinearLayout
    private val modalBackBtn: ImageView
    private val modalTitleView: TextView
    private val modalCloseBtn: ImageView
    private val modalScroll: ScrollView
    private val modalBody: LinearLayout

    // Runnables
    private val autoHideRun = Runnable {
        if (!released && !isPaused && !panelOpen && !draggingSeek && !screenLocked && !holdSpeedActive) {
            setControlsVisible(false)
        }
    }
    private val hideToastRun = Runnable { fadeOut(toastPill) }
    private val hideGestureRun = Runnable { fadeOut(gesturePill) }
    private val hideBrightRun = Runnable { fadeOut(brightMeter) }
    private val hideVolRun = Runnable { fadeOut(volMeter) }
    private val hideUnlockRun = Runnable { if (screenLocked) fadeOut(unlockPill) }

    // Gesture state
    private var dragMode = 0 // 0=none, 1=seek, 2=bright, 3=vol
    private var downX = 0f
    private var downY = 0f
    private var startSeekSec = 0.0
    private var startBright = 75f
    private var startVol = 50f
    private var isPinching = false
    private var waitPinchLift = false
    private var holdSpeedActive = false
    private var holdPrevRate = 1.0
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var logoPulseAnim: ObjectAnimator? = null
    private var logoPulseTarget: View? = null

    private val formatNames = arrayOf("Original", "Fill", "Stretch", "16:9", "4:3")

    init {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
        isFocusable = false

        // 0. Full-screen touch target behind controls
        touchLayer = View(context).apply {
            isClickable = true
            isFocusable = false
        }
        addView(touchLayer, fullParams())

        // 1. Pre-first-frame minimal loading logo (sits above
        // freezeView). Title logo when it is available; when
        // it is not, the app logo sits in the middle with a
        // seek button on both sides. No text title fallback.
        loadingLayer = FrameLayout(context).apply {
            visibility = View.VISIBLE
            isClickable = false
        }
        loadingInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        loadingLogoView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        loadingInner.addView(loadingLogoView, LinearLayout.LayoutParams(dp(240), dp(82)))
        loadingLayer.addView(loadingInner, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
        loadingFallbackRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
            visibility = View.GONE
        }
        val loadingRewindBtn = makeTransportBtn(PlayerIcon.REWIND, 26, 52, false) { seekBy(-10.0) }
        appLogoView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            appLogoBitmap = runCatching {
                context.assets.open("logo.webp").use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            appLogoBitmap?.let { setImageBitmap(it) }
        }
        val loadingForwardBtn = makeTransportBtn(PlayerIcon.FORWARD, 26, 52, false) { seekBy(10.0) }
        loadingFallbackRow.addView(loadingRewindBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            marginEnd = dp(32)
        })
        loadingFallbackRow.addView(appLogoView, LinearLayout.LayoutParams(dp(76), dp(84)))
        loadingFallbackRow.addView(loadingForwardBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            marginStart = dp(32)
        })
        loadingLayer.addView(loadingFallbackRow, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
        netSpeedPill = TextView(context).apply {
            text = "0 KB/s · 0s buf"
            setTextColor(Color.parseColor("#B8B8C0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(3), dp(10), dp(3))
            gravity = Gravity.CENTER
            background = pillBg(Color.parseColor("#AA141418"), Color.parseColor("#26FFFFFF"), 999f)
            visibility = View.GONE
        }
        loadingLayer.addView(netSpeedPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ).apply { topMargin = dp(72) })
        addView(loadingLayer, fullParams())

        // 2. Main controls group
        controlsLayer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        // Top scrim
        controlsLayer.addView(View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#CC000000"), Color.parseColor("#55000000"), Color.TRANSPARENT),
            )
            isClickable = false
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104), Gravity.TOP))
        // Bottom scrim
        controlsLayer.addView(View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#DC000000"), Color.parseColor("#66000000"), Color.TRANSPARENT),
            )
            isClickable = false
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(156), Gravity.BOTTOM))

        // Top bar
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        val backBtn = makeIconBtn(PlayerIcon.BACK, 22, 42) {
            onCommand("back", 0.0)
        }
        captionView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(10), 0)
            setShadowLayer(dpF(4f), 0f, dpF(1f), Color.parseColor("#99000000"))
        }
        decoderBtn = makePillBtn("HW+") { openPanel("decoder") }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        muteBtn = makeIconBtn(PlayerIcon.VOLUME_ON, 21, 40) {
            isMuted = !isMuted
            updateMuteIcon()
            onCommand("mute", if (isMuted) 1.0 else 0.0)
            scheduleAutoHide()
        }
        lockBtn = makeIconBtn(PlayerIcon.LOCK_OPEN, 20, 40) {
            setLocked(true)
            onCommand("lock", 1.0)
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        topBar.addView(captionView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(decoderBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(4) })
        topBar.addView(muteBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(2) })
        topBar.addView(lockBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        controlsLayer.addView(topBar, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP,
        ))

        // Center transport row
        centerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        rewindBtn = makeTransportBtn(PlayerIcon.REWIND, 26, 52, false) { seekBy(-10.0) }
        playBtn = makeTransportBtn(PlayerIcon.PAUSE, 30, 66, true) {
            if (isPaused) {
                isPaused = false
                syncPlayIcon()
                onCommand("play", 0.0)
                scheduleAutoHide()
            } else {
                isPaused = true
                syncPlayIcon()
                onCommand("pause", 0.0)
                mainHandler.removeCallbacks(autoHideRun)
            }
        }
        forwardBtn = makeTransportBtn(PlayerIcon.FORWARD, 26, 52, false) { seekBy(10.0) }
        centerRow.addView(rewindBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(32) })
        centerRow.addView(playBtn, LinearLayout.LayoutParams(dp(66), dp(66)))
        centerRow.addView(forwardBtn, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(32) })
        controlsLayer.addView(centerRow, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        // Bottom dock (seekbar + action row)
        footBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }
        val timelineRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        curTimeView = makeTimeView("0:00")
        remTimeView = makeTimeView("0:00")
        seekBar = SeekBar(context).apply {
            max = 10000
            progress = 0
            splitTrack = false
            setPadding(dp(10), dp(8), dp(10), dp(8))
            progressDrawable = buildSeekDrawable()
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(dp(14), dp(14))
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#33000000"))
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    draggingSeek = true
                    seekDragTargetSec = currentPosSec()
                    mainHandler.removeCallbacks(autoHideRun)
                }

                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || durSec <= 0.0) return
                    seekDragTargetSec = durSec * progress / 10000.0
                    curTimeView.text = formatTime(seekDragTargetSec)
                    remTimeView.text = "−" + formatTime(max(0.0, durSec - seekDragTargetSec))
                    showGestureToast(formatTime(seekDragTargetSec), 900L)
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    draggingSeek = false
                    if (durSec > 0.0 && sb != null) {
                        val target = durSec * sb.progress / 10000.0
                        posSec = target
                        posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
                        onCommand("seek", target)
                    }
                    scheduleAutoHide()
                }
            })
        }
        timelineRow.addView(curTimeView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        timelineRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(34), 1f))
        timelineRow.addView(remTimeView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        footBar.addView(timelineRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        actionsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(2), dp(2), dp(0))
        }
        speedBtn = makeActionChip("1×", PlayerIcon.SPEED) { openPanel("speed") }
        episodesBtn = makeActionChip("Episodes", PlayerIcon.EPISODES) { openPanel("episodes") }
        formatBtn = makeActionChip("Original", PlayerIcon.FORMAT) {
            val nextFmt = (formatMode + 1) % formatNames.size
            formatMode = nextFmt
            syncFormatLabel()
            onCommand("format", nextFmt.toDouble())
            showToast(formatNames[nextFmt], 1100L)
        }
        qualityBtn = makeActionChip("Auto", PlayerIcon.QUALITY) { openPanel("resolution") }
        sourcesBtn = makeActionChip("Sources", PlayerIcon.SOURCES) { openPanel("sources") }
        audioBtn = makeActionChip("Audio", PlayerIcon.AUDIO) { openPanel("audio") }
        subsBtn = makeActionChip("Subtitles", PlayerIcon.SUBS) { openPanel("tracks") }
        nextBtn = makeActionChip("Next", PlayerIcon.NEXT) {
            val nextIdx = nextEpisodeIndex()
            if (nextIdx >= 0) {
                showToast("Loading next episode…", 1800L)
                onCommand("episode", nextIdx.toDouble())
            }
        }
        for (btn in listOf(speedBtn, episodesBtn, formatBtn, qualityBtn, sourcesBtn, audioBtn, subsBtn, nextBtn)) {
            actionsRow.addView(btn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            })
        }
        actionsScroll.addView(actionsRow, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        footBar.addView(actionsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        controlsLayer.addView(footBar, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
        ))
        addView(controlsLayer, fullParams())

        // 3. Persistent indicators (visible independently of controlsLayer)
        bufferSpinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#FA152B"))
            visibility = View.GONE
        }
        addView(bufferSpinner, LayoutParams(dp(42), dp(42), Gravity.CENTER))

        reloadPill = makePillBtn("Reload") {
            reloadPill.visibility = View.GONE
            onCommand("reconnect", 0.0)
        }.apply {
            visibility = View.GONE
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            background = pillBg(Color.parseColor("#E6E50914"), Color.parseColor("#44FFFFFF"), 999f)
        }
        addView(reloadPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ).apply { topMargin = dp(58) })

        skipPill = makePillBtn("Skip Intro") {
            if (skipTargetSec >= 0.0) {
                posSec = skipTargetSec
                posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
                onCommand("seek", skipTargetSec)
                skipPill.visibility = View.GONE
            }
        }.apply {
            visibility = View.GONE
            setPadding(dp(16), dp(7), dp(16), dp(7))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = pillBg(Color.parseColor("#E6FFFFFF"), Color.TRANSPARENT, 999f)
            setTextColor(Color.BLACK)
        }
        addView(skipPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        ).apply {
            bottomMargin = dp(92)
            marginEnd = dp(20)
        })

        toastPill = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            gravity = Gravity.CENTER
            maxWidth = (resources.displayMetrics.widthPixels * 0.8f).toInt()
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            background = pillBg(Color.parseColor("#DC1A1A20"), Color.parseColor("#2AFFFFFF"), 999f)
            visibility = View.GONE
            alpha = 0f
        }
        addView(toastPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = dp(76) })

        gesturePill = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = pillBg(Color.parseColor("#CC141418"), Color.parseColor("#28FFFFFF"), 999f)
            visibility = View.GONE
            alpha = 0f
        }
        addView(gesturePill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = dp(64) })

        unlockPill = makePillBtn("Unlock") {
            setLocked(false)
            onCommand("lock", 0.0)
        }.apply {
            visibility = View.GONE
            alpha = 0f
            setPadding(dp(16), dp(7), dp(16), dp(7))
            setCompoundDrawables(PlayerIconDrawable(PlayerIcon.LOCK_CLOSED, Color.WHITE, dp(16)).apply {
                setBounds(0, 0, dp(16), dp(16))
            }, null, null, null)
            compoundDrawablePadding = dp(6)
        }
        addView(unlockPill, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = dp(26) })

        val bTriple = buildSideMeter(PlayerIcon.SUN)
        brightMeter = bTriple.first
        brightFill = bTriple.second
        brightPctView = bTriple.third
        addView(brightMeter, LayoutParams(dp(44), dp(176), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(24)
        })

        val vTriple = buildSideMeter(PlayerIcon.VOLUME_ON)
        volMeter = vTriple.first
        volFill = vTriple.second
        volPctView = vTriple.third
        volGainView = TextView(context).apply {
            text = volumeGainLabel
            setTextColor(Color.parseColor("#B8B8C0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            visibility = View.VISIBLE
        }
        volMeter.addView(volGainView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(2) })
        addView(volMeter, LayoutParams(dp(44), dp(190), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(24)
        })

        // 4. Right-side drawer panel (matches original player.html look)
        modalScrim = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#73000000"))
            visibility = View.GONE
            alpha = 0f
            isClickable = true
            setOnClickListener { closePanel() }
        }
        modalCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = sidePanelBg(Color.parseColor("#C2181818"), Color.parseColor("#1FFFFFFF"), 18f)
            isClickable = true
        }
        modalHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        modalBackBtn = makeIconBtn(PlayerIcon.BACK, 19, 34) {
            val target = prevPane
            prevPane = ""
            if (target.isNotBlank()) openPanel(target) else closePanel()
        }.apply { visibility = View.GONE }
        modalTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(6), 0)
        }
        modalCloseBtn = makeIconBtn(PlayerIcon.CLOSE, 18, 34) { closePanel() }
        modalHeader.addView(modalBackBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        modalHeader.addView(modalTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modalHeader.addView(modalCloseBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        modalCard.addView(modalHeader, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        modalCard.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#1FFFFFFF"))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        modalScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        modalBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }
        modalScroll.addView(modalBody, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        modalCard.addView(modalScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))
        val cardW = min(dp(420), (resources.displayMetrics.widthPixels * 0.50f).toInt()).coerceAtLeast(dp(260))
        modalScrim.addView(modalCard, LayoutParams(cardW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        addView(modalScrim, fullParams())

        // Window inset padding for cutouts / nav bar
        setOnApplyWindowInsetsListener { _, insets ->
            applySafeInsets(insets)
            insets
        }
        installGestures()
        syncActionVisibility()
        syncPlayIcon()
        syncCenterAndLoading()
        scheduleAutoHide()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        rootWindowInsets?.let { applySafeInsets(it) }
        resizeModalCard()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resizeModalCard()
    }

    private fun resizeModalCard() {
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val lp = modalCard.layoutParams as? LayoutParams ?: return
        lp.width = min(dp(420), (w * 0.50f).toInt() + insetR).coerceIn(dp(240), (w * 0.85f).toInt())
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.END
        modalCard.layoutParams = lp
    }

    private fun applySafeInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sys = insets.getInsets(WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars())
            insetL = sys.left
            insetR = sys.right
            insetT = sys.top
            insetB = sys.bottom
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val c = insets.displayCutout
            insetL = c?.safeInsetLeft ?: 0
            insetR = c?.safeInsetRight ?: 0
            insetT = c?.safeInsetTop ?: 0
            insetB = c?.safeInsetBottom ?: 0
        }
        topBar.setPadding(dp(12) + insetL, dp(10) + insetT, dp(12) + insetR, dp(8))
        footBar.setPadding(dp(16) + insetL, dp(6), dp(16) + insetR, dp(10) + insetB)
        (brightMeter.layoutParams as? LayoutParams)?.let {
            it.marginStart = dp(20) + insetL
            brightMeter.layoutParams = it
        }
        (volMeter.layoutParams as? LayoutParams)?.let {
            it.marginEnd = dp(20) + insetR
            volMeter.layoutParams = it
        }
        (skipPill.layoutParams as? LayoutParams)?.let {
            it.marginEnd = dp(20) + insetR
            it.bottomMargin = dp(92) + insetB
            skipPill.layoutParams = it
        }
        (toastPill.layoutParams as? LayoutParams)?.let {
            it.bottomMargin = dp(76) + insetB
            toastPill.layoutParams = it
        }
        (unlockPill.layoutParams as? LayoutParams)?.let {
            it.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            it.topMargin = 0
            it.bottomMargin = dp(26) + insetB
            unlockPill.layoutParams = it
        }
        (gesturePill.layoutParams as? LayoutParams)?.let {
            it.topMargin = dp(64) + insetT
            gesturePill.layoutParams = it
        }
        modalHeader.setPadding(dp(14), dp(10) + insetT, dp(14) + insetR, dp(10))
        modalBody.setPadding(dp(14), dp(12), dp(14) + insetR, dp(16) + insetB)
        resizeModalCard()
    }

    // -----------------------------------------------------------------------
    // Public API called directly by PlayerActivity
    // -----------------------------------------------------------------------

    fun setup(cfg: JSONObject) {
        if (released) return
        streamTitle = cfg.optString("title", "")
        streamLogo = cfg.optString("logo", "")
        sourcesList = try {
            JSONArray(cfg.optString("sources", "[]"))
        } catch (_: Throwable) { JSONArray() }
        sourceIndex = cfg.optInt("sourceIndex", -1)
        episodesList = cfg.optJSONArray("episodes") ?: JSONArray()
        curSeason = cfg.optInt("s", 0)
        curEpisode = cfg.optInt("e", 0)
        currentEpIdx = findCurrentEpisodeIdx()
        lastSeasonShown = curSeason
        decoderPick = cfg.optString("decoderPick", decoderPick)
        decoderMode = cfg.optString("decoderMode", decoderMode)
        formatMode = cfg.optInt("formatMode", formatMode)
        screenLocked = cfg.optBoolean("locked", false)
        volumePct = cfg.optInt("volume", volumePct).coerceIn(0, 100)
        brightnessPct = cfg.optInt("brightness", brightnessPct).coerceIn(3, 100)
        zoomScale = cfg.optDouble("zoom", 1.0).toFloat().coerceIn(1f, 3f)
        panXFrac = cfg.optDouble("panX", 0.0).toFloat()
        panYFrac = cfg.optDouble("panY", 0.0).toFloat()
        speedBps = 0L
        bufAheadSec = 0.0
        captionView.text = streamTitle
        loadLogoIfNeeded(streamLogo)
        syncDecoderLabel()
        syncFormatLabel()
        syncActionVisibility()
        syncSkipPill()
        syncCenterAndLoading()
        if (screenLocked) setLocked(true)
        if (panelOpen && activePane.isNotBlank()) openPanel(activePane, prevPane)
    }

    fun updateState(st: JSONObject) {
        if (released) return
        if (!draggingSeek) {
            posSec = st.optDouble("t", posSec).coerceAtLeast(0.0)
            posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
            // Duration freezes with position during a drag:
            // the target shown and the target sent must be
            // computed against the same duration.
            durSec = st.optDouble("d", durSec).coerceAtLeast(0.0)
            if (durSec > 0.0 && posSec > durSec) posSec = durSec
        }
        isPaused = st.optBoolean("paused", isPaused)
        isWaiting = st.optBoolean("wait", isWaiting)
        hasStarted = st.optBoolean("started", hasStarted)
        if (!holdSpeedActive) {
            playbackRate = st.optDouble("rate", playbackRate).coerceIn(0.25, 3.0)
        }
        isMuted = st.optBoolean("muted", isMuted)
        volumeGainLabel = st.optString("volumeGain", volumeGainLabel)
        volGainView.text = volumeGainLabel
        volGainView.setTextColor(
            if (volumeGainLabel == "170%") Color.parseColor("#FFD166") else Color.parseColor("#B8B8C0"),
        )
        formatMode = st.optInt("formatMode", formatMode)
        decoderMode = st.optString("decoderMode", decoderMode)
        decoderPick = st.optString("decoderPick", decoderPick)
        currentHeight = st.optInt("height", currentHeight)
        st.optJSONArray("audio")?.let { audioTracks = it }
        st.optJSONArray("subs")?.let { subTracks = it }
        st.optJSONArray("quality")?.let { qualityTracks = it }
        sourceIndex = st.optInt("sourceIndex", sourceIndex)
        st.optJSONObject("skip")?.let { sk ->
            skipLabel = sk.optString("label", "")
            skipTargetSec = sk.optDouble("target", -1.0)
        }
        st.optJSONObject("timing")?.let { tm ->
            timingMin = tm.optDouble("min", -30.0)
            timingMax = tm.optDouble("max", 30.0)
            timingStep = tm.optDouble("step", 0.5)
            subDelaySec = tm.optDouble("value", subDelaySec)
        }
        speedBps = st.optLong("speedBps", speedBps).coerceAtLeast(0L)
        bufAheadSec = st.optDouble("bufAheadSec", bufAheadSec).coerceAtLeast(0.0)

        syncCenterAndLoading()
        syncPlayIcon()
        updateMuteIcon()
        syncDecoderLabel()
        syncFormatLabel()
        syncSpeedLabel()
        syncQualityLabel()
        syncSubHighlight()
        syncActionVisibility()
        syncTimeAndSeek()
        syncSkipPill()
        if (panelOpen && activePane == "timing") refreshDelayViews()
    }

    fun updateVolume(pct: Int) {
        if (released) return
        volumePct = pct.coerceIn(0, 100)
        updateSideMeter(volMeter, volFill, volPctView, volumePct)
        if (!inPip) {
            showMeter(volMeter, hideVolRun)
        }
    }

    fun setBuffering(buffering: Boolean) {
        if (released) return
        isWaiting = buffering
        syncCenterAndLoading()
    }

    private fun syncCenterAndLoading() {
        val showLoadingLogo = (!hasStarted || isWaiting) && !inPip
        if (showLoadingLogo) {
            loadingLayer.visibility = View.VISIBLE
            // Title logo in hand: it alone in the middle, as
            // before. No title logo: app logo in the middle
            // with a seek button on both sides, at the start
            // and on mid-playback buffering alike.
            val fallback = !titleLogoReady
            loadingInner.visibility = if (fallback) View.GONE else View.VISIBLE
            loadingFallbackRow.visibility = if (fallback) View.VISIBLE else View.GONE
            if (!isWaiting || reloadPill.visibility == View.VISIBLE) {
                netSpeedPill.visibility = View.GONE
            } else {
                val speedTxt = when {
                    speedBps >= 1_048_576L ->
                        String.format(Locale.US, "%.1f MB/s", speedBps / 1_048_576.0)
                    speedBps >= 1_024L -> "${speedBps / 1_024L} KB/s"
                    else -> "0 KB/s"
                }
                netSpeedPill.text = "$speedTxt · ${bufAheadSec.roundToInt()}s buf"
                netSpeedPill.setTextColor(
                    when {
                        speedBps >= 1_500_000L -> Color.parseColor("#6EE7B7")
                        speedBps >= 300_000L -> Color.parseColor("#FCD34D")
                        speedBps > 0L -> Color.parseColor("#FCA5A5")
                        else -> Color.parseColor("#B8B8C0")
                    },
                )
                netSpeedPill.visibility = View.VISIBLE
            }
            startLogoPulse()
        } else {
            stopLogoPulse()
            netSpeedPill.visibility = View.GONE
            loadingLayer.visibility = View.GONE
        }
        bufferSpinner.visibility = View.GONE
        centerRow.visibility = if (showLoadingLogo) View.GONE else View.VISIBLE
    }

    fun showReload() {
        if (released || inPip) return
        reloadPill.visibility = View.VISIBLE
        netSpeedPill.visibility = View.GONE
        setControlsVisible(true)
    }

    fun hideReload() {
        reloadPill.visibility = View.GONE
    }

    fun showToast(msg: String, durationMs: Long = 2200L) {
        if (released || inPip || msg.isBlank()) return
        toastPill.text = msg
        mainHandler.removeCallbacks(hideToastRun)
        fadeIn(toastPill)
        mainHandler.postDelayed(hideToastRun, durationMs.coerceIn(800L, 6000L))
    }

    fun handleBack(): Boolean {
        if (panelOpen) {
            if (prevPane.isNotBlank()) {
                val target = prevPane
                prevPane = ""
                openPanel(target)
            } else {
                closePanel()
            }
            return true
        }
        if (screenLocked) {
            showUnlockTemporarily()
            showToast("Screen is locked", 1400L)
            return true
        }
        return false
    }

    fun setPipMode(pip: Boolean) {
        inPip = pip
        visibility = if (pip) View.GONE else View.VISIBLE
        if (pip) {
            endHoldSpeed()
            mainHandler.removeCallbacks(autoHideRun)
            if (panelOpen) closePanel()
        } else {
            syncCenterAndLoading()
            scheduleAutoHide()
        }
    }

    fun trimCaches() {
        thumbCache.evictAll()
    }

    fun release() {
        if (released) return
        endHoldSpeed()
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        stopLogoPulse()
        runCatching { thumbPool.shutdownNow() }
        thumbCache.evictAll()
        loadingLogoView.setImageDrawable(null)
        logoBitmap?.let { if (!it.isRecycled) it.recycle() }
        logoBitmap = null
        appLogoView.setImageDrawable(null)
        appLogoBitmap?.let { if (!it.isRecycled) it.recycle() }
        appLogoBitmap = null
    }

    // -----------------------------------------------------------------------
    // UI Sync helpers
    // -----------------------------------------------------------------------

    private fun setControlsVisible(show: Boolean) {
        if (screenLocked && show) {
            showUnlockTemporarily()
            return
        }
        controlsShown = show
        onCommand("controls", if (show) 1.0 else 0.0)
        if (show) {
            fadeIn(controlsLayer, 160L)
            scheduleAutoHide()
        } else {
            mainHandler.removeCallbacks(autoHideRun)
            fadeOut(controlsLayer, 180L)
        }
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(autoHideRun)
        if (!isPaused && !panelOpen && !draggingSeek && !screenLocked && controlsShown) {
            mainHandler.postDelayed(autoHideRun, 3800L)
        }
    }

    private fun endHoldSpeed() {
        if (!holdSpeedActive) return
        val restore = holdPrevRate
        holdSpeedActive = false
        playbackRate = restore
        syncSpeedLabel()
        mainHandler.removeCallbacks(hideGestureRun)
        fadeOut(gesturePill, 110L)
        if (!released) onCommand("rate", restore)
        scheduleAutoHide()
    }

    private fun setLocked(locked: Boolean) {
        screenLocked = locked
        if (locked) {
            endHoldSpeed()
            closePanel()
            controlsShown = false
            fadeOut(controlsLayer, 140L)
            mainHandler.removeCallbacks(autoHideRun)
            syncSkipPill()
            showUnlockTemporarily()
        } else {
            fadeOut(unlockPill, 140L)
            mainHandler.removeCallbacks(hideUnlockRun)
            controlsShown = true
            fadeIn(controlsLayer, 160L)
            syncSkipPill()
            scheduleAutoHide()
        }
    }

    private fun showUnlockTemporarily() {
        mainHandler.removeCallbacks(hideUnlockRun)
        fadeIn(unlockPill, 140L)
        mainHandler.postDelayed(hideUnlockRun, 3000L)
    }

    private fun syncPlayIcon() {
        playBtn.setImageDrawable(
            PlayerIconDrawable(if (isPaused) PlayerIcon.PLAY else PlayerIcon.PAUSE, Color.WHITE, dp(30)),
        )
    }

    private fun updateMuteIcon() {
        muteBtn.setImageDrawable(
            PlayerIconDrawable(if (isMuted) PlayerIcon.VOLUME_OFF else PlayerIcon.VOLUME_ON, Color.WHITE, dp(21)),
        )
    }

    private fun syncDecoderLabel() {
        val label = when (decoderPick) {
            "hwplus" -> "HW+"
            "hw" -> "HW"
            "sw" -> "SW"
            else -> if (decoderMode.isNotBlank()) "Auto · $decoderMode" else "Auto"
        }
        decoderBtn.text = label
    }

    private fun syncFormatLabel() {
        formatBtn.text = formatNames.getOrElse(formatMode) { "Original" }
    }

    private fun syncSpeedLabel() {
        val txt = if (abs(playbackRate - playbackRate.roundToInt()) < 0.01) {
            "${playbackRate.roundToInt()}×"
        } else {
            String.format(Locale.US, "%.2f×", playbackRate).replace(Regex("0+×$"), "×")
        }
        speedBtn.text = txt
        speedBtn.setTextColor(if (abs(playbackRate - 1.0) > 0.01) Color.parseColor("#FF4D57") else Color.WHITE)
    }

    private fun syncQualityLabel() {
        var active = "Auto"
        for (i in 0 until qualityTracks.length()) {
            val o = qualityTracks.optJSONObject(i) ?: continue
            if (o.optBoolean("on")) {
                active = o.optString("name", "Auto")
                if (active.equals("Auto", true) && currentHeight > 0) active = "${currentHeight}p"
                break
            }
        }
        qualityBtn.text = active
    }

    private fun syncSubHighlight() {
        var on = false
        for (i in 0 until subTracks.length()) {
            if (subTracks.optJSONObject(i)?.optBoolean("on") == true) { on = true; break }
        }
        subsBtn.setTextColor(if (on) Color.parseColor("#FF4D57") else Color.WHITE)
    }

    private fun syncActionVisibility() {
        episodesBtn.visibility = if (episodesList.length() > 0) View.VISIBLE else View.GONE
        qualityBtn.visibility = if (qualityTracks.length() > 1) View.VISIBLE else View.GONE
        sourcesBtn.visibility = if (sourcesList.length() > 0) View.VISIBLE else View.GONE
        audioBtn.visibility = if (audioTracks.length() > 0) View.VISIBLE else View.GONE
        nextBtn.visibility = if (nextEpisodeIndex() >= 0) View.VISIBLE else View.GONE
    }

    // The one overlay position every seek path reads:
    // last synced position extrapolated by elapsed time
    // while playing, clamped to the one duration. A seek
    // made by any path (including earbuds, via state sync)
    // is therefore remembered by all the others.
    private fun currentPosSec(): Double {
        var pos = posSec
        if (!isPaused && hasStarted && !isWaiting && posSyncedAtMs > 0L) {
            val elapsedSec =
                (android.os.SystemClock.elapsedRealtime() - posSyncedAtMs) / 1000.0
            if (elapsedSec > 0.0) pos += elapsedSec * playbackRate
        }
        pos = pos.coerceAtLeast(0.0)
        if (durSec > 0.0) pos = min(pos, durSec)
        return pos
    }

    // One seek path for every seek button: centre row and
    // the loading fallback row flanking the app logo.
    private fun seekBy(deltaSec: Double) {
        if (screenLocked) {
            showUnlockTemporarily()
            return
        }
        var target = max(0.0, currentPosSec() + deltaSec)
        if (durSec > 0.0) target = min(durSec, target)
        posSec = target
        posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
        syncTimeAndSeek()
        showGestureToast(if (deltaSec < 0.0) "−10s" else "+10s", 650L)
        onCommand("seek", target)
        scheduleAutoHide()
    }

    private fun syncTimeAndSeek() {
        if (draggingSeek) return
        curTimeView.text = formatTime(posSec)
        if (durSec > 0.0) {
            remTimeView.text = "−" + formatTime(max(0.0, durSec - posSec))
            seekBar.progress = ((posSec / durSec) * 10000.0).roundToInt().coerceIn(0, 10000)
        } else {
            remTimeView.text = "--:--"
            seekBar.progress = 0
        }
    }

    private fun syncSkipPill() {
        if (skipLabel.isNotBlank() && skipTargetSec >= 0.0 && !inPip && !screenLocked) {
            skipPill.text = skipLabel
            skipPill.visibility = View.VISIBLE
        } else {
            skipPill.visibility = View.GONE
        }
    }

    private fun findCurrentEpisodeIdx(): Int {
        for (i in 0 until episodesList.length()) {
            val row = episodesList.optJSONArray(i) ?: continue
            if (row.optInt(0) == curSeason && row.optInt(1) == curEpisode) return i
        }
        return -1
    }

    private fun nextEpisodeIndex(): Int {
        if (currentEpIdx < 0 || currentEpIdx + 1 >= episodesList.length()) return -1
        return currentEpIdx + 1
    }

    // -----------------------------------------------------------------------
    // Gestures (single tap, double tap, seek, brightness, volume, pinch/pan)
    // -----------------------------------------------------------------------

    private fun installGestures() {
        val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (screenLocked || panelOpen) return false
                isPinching = true
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                dragMode = 0
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (screenLocked || panelOpen) return false
                val next = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 3.0f)
                val zoomed = abs(next - zoomScale) > 0.004f
                if (zoomed) {
                    zoomScale = next
                    onCommand("zoom", zoomScale.toDouble())
                    showGestureToast(String.format(Locale.US, "%.1f×", zoomScale), 900L)
                }
                val dfx = detector.focusX - lastFocusX
                val dfy = detector.focusY - lastFocusY
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                if (zoomScale <= 1.01f) {
                    if (panXFrac != 0f || panYFrac != 0f) {
                        panXFrac = 0f
                        panYFrac = 0f
                        onCommand("panX", 0.0)
                        onCommand("panY", 0.0)
                    }
                } else if (abs(dfx) > 0.5f || abs(dfy) > 0.5f) {
                    val nx = (panXFrac + dfx / max(1f, width.toFloat())).coerceIn(-0.5f, 0.5f)
                    val ny = (panYFrac + dfy / max(1f, height.toFloat())).coerceIn(-0.5f, 0.5f)
                    panXFrac = nx
                    panYFrac = ny
                    onCommand("panX", nx.toDouble())
                    onCommand("panY", ny.toDouble())
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
            }
        })

        val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (panelOpen) {
                    closePanel()
                    return true
                }
                if (screenLocked) {
                    if (unlockPill.visibility == View.VISIBLE && unlockPill.alpha > 0.1f) {
                        fadeOut(unlockPill, 140L)
                    } else {
                        showUnlockTemporarily()
                    }
                    return true
                }
                setControlsVisible(!controlsShown)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (screenLocked || panelOpen) return false
                val w = max(1f, width.toFloat())
                val x = e.x
                when {
                    x < w * 0.38f -> {
                        val target = max(0.0, currentPosSec() - 10.0)
                        posSec = target
                        posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
                        syncTimeAndSeek()
                        showGestureToast("−10s", 700L)
                        onCommand("seek", target)
                    }
                    x > w * 0.62f -> {
                        val cur = currentPosSec()
                        val target = if (durSec > 0.0) min(durSec, cur + 10.0) else cur + 10.0
                        posSec = target
                        posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
                        syncTimeAndSeek()
                        showGestureToast("+10s", 700L)
                        onCommand("seek", target)
                    }
                    else -> {
                        isPaused = !isPaused
                        syncPlayIcon()
                        onCommand(if (isPaused) "pause" else "play", 0.0)
                        showGestureToast(if (isPaused) "Paused" else "Playing", 650L)
                    }
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (released || inPip || screenLocked || panelOpen || isPinching ||
                    dragMode != 0 || isPaused || isWaiting || !hasStarted ||
                    playbackRate >= 1.99
                ) return
                holdPrevRate = playbackRate
                holdSpeedActive = true
                dragMode = 0
                mainHandler.removeCallbacks(autoHideRun)
                mainHandler.removeCallbacks(hideGestureRun)
                runCatching {
                    touchLayer.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                }
                gesturePill.text = "2× »"
                fadeIn(gesturePill, 90L)
                onCommand("rate", 2.0)
            }
        })

        touchLayer.setOnTouchListener { _, ev ->
            if (panelOpen) {
                endHoldSpeed()
                return@setOnTouchListener false
            }
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && holdSpeedActive) {
                endHoldSpeed()
            }
            scaleDetector.onTouchEvent(ev)
            if (ev.pointerCount >= 2 || isPinching) {
                endHoldSpeed()
                waitPinchLift = true
                dragMode = 0
                draggingSeek = false
                return@setOnTouchListener true
            }
            if (waitPinchLift) {
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    waitPinchLift = false
                    dragMode = 0
                }
                return@setOnTouchListener true
            }
            if (holdSpeedActive) {
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    endHoldSpeed()
                }
                return@setOnTouchListener true
            }
            if (!screenLocked) tapDetector.onTouchEvent(ev) else {
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    if (unlockPill.visibility == View.VISIBLE && unlockPill.alpha > 0.1f) {
                        fadeOut(unlockPill, 140L)
                    } else {
                        showUnlockTemporarily()
                    }
                }
                return@setOnTouchListener true
            }

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    dragMode = 0
                    startSeekSec = currentPosSec()
                    startBright = brightnessPct.toFloat()
                    startVol = volumePct.toFloat()
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    val slop = dpF(16f)
                    if (dragMode == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                        if (abs(dx) > abs(dy) * 1.15f && durSec > 0.0) {
                            dragMode = 1
                            draggingSeek = true
                            mainHandler.removeCallbacks(autoHideRun)
                        } else if (abs(dy) > abs(dx) * 1.15f) {
                            dragMode = if (downX < width * 0.5f) 2 else 3
                        }
                    }
                    when (dragMode) {
                        1 -> {
                            val spanSec = min(180.0, max(60.0, durSec * 0.12))
                            val deltaSec = (dx / max(1f, width.toFloat())) * spanSec
                            seekDragTargetSec = (startSeekSec + deltaSec).coerceIn(0.0, durSec)
                            val sign = if (deltaSec >= 0) "+" else "−"
                            showGestureToast(
                                "${formatTime(seekDragTargetSec)}  ($sign${formatTime(abs(deltaSec))})",
                                900L,
                            )
                            seekBar.progress = ((seekDragTargetSec / durSec) * 10000.0).roundToInt().coerceIn(0, 10000)
                            curTimeView.text = formatTime(seekDragTargetSec)
                            remTimeView.text = "−" + formatTime(max(0.0, durSec - seekDragTargetSec))
                        }

                        2 -> {
                            val delta = (-dy / max(1f, height * 0.65f)) * 100f
                            val next = (startBright + delta).roundToInt().coerceIn(3, 100)
                            if (next != brightnessPct) {
                                brightnessPct = next
                                updateSideMeter(brightMeter, brightFill, brightPctView, next)
                                showMeter(brightMeter, hideBrightRun)
                                onCommand("light", next.toDouble())
                            }
                        }

                        3 -> {
                            val delta = (-dy / max(1f, height * 0.65f)) * 100f
                            val next = (startVol + delta).roundToInt().coerceIn(0, 100)
                            if (next != volumePct) {
                                volumePct = next
                                updateSideMeter(volMeter, volFill, volPctView, next)
                                showMeter(volMeter, hideVolRun)
                                onCommand("volume", next.toDouble())
                            }
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode == 1) {
                        draggingSeek = false
                        if (ev.actionMasked == MotionEvent.ACTION_UP) {
                            posSec = seekDragTargetSec
                            posSyncedAtMs = android.os.SystemClock.elapsedRealtime()
                            onCommand("seek", seekDragTargetSec)
                        } else {
                            // Cancelled drag seeks nowhere;
                            // display returns to the real
                            // remembered position.
                            syncTimeAndSeek()
                        }
                        scheduleAutoHide()
                    }
                    dragMode = 0
                }
            }
            true
        }
    }

    // -----------------------------------------------------------------------
    // Native Modal Picker Sheets (Phase 2 — 1:1 parity)
    // -----------------------------------------------------------------------

    private var delayValueView: TextView? = null

    private fun openPanel(id: String, from: String = "") {
        endHoldSpeed()
        activePane = id
        prevPane = from
        panelOpen = true
        mainHandler.removeCallbacks(autoHideRun)
        onCommand("menu", 1.0)
        delayValueView = null
        modalBody.removeAllViews()
        modalBackBtn.visibility = if (from.isNotBlank()) View.VISIBLE else View.GONE
        modalTitleView.text = when (id) {
            "decoder" -> "Decoder"
            "speed" -> "Playback speed"
            "format" -> "Aspect ratio"
            "resolution" -> "Video quality"
            "sources" -> "Sources"
            "audio" -> "Audio & language"
            "tracks" -> "Subtitles"
            "timing" -> "Subtitle timing"
            "appearance" -> "Subtitle appearance"
            "episodes" -> "Episodes"
            "seasons" -> "Seasons"
            else -> ""
        }
        resizeModalCard()

        when (id) {
            "decoder" -> renderDecoderPanel()
            "speed" -> renderSpeedPanel()
            "resolution" -> renderQualityPanel()
            "sources" -> renderSourcesPanel()
            "audio" -> renderAudioPanel()
            "tracks" -> renderSubTracksPanel()
            "timing" -> renderTimingPanel()
            "appearance" -> renderAppearancePanel()
            "episodes" -> renderEpisodesPanel(if (lastSeasonShown > 0) lastSeasonShown else curSeason)
            "seasons" -> renderSeasonsPanel()
        }
        modalScroll.scrollTo(0, 0)
        val wasOpen = modalScrim.visibility == View.VISIBLE && modalScrim.alpha > 0.05f
        modalScrim.animate().cancel()
        modalCard.animate().cancel()
        if (!wasOpen) {
            val slideW = (modalCard.layoutParams?.width?.takeIf { it > 0 } ?: dp(360)).toFloat()
            modalScrim.alpha = 0f
            modalScrim.visibility = View.VISIBLE
            modalCard.translationX = slideW
            modalScrim.animate().alpha(1f).setDuration(180L).setListener(null).start()
            modalCard.animate().translationX(0f).setDuration(220L)
                .setInterpolator(DecelerateInterpolator()).setListener(null).start()
        } else {
            modalScrim.alpha = 1f
            modalCard.translationX = 0f
        }
    }

    private fun closePanel() {
        panelOpen = false
        activePane = ""
        prevPane = ""
        delayValueView = null
        onCommand("menu", 0.0)
        if (modalScrim.visibility == View.VISIBLE) {
            val slideW = (modalCard.width.takeIf { it > 0 }
                ?: modalCard.layoutParams?.width?.takeIf { it > 0 } ?: dp(360)).toFloat()
            modalScrim.animate().cancel()
            modalCard.animate().cancel()
            modalCard.animate().translationX(slideW).setDuration(180L)
                .setInterpolator(AccelerateInterpolator()).setListener(null).start()
            modalScrim.animate().alpha(0f).setDuration(180L)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        modalScrim.visibility = View.GONE
                        modalCard.translationX = 0f
                    }
                }).start()
        }
        scheduleAutoHide()
    }

    private fun renderDecoderPanel() {
        val opts = listOf(
            Triple("auto", "Auto — based on source", 0),
            Triple("hw", "HW — hardware copy", 1),
            Triple("hwplus", "HW+ — zero-copy (4K)", 3),
            Triple("sw", "SW — software", 2),
        )
        for ((key, label, code) in opts) {
            addOptionRow(label, decoderPick == key) {
                decoderPick = key
                syncDecoderLabel()
                onCommand("decoder", code.toDouble())
                closePanel()
            }
        }
    }

    private fun renderSpeedPanel() {
        val values = doubleArrayOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)
        for (v in values) {
            val lbl = if (v == 1.0) "1× · Normal" else {
                String.format(Locale.US, "%.2f×", v).replace(Regex("0+×$"), "×")
            }
            addOptionRow(lbl, abs(playbackRate - v) < 0.02) {
                playbackRate = v
                syncSpeedLabel()
                onCommand("rate", v)
                closePanel()
            }
        }
    }

    private fun renderQualityPanel() {
        if (qualityTracks.length() <= 1) {
            val cur = if (currentHeight > 0) "Playing at ${currentHeight}p" else "Automatic quality"
            modalBody.addView(TextView(context).apply {
                text = cur
                setTextColor(Color.parseColor("#B8B8C0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(10), dp(12), dp(10), dp(12))
            })
            addOptionRow("Check again", false) {
                onCommand("discover", 0.0)
                closePanel()
            }
            return
        }
        for (i in 0 until qualityTracks.length()) {
            val q = qualityTracks.optJSONObject(i) ?: continue
            val name = q.optString("name", "Auto")
            val h = q.optInt("height", 0)
            val on = q.optBoolean("on")
            val label = if (name.equals("Auto", true) && currentHeight > 0 && on) "$name · ${currentHeight}p" else name
            addOptionRow(label, on) {
                onCommand("qualityHeight", h.toDouble())
                closePanel()
            }
        }
    }

    private fun renderSourcesPanel() {
        if (sourcesList.length() == 0) {
            modalBody.addView(makeEmptyText("No alternate sources available."))
            return
        }
        for (i in 0 until sourcesList.length()) {
            val row = sourcesList.optJSONArray(i) ?: continue
            val title = row.optString(0, "Source ${i + 1}")
            val detail = row.optString(1, "")
            val origin = row.optString(5, "")
            val active = i == sourceIndex
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = pillBg(
                    if (active) Color.parseColor("#29FA152B") else Color.parseColor("#12FFFFFF"),
                    if (active) Color.parseColor("#9EFA152B") else Color.parseColor("#1FFFFFFF"),
                    14f,
                )
                setOnClickListener {
                    if (i != sourceIndex) {
                        sourceIndex = i
                        showToast("Switching source…", 1800L)
                        onCommand("source", i.toDouble())
                    }
                    closePanel()
                }
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (origin.isNotBlank()) {
                val badgeBg = when (origin) {
                    "CloudStream" -> Color.parseColor("#B26A00")
                    "P2P" -> Color.parseColor("#7B4C9E")
                    else -> Color.parseColor("#2B5FAD")
                }
                top.addView(TextView(context).apply {
                    text = origin
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = pillBg(badgeBg, Color.TRANSPARENT, 999f)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) })
            }
            top.addView(TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (active) {
                top.addView(TextView(context).apply {
                    text = "PLAYING"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = pillBg(Color.parseColor("#FA152B"), Color.TRANSPARENT, 999f)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(6) })
            }
            card.addView(top)
            if (detail.isNotBlank()) {
                card.addView(TextView(context).apply {
                    text = detail
                    setTextColor(Color.parseColor("#B8B8C0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                })
            }
            modalBody.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderAudioPanel() {
        if (audioTracks.length() == 0) {
            modalBody.addView(makeEmptyText("No audio tracks reported."))
            return
        }
        for (i in 0 until audioTracks.length()) {
            val t = audioTracks.optJSONObject(i) ?: continue
            addOptionRow(t.optString("name", "Track ${i + 1}"), t.optBoolean("on")) {
                onCommand("audio", i.toDouble())
                closePanel()
            }
        }
    }

    private fun renderSubTracksPanel() {
        var anyOn = false
        for (i in 0 until subTracks.length()) {
            if (subTracks.optJSONObject(i)?.optBoolean("on") == true) { anyOn = true; break }
        }
        addOptionRow("Off", !anyOn) {
            onCommand("subs", -1.0)
            closePanel()
        }
        for (i in 0 until subTracks.length()) {
            val t = subTracks.optJSONObject(i) ?: continue
            addOptionRow(t.optString("name", "Subtitle ${i + 1}"), t.optBoolean("on")) {
                onCommand("subs", i.toDouble())
                closePanel()
            }
        }
        modalBody.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#18FFFFFF"))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        })
        addNavRow("Subtitle timing", formatDelayLabel(subDelaySec)) {
            openPanel("timing", "tracks")
        }
        addNavRow("Subtitle appearance", "") {
            openPanel("appearance", "tracks")
        }
    }

    private fun renderTimingPanel() {
        val label = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(14))
        }
        delayValueView = label
        refreshDelayViews()
        modalBody.addView(label)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val shifts = listOf(-5.0 to "−5 s", -0.5 to "−0.5 s", 0.0 to "Reset", 0.5 to "+0.5 s", 5.0 to "+5 s")
        for ((delta, txt) in shifts) {
            val chip = TextView(context).apply {
                text = txt
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(9), dp(8), dp(9))
                background = pillBg(
                    if (delta == 0.0) Color.parseColor("#24FFFFFF") else Color.parseColor("#12FFFFFF"),
                    if (delta == 0.0) Color.parseColor("#40FFFFFF") else Color.parseColor("#1FFFFFFF"),
                    12f,
                )
                setOnClickListener {
                    val next = if (delta == 0.0) 0.0 else (subDelaySec + delta).coerceIn(timingMin, timingMax)
                    subDelaySec = (next * 100.0).roundToInt() / 100.0
                    refreshDelayViews()
                    onCommand("delay", subDelaySec)
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(3); marginEnd = dp(3)
            })
        }
        modalBody.addView(row)
        modalBody.addView(TextView(context).apply {
            text = "Earlier  ←     →  Later"
            setTextColor(Color.parseColor("#9A9AA2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        })
    }

    private fun refreshDelayViews() {
        delayValueView?.text = formatDelayLabel(subDelaySec)
    }

    private fun formatDelayLabel(sec: Double): String = when {
        abs(sec) < 0.01 -> "In sync"
        sec < 0 -> String.format(Locale.US, "%.1f s earlier", abs(sec))
        else -> String.format(Locale.US, "%.1f s later", sec)
    }

    private fun renderAppearancePanel() {
        val previewBox = FrameLayout(context).apply {
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = pillBg(Color.parseColor("#22FFFFFF"), Color.parseColor("#1FFFFFFF"), 12f)
        }
        val previewText = TextView(context).apply {
            text = "Subtitle preview"
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        previewBox.addView(previewText, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
        modalBody.addView(previewBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) })

        fun applyPreview() {
            val fg = applyHexAlpha(lookColor, lookOpacity)
            val bg = applyHexAlpha(lookBox, lookAlpha)
            previewText.setTextColor(fg)
            previewText.setTextSize(TypedValue.COMPLEX_UNIT_SP, (16f * lookSize).toFloat())
            previewText.background = pillBg(bg, Color.TRANSPARENT, 6f)
            if (lookEdge > 0) {
                previewText.setShadowLayer(
                    dpF(if (lookEdge == 2) 2.5f else 4f),
                    dpF(if (lookEdge == 2) 0.5f else 1f),
                    dpF(if (lookEdge == 2) 0.5f else 1.5f),
                    Color.BLACK,
                )
            } else {
                previewText.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
        }
        fun pushSubStyle() {
            onCommand("subSize", lookSize)
            onCommand("subColor", parseHexRgb(lookColor).toDouble())
            onCommand("subOpacity", lookOpacity)
            onCommand("subBox", parseHexRgb(lookBox).toDouble())
            onCommand("subAlpha", lookAlpha)
            onCommand("subEdge", lookEdge.toDouble())
            applyPreview()
        }

        val chipGroups = mutableListOf<Pair<() -> Boolean, TextView>>()
        fun addLookGroup(label: String, items: List<Pair<String, () -> Boolean>>, onPick: (Int) -> Unit) {
            modalBody.addView(TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#9A9AA2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(2), dp(6), 0, dp(4))
            })
            val hs = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            items.forEachIndexed { idx, (name, isOn) ->
                val chip = TextView(context).apply {
                    text = name
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    setOnClickListener {
                        onPick(idx)
                        pushSubStyle()
                        for ((pred, v) in chipGroups) {
                            val active = pred()
                            v.background = pillBg(
                                if (active) Color.parseColor("#24FFFFFF") else Color.parseColor("#12FFFFFF"),
                                if (active) Color.parseColor("#40FFFFFF") else Color.parseColor("#1FFFFFFF"),
                                999f,
                            )
                        }
                    }
                }
                chipGroups.add(isOn to chip)
                line.addView(chip, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) })
            }
            hs.addView(line)
            modalBody.addView(hs)
        }

        val sizes = listOf(0.82 to "Small", 1.0 to "Medium", 1.24 to "Large", 1.45 to "Extra large")
        addLookGroup("TEXT SIZE", sizes.map { it.second to { abs(lookSize - it.first) < 0.01 } }) { lookSize = sizes[it].first }
        val colors = listOf("#ffffff" to "White", "#ffdf55" to "Yellow", "#9be6ff" to "Blue", "#8fffb8" to "Green", "#101010" to "Black")
        addLookGroup("TEXT COLOR", colors.map { it.second to { lookColor == it.first } }) { lookColor = colors[it].first }
        val opacities = listOf(0.5 to "50%", 0.75 to "75%", 1.0 to "100%")
        addLookGroup("TEXT OPACITY", opacities.map { it.second to { abs(lookOpacity - it.first) < 0.01 } }) { lookOpacity = opacities[it].first }
        val boxes = listOf("#000000" to "Black", "#282c35" to "Slate", "#153351" to "Navy", "#ffffff" to "White")
        addLookGroup("BACKGROUND", boxes.map { it.second to { lookBox == it.first } }) { lookBox = boxes[it].first }
        val alphas = listOf(0.0 to "Off", 0.25 to "25%", 0.5 to "50%", 0.75 to "75%", 1.0 to "100%")
        addLookGroup("BACKGROUND OPACITY", alphas.map { it.second to { abs(lookAlpha - it.first) < 0.01 } }) { lookAlpha = alphas[it].first }
        val edges = listOf(0 to "None", 1 to "Shadow", 2 to "Outline")
        addLookGroup("EDGE STYLE", edges.map { it.second to { lookEdge == it.first } }) { lookEdge = edges[it].first }

        for ((pred, v) in chipGroups) {
            val active = pred()
            v.background = pillBg(
                if (active) Color.parseColor("#24FFFFFF") else Color.parseColor("#12FFFFFF"),
                if (active) Color.parseColor("#40FFFFFF") else Color.parseColor("#1FFFFFFF"),
                999f,
            )
        }
        applyPreview()

        val reset = makePillBtn("Reset appearance") {
            lookSize = 1.0; lookColor = "#ffffff"; lookOpacity = 1.0
            lookBox = "#000000"; lookAlpha = 0.0; lookEdge = 1
            pushSubStyle()
            openPanel("appearance", prevPane)
        }.apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        modalBody.addView(reset, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })
    }

    private fun seasonNumbers(): List<Int> {
        val set = linkedSetOf<Int>()
        for (i in 0 until episodesList.length()) {
            val row = episodesList.optJSONArray(i) ?: continue
            set.add(row.optInt(0, 1))
        }
        return set.toList()
    }

    private fun renderSeasonsPanel() {
        for (s in seasonNumbers()) {
            addOptionRow("Season $s", s == lastSeasonShown) {
                lastSeasonShown = s
                openPanel("episodes")
            }
        }
    }

    private fun renderEpisodesPanel(season: Int) {
        val seasons = seasonNumbers()
        if (seasons.isEmpty()) {
            modalBody.addView(makeEmptyText("No episodes available."))
            return
        }
        val activeSeason = if (seasons.contains(season)) season else seasons.first()
        lastSeasonShown = activeSeason
        val seasonBtn = makePillBtn("Season $activeSeason" + if (seasons.size > 1) "  ▾" else "") {
            if (seasons.size > 1) openPanel("seasons", "episodes")
        }.apply {
            isEnabled = seasons.size > 1
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        modalBody.addView(seasonBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) })

        for (i in 0 until episodesList.length()) {
            val row = episodesList.optJSONArray(i) ?: continue
            if (row.optInt(0, 1) != activeSeason) continue
            val epNum = row.optInt(1, 0)
            val epTitle = row.optString(2, "Episode $epNum")
            val air = row.optString(3, "")
            val desc = row.optString(4, "")
            val pct = if (i == currentEpIdx && durSec > 0.0) {
                ((posSec / durSec) * 100.0).coerceIn(0.0, 100.0)
            } else {
                row.optDouble(5, 0.0).coerceIn(0.0, 100.0)
            }
            val thumb = row.optString(7, "").ifBlank { row.optString(8, "") }
            val isNow = i == currentEpIdx

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(10), dp(8))
                background = pillBg(
                    if (isNow) Color.parseColor("#29FA152B") else Color.parseColor("#12FFFFFF"),
                    if (isNow) Color.parseColor("#9EFA152B") else Color.parseColor("#1FFFFFFF"),
                    14f,
                )
                setOnClickListener {
                    closePanel()
                    if (!isNow) {
                        showToast("Loading S$activeSeason E$epNum…", 2000L)
                        onCommand("episode", i.toDouble())
                    }
                }
            }
            val thumbWrap = FrameLayout(context).apply {
                background = pillBg(Color.parseColor("#1F1F24"), Color.TRANSPARENT, 8f)
                clipToOutline = true
            }
            val img = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            thumbWrap.addView(img, fullParams())
            if (pct > 0.5) {
                val track = FrameLayout(context).apply { setBackgroundColor(Color.parseColor("#66000000")) }
                val fill = View(context).apply { setBackgroundColor(Color.parseColor("#FA152B")) }
                val wPx = (dp(96) * pct / 100.0).roundToInt().coerceAtLeast(dp(2))
                track.addView(fill, LayoutParams(wPx, ViewGroup.LayoutParams.MATCH_PARENT))
                thumbWrap.addView(track, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM))
            }
            loadThumbAsync(thumb, img)
            card.addView(thumbWrap, LinearLayout.LayoutParams(dp(96), dp(56)).apply { marginEnd = dp(10) })

            val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(context).apply {
                text = "$epNum. $epTitle"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val subText = when {
                isNow -> "Now playing"
                pct >= 95.0 -> "Watched"
                pct > 0.0 -> "${pct.toInt()}% watched"
                air.isNotBlank() -> air
                else -> "Episode $epNum"
            }
            textCol.addView(TextView(context).apply {
                text = subText
                setTextColor(if (isNow) Color.parseColor("#FF5C66") else Color.parseColor("#A8A8B2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            })
            if (desc.isNotBlank()) {
                textCol.addView(TextView(context).apply {
                    text = desc
                    setTextColor(Color.parseColor("#9C9CA6"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }
            card.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            modalBody.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) })
        }
    }

    private fun addOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = pillBg(
                if (selected) Color.parseColor("#24FFFFFF") else Color.parseColor("#12FFFFFF"),
                if (selected) Color.parseColor("#40FFFFFF") else Color.parseColor("#1FFFFFFF"),
                14f,
            )
            setOnClickListener { onClick() }
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (selected) {
            row.addView(ImageView(context).apply {
                setImageDrawable(PlayerIconDrawable(PlayerIcon.CHECK, Color.WHITE, dp(18)))
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
        }
        modalBody.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) })
    }

    private fun addNavRow(label: String, valueText: String, onClick: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(14), dp(13), dp(12), dp(13))
            background = pillBg(Color.parseColor("#12FFFFFF"), Color.parseColor("#1FFFFFFF"), 14f)
            setOnClickListener { onClick() }
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (valueText.isNotBlank()) {
            row.addView(TextView(context).apply {
                text = valueText
                setTextColor(Color.parseColor("#B8B8C0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, 0, dp(6), 0)
            })
        }
        row.addView(ImageView(context).apply {
            setImageDrawable(PlayerIconDrawable(PlayerIcon.CHEVRON_RIGHT, Color.parseColor("#B8B8C0"), dp(16)))
        }, LinearLayout.LayoutParams(dp(16), dp(16)))
        modalBody.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) })
    }

    // -----------------------------------------------------------------------
    // Image loaders (bounded small bitmaps, recycled on release)
    // -----------------------------------------------------------------------

    private fun loadLogoIfNeeded(url: String) {
        if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            // No title logo: app-logo fallback row, no text.
            titleLogoReady = false
            loadingLogoView.visibility = View.GONE
            syncCenterAndLoading()
            return
        }
        if (url == logoUrlLoaded && logoBitmap != null) {
            titleLogoReady = true
            loadingLogoView.setImageBitmap(logoBitmap)
            loadingLogoView.visibility = View.VISIBLE
            syncCenterAndLoading()
            return
        }
        logoUrlLoaded = url
        // Until the title logo lands (and if it never does)
        // the app-logo fallback row shows instead of text.
        titleLogoReady = false
        loadingLogoView.visibility = View.GONE
        syncCenterAndLoading()
        val appCtx = context.applicationContext
        thumbPool.execute {
            if (released) return@execute
            val bmp = fetchScaledBitmap(appCtx, url, dp(320), dp(120)) ?: return@execute
            mainHandler.post {
                if (released || url != logoUrlLoaded) {
                    if (!bmp.isRecycled) bmp.recycle()
                    return@post
                }
                loadingLogoView.setImageDrawable(null)
                logoBitmap?.let { if (!it.isRecycled) it.recycle() }
                logoBitmap = bmp
                titleLogoReady = true
                loadingLogoView.setImageBitmap(bmp)
                loadingLogoView.visibility = View.VISIBLE
                syncCenterAndLoading()
            }
        }
    }

    private fun loadThumbAsync(url: String, target: ImageView) {
        if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) return
        target.tag = url
        thumbCache.get(url)?.let {
            if (!it.isRecycled) { target.setImageBitmap(it); return }
        }
        val appCtx = context.applicationContext
        thumbPool.execute {
            if (released) return@execute
            val bmp = fetchScaledBitmap(appCtx, url, dp(192), dp(112)) ?: return@execute
            thumbCache.put(url, bmp)
            mainHandler.post {
                if (!released && target.tag == url) target.setImageBitmap(bmp)
            }
        }
    }

    private fun fetchScaledBitmap(ctx: Context, url: String, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val req = okhttp3.Request.Builder().url(url).build()
            DnsSettings.client(ctx).newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val bytes = res.body?.bytes() ?: return null
                if (bytes.size > 4 * 1024 * 1024) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
        } catch (_: Throwable) {
            null
        }
    }

    // -----------------------------------------------------------------------
    // View builders & animations
    // -----------------------------------------------------------------------

    private fun buildSideMeter(icon: PlayerIcon): Triple<LinearLayout, View, TextView> {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = pillBg(Color.parseColor("#CC141418"), Color.parseColor("#28FFFFFF"), 999f)
            visibility = View.GONE
            alpha = 0f
        }
        val ic = ImageView(context).apply {
            setImageDrawable(PlayerIconDrawable(icon, Color.WHITE, dp(18)))
        }
        val track = FrameLayout(context).apply {
            background = pillBg(Color.parseColor("#44FFFFFF"), Color.TRANSPARENT, 999f)
        }
        val fill = View(context).apply {
            background = pillBg(Color.WHITE, Color.TRANSPARENT, 999f)
        }
        track.addView(fill, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40), Gravity.BOTTOM))
        val pct = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            text = "0%"
        }
        box.addView(ic, LinearLayout.LayoutParams(dp(18), dp(18)).apply { bottomMargin = dp(8) })
        box.addView(track, LinearLayout.LayoutParams(dp(5), dp(100)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        box.addView(pct, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) })
        return Triple(box, fill, pct)
    }

    private fun updateSideMeter(box: LinearLayout, fill: View, pctView: TextView, pct: Int) {
        val clamped = pct.coerceIn(0, 100)
        val lp = fill.layoutParams as? LayoutParams ?: return
        lp.height = (dp(100) * clamped / 100f).roundToInt()
        fill.layoutParams = lp
        pctView.text = "$clamped%"
        box.requestLayout()
    }

    private fun showMeter(box: View, hideRun: Runnable) {
        mainHandler.removeCallbacks(hideRun)
        fadeIn(box, 110L)
        mainHandler.postDelayed(hideRun, 1100L)
    }

    private fun showGestureToast(msg: String, durationMs: Long) {
        gesturePill.text = msg
        mainHandler.removeCallbacks(hideGestureRun)
        fadeIn(gesturePill, 90L)
        mainHandler.postDelayed(hideGestureRun, durationMs)
    }

    private fun startLogoPulse() {
        if (loadingLayer.visibility != View.VISIBLE) return
        // Pulse only the logo in the middle, whichever one
        // is showing; the flanking seek buttons stay steady.
        val target: View = if (titleLogoReady) loadingInner else appLogoView
        if (logoPulseAnim?.isRunning == true && logoPulseTarget === target) return
        logoPulseAnim?.cancel()
        logoPulseTarget?.alpha = 1f
        logoPulseTarget = target
        logoPulseAnim = ObjectAnimator.ofFloat(target, View.ALPHA, 1f, 0.45f).apply {
            duration = 900L
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
    }

    private fun stopLogoPulse() {
        logoPulseAnim?.cancel()
        logoPulseAnim = null
        logoPulseTarget?.alpha = 1f
        logoPulseTarget = null
        loadingInner.alpha = 1f
        appLogoView.alpha = 1f
    }

    private fun fadeIn(v: View, durMs: Long = 150L) {
        v.animate().cancel()
        if (v.visibility != View.VISIBLE) {
            v.alpha = 0f
            v.visibility = View.VISIBLE
        }
        v.animate().alpha(1f).setDuration(durMs).setListener(null).start()
    }

    private fun fadeOut(v: View, durMs: Long = 160L) {
        if (v.visibility != View.VISIBLE) return
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(durMs).setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                v.visibility = View.GONE
            }
        }).start()
    }

    private fun makeIconBtn(icon: PlayerIcon, iconDp: Int, sizeDp: Int, onClick: () -> Unit): ImageView {
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(PlayerIconDrawable(icon, Color.WHITE, dp(iconDp)))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun makeTransportBtn(icon: PlayerIcon, iconDp: Int, sizeDp: Int, primary: Boolean, onClick: () -> Unit): ImageView {
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(PlayerIconDrawable(icon, Color.WHITE, dp(iconDp)))
            background = pillBg(
                if (primary) Color.parseColor("#66000000") else Color.parseColor("#3B000000"),
                Color.parseColor("#33FFFFFF"),
                999f,
            )
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun makePillBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = pillBg(Color.parseColor("#3BFFFFFF"), Color.parseColor("#30FFFFFF"), 999f)
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun makeActionChip(label: String, icon: PlayerIcon, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            val d = PlayerIconDrawable(icon, Color.WHITE, dp(16))
            d.setBounds(0, 0, dp(16), dp(16))
            setCompoundDrawables(d, null, null, null)
            compoundDrawablePadding = dp(5)
            isClickable = true
            setOnClickListener {
                onClick()
                scheduleAutoHide()
            }
        }
    }

    private fun makeTimeView(initial: String): TextView {
        return TextView(context).apply {
            text = initial
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            minWidth = dp(44)
        }
    }

    private fun makeEmptyText(msg: String): TextView = TextView(context).apply {
        text = msg
        setTextColor(Color.parseColor("#B0B0B8"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(22), dp(12), dp(22))
    }

    private fun pillBg(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }
    }

    private fun sidePanelBg(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable {
        val r = dpF(radiusDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }
    }

    private fun buildSeekDrawable(): Drawable {
        val bg = GradientDrawable().apply {
            cornerRadius = dpF(2f)
            setColor(Color.parseColor("#57FFFFFF"))
            setSize(0, dp(4))
        }
        val prog = ClipDrawable(
            GradientDrawable().apply {
                cornerRadius = dpF(2f)
                setColor(Color.parseColor("#FA152B"))
                setSize(0, dp(4))
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL,
        )
        return LayerDrawable(arrayOf(bg, prog)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            setLayerHeight(0, dp(4))
            setLayerHeight(1, dp(4))
            setLayerGravity(0, Gravity.CENTER_VERTICAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL)
        }
    }

    private fun fullParams() = LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )

    private fun formatTime(sec: Double): String {
        val total = max(0, sec.toInt())
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun parseHexRgb(hex: String): Int {
        return try {
            Color.parseColor(hex) and 0xFFFFFF
        } catch (_: Throwable) {
            0xFFFFFF
        }
    }

    private fun applyHexAlpha(hex: String, alpha: Double): Int {
        val rgb = parseHexRgb(hex)
        val a = (alpha.coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
        return Color.argb(a, (rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
    }

    // -----------------------------------------------------------------------
    // Lightweight Canvas Vector Icons (crisp at any DPI, zero XML assets)
    // -----------------------------------------------------------------------

    private enum class PlayerIcon {
        BACK, CLOSE, PLAY, PAUSE, REWIND, FORWARD,
        VOLUME_ON, VOLUME_OFF, LOCK_OPEN, LOCK_CLOSED, SUN,
        SPEED, EPISODES, FORMAT, QUALITY, SOURCES, AUDIO, SUBS, NEXT,
        CHECK, CHEVRON_RIGHT,
    }

    private class PlayerIconDrawable(
        private val icon: PlayerIcon,
        color: Int,
        private val sizePx: Int,
    ) : Drawable() {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = sizePx * 0.09f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
            val h = b.height().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
            val s = min(w, h)
            val ox = b.left + (w - s) * 0.5f
            val oy = b.top + (h - s) * 0.5f
            val p = Path()
            fun x(f: Float) = ox + f * s
            fun y(f: Float) = oy + f * s
            stroke.strokeWidth = s * 0.085f

            when (icon) {
                PlayerIcon.BACK -> {
                    canvas.drawLine(x(0.80f), y(0.50f), x(0.20f), y(0.50f), stroke)
                    p.moveTo(x(0.46f), y(0.24f)); p.lineTo(x(0.20f), y(0.50f)); p.lineTo(x(0.46f), y(0.76f))
                    canvas.drawPath(p, stroke)
                }
                PlayerIcon.CLOSE -> {
                    canvas.drawLine(x(0.25f), y(0.25f), x(0.75f), y(0.75f), stroke)
                    canvas.drawLine(x(0.75f), y(0.25f), x(0.25f), y(0.75f), stroke)
                }
                PlayerIcon.PLAY -> {
                    p.moveTo(x(0.30f), y(0.18f)); p.lineTo(x(0.82f), y(0.50f)); p.lineTo(x(0.30f), y(0.82f)); p.close()
                    canvas.drawPath(p, fill)
                }
                PlayerIcon.PAUSE -> {
                    canvas.drawRoundRect(RectF(x(0.24f), y(0.20f), x(0.42f), y(0.80f)), s * 0.05f, s * 0.05f, fill)
                    canvas.drawRoundRect(RectF(x(0.58f), y(0.20f), x(0.76f), y(0.80f)), s * 0.05f, s * 0.05f, fill)
                }
                PlayerIcon.REWIND -> {
                    canvas.drawArc(RectF(x(0.18f), y(0.20f), x(0.82f), y(0.84f)), 240f, 260f, false, stroke)
                    p.moveTo(x(0.30f), y(0.16f)); p.lineTo(x(0.18f), y(0.32f)); p.lineTo(x(0.36f), y(0.36f))
                    canvas.drawPath(p, stroke)
                }
                PlayerIcon.FORWARD -> {
                    canvas.drawArc(RectF(x(0.18f), y(0.20f), x(0.82f), y(0.84f)), 40f, 260f, false, stroke)
                    p.moveTo(x(0.70f), y(0.16f)); p.lineTo(x(0.82f), y(0.32f)); p.lineTo(x(0.64f), y(0.36f))
                    canvas.drawPath(p, stroke)
                }
                PlayerIcon.VOLUME_ON -> {
                    p.moveTo(x(0.16f), y(0.38f)); p.lineTo(x(0.34f), y(0.38f)); p.lineTo(x(0.54f), y(0.20f))
                    p.lineTo(x(0.54f), y(0.80f)); p.lineTo(x(0.34f), y(0.62f)); p.lineTo(x(0.16f), y(0.62f)); p.close()
                    canvas.drawPath(p, fill)
                    canvas.drawArc(RectF(x(0.46f), y(0.32f), x(0.72f), y(0.68f)), -55f, 110f, false, stroke)
                    canvas.drawArc(RectF(x(0.48f), y(0.18f), x(0.86f), y(0.82f)), -55f, 110f, false, stroke)
                }
                PlayerIcon.VOLUME_OFF -> {
                    p.moveTo(x(0.16f), y(0.38f)); p.lineTo(x(0.34f), y(0.38f)); p.lineTo(x(0.54f), y(0.20f))
                    p.lineTo(x(0.54f), y(0.80f)); p.lineTo(x(0.34f), y(0.62f)); p.lineTo(x(0.16f), y(0.62f)); p.close()
                    canvas.drawPath(p, fill)
                    canvas.drawLine(x(0.66f), y(0.38f), x(0.86f), y(0.62f), stroke)
                    canvas.drawLine(x(0.86f), y(0.38f), x(0.66f), y(0.62f), stroke)
                }
                PlayerIcon.LOCK_OPEN -> {
                    canvas.drawRoundRect(RectF(x(0.22f), y(0.46f), x(0.78f), y(0.84f)), s * 0.08f, s * 0.08f, stroke)
                    canvas.drawArc(RectF(x(0.32f), y(0.16f), x(0.68f), y(0.52f)), 180f, 160f, false, stroke)
                }
                PlayerIcon.LOCK_CLOSED -> {
                    canvas.drawRoundRect(RectF(x(0.22f), y(0.46f), x(0.78f), y(0.84f)), s * 0.08f, s * 0.08f, stroke)
                    canvas.drawArc(RectF(x(0.32f), y(0.16f), x(0.68f), y(0.52f)), 180f, 180f, false, stroke)
                }
                PlayerIcon.SUN -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.18f, stroke)
                    for (i in 0 until 8) {
                        val ang = Math.toRadians((i * 45).toDouble())
                        val cs = kotlin.math.cos(ang).toFloat()
                        val sn = kotlin.math.sin(ang).toFloat()
                        canvas.drawLine(
                            x(0.50f + cs * 0.30f), y(0.50f + sn * 0.30f),
                            x(0.50f + cs * 0.42f), y(0.50f + sn * 0.42f), stroke,
                        )
                    }
                }
                PlayerIcon.SPEED -> {
                    canvas.drawArc(RectF(x(0.16f), y(0.20f), x(0.84f), y(0.88f)), 155f, 230f, false, stroke)
                    canvas.drawLine(x(0.50f), y(0.56f), x(0.70f), y(0.36f), stroke)
                }
                PlayerIcon.EPISODES -> {
                    canvas.drawRoundRect(RectF(x(0.16f), y(0.22f), x(0.84f), y(0.44f)), s * 0.04f, s * 0.04f, stroke)
                    canvas.drawRoundRect(RectF(x(0.16f), y(0.56f), x(0.84f), y(0.78f)), s * 0.04f, s * 0.04f, stroke)
                }
                PlayerIcon.FORMAT -> {
                    canvas.drawRoundRect(RectF(x(0.14f), y(0.24f), x(0.86f), y(0.76f)), s * 0.06f, s * 0.06f, stroke)
                    canvas.drawLine(x(0.32f), y(0.42f), x(0.32f), y(0.58f), stroke)
                    canvas.drawLine(x(0.68f), y(0.42f), x(0.68f), y(0.58f), stroke)
                }
                PlayerIcon.QUALITY -> {
                    canvas.drawLine(x(0.18f), y(0.72f), x(0.18f), y(0.52f), stroke)
                    canvas.drawLine(x(0.50f), y(0.72f), x(0.50f), y(0.36f), stroke)
                    canvas.drawLine(x(0.82f), y(0.72f), x(0.82f), y(0.22f), stroke)
                }
                PlayerIcon.SOURCES -> {
                    p.moveTo(x(0.50f), y(0.18f)); p.lineTo(x(0.84f), y(0.38f)); p.lineTo(x(0.50f), y(0.58f)); p.lineTo(x(0.16f), y(0.38f)); p.close()
                    canvas.drawPath(p, stroke)
                    val p2 = Path()
                    p2.moveTo(x(0.16f), y(0.60f)); p2.lineTo(x(0.50f), y(0.80f)); p2.lineTo(x(0.84f), y(0.60f))
                    canvas.drawPath(p2, stroke)
                }
                PlayerIcon.AUDIO -> {
                    canvas.drawLine(x(0.22f), y(0.42f), x(0.22f), y(0.58f), stroke)
                    canvas.drawLine(x(0.40f), y(0.26f), x(0.40f), y(0.74f), stroke)
                    canvas.drawLine(x(0.58f), y(0.34f), x(0.58f), y(0.66f), stroke)
                    canvas.drawLine(x(0.78f), y(0.22f), x(0.78f), y(0.78f), stroke)
                }
                PlayerIcon.SUBS -> {
                    canvas.drawRoundRect(RectF(x(0.14f), y(0.22f), x(0.86f), y(0.78f)), s * 0.08f, s * 0.08f, stroke)
                    canvas.drawLine(x(0.28f), y(0.46f), x(0.48f), y(0.46f), stroke)
                    canvas.drawLine(x(0.58f), y(0.46f), x(0.72f), y(0.46f), stroke)
                    canvas.drawLine(x(0.28f), y(0.62f), x(0.72f), y(0.62f), stroke)
                }
                PlayerIcon.NEXT -> {
                    p.moveTo(x(0.22f), y(0.22f)); p.lineTo(x(0.64f), y(0.50f)); p.lineTo(x(0.22f), y(0.78f)); p.close()
                    canvas.drawPath(p, fill)
                    canvas.drawLine(x(0.74f), y(0.24f), x(0.74f), y(0.76f), stroke)
                }
                PlayerIcon.CHECK -> {
                    p.moveTo(x(0.18f), y(0.54f)); p.lineTo(x(0.40f), y(0.76f)); p.lineTo(x(0.82f), y(0.26f))
                    canvas.drawPath(p, stroke)
                }
                PlayerIcon.CHEVRON_RIGHT -> {
                    p.moveTo(x(0.38f), y(0.24f)); p.lineTo(x(0.64f), y(0.50f)); p.lineTo(x(0.38f), y(0.76f))
                    canvas.drawPath(p, stroke)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            stroke.alpha = alpha
            fill.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            stroke.colorFilter = colorFilter
            fill.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
