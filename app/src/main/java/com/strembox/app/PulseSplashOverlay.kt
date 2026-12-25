package com.strembox.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.fonts.FontVariationAxis
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Optimized hardware-accelerated native Pulse splash (no shine).
 * - Renders immediately inside MainActivity.onCreate() before WebView boots.
 * - Starts animation timing on the first real Choreographer frame after layout
 *   so WebView creation never eats or drops the opening frames.
 * - Scales RingView down from full 265dp size for razor-sharp edges at 120Hz.
 * - Uses small per-child hardware layers (never a full-screen offscreen layer)
 *   and caches Figtree Typeface instances across launches.
 * - Releases decoded logo bitmap cleanly on exit.
 */
class PulseSplashOverlay(
    context: Context,
    private val onFinished: (() -> Unit)? = null,
) : FrameLayout(context) {

    private val handler = Handler(Looper.getMainLooper())
    private val exitContainer: FrameLayout
    private val glowView: GlowView
    private val ringView: RingView
    private val iconView: ImageView
    private val wordView: TextView
    private val subView: TextView

    private var ownedLogoBitmap: Bitmap? = null
    private var startedAt = 0L
    private var started = false
    private var introStarted = false
    private var ready = false
    private var exiting = false
    private var canceled = false
    private var introSet: AnimatorSet? = null
    private var firstFrameCallback: Choreographer.FrameCallback? = null

    private val minHoldMs = 880L
    private val safetyCapMs = 2400L

    private val dismissCheck = Runnable { maybeExit(false) }
    private val safetyDismiss = Runnable { maybeExit(true) }

    init {
        setBackgroundColor(Color.parseColor("#000000"))
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false

        val d = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        exitContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        addView(
            exitContainer,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Centered radial crimson glow; scaled from 0.40 -> 1.18.
        glowView = GlowView(context).apply {
            alpha = 0f
            scaleX = 0.40f
            scaleY = 0.40f
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        exitContainer.addView(
            glowView,
            LayoutParams(dp(280f), dp(280f), Gravity.CENTER),
        )

        // Full 265dp ring scaled DOWN (0.24 -> 1.0) so stroke stays razor-sharp
        // instead of stretching blurry as it expands.
        ringView = RingView(context, d * 2.2f).apply {
            alpha = 0f
            scaleX = 0.24f
            scaleY = 0.24f
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        exitContainer.addView(
            ringView,
            LayoutParams(dp(265f), dp(265f), Gravity.CENTER),
        )

        val iconW = dp(84f)
        val iconH = dp(92f)
        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val bmp = decodeScaledLogo(context, iconW, iconH)
            if (bmp != null) {
                ownedLogoBitmap = bmp
                setImageBitmap(bmp)
            } else {
                setImageResource(R.drawable.ic_launcher_foreground)
            }
            // Start visible (alpha=1) to prevent any blink after system splash.
            alpha = 1f
            scaleX = 0.88f
            scaleY = 0.88f
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        exitContainer.addView(
            iconView,
            LayoutParams(iconW, iconH, Gravity.CENTER),
        )

        val (boldFace, medFace) = getCachedTypefaces(context)

        val brandText = SpannableString("STREMBOX").apply {
            setSpan(
                ForegroundColorSpan(Color.parseColor("#F5F5F7")),
                0,
                5,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                ForegroundColorSpan(Color.parseColor("#FF192B")),
                5,
                8,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

        wordView = TextView(context).apply {
            text = brandText
            typeface = boldFace
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            alpha = 0f
            translationY = dp(9f).toFloat()
            scaleX = 0.96f
            scaleY = 0.96f
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        subView = TextView(context).apply {
            text = "STREAMING HUB"
            typeface = medFace
            setTextColor(Color.argb(148, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.24f
            gravity = Gravity.CENTER
            includeFontPadding = false
            alpha = 0f
            translationY = dp(6f).toFloat()
            scaleX = 0.94f
            scaleY = 0.94f
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        val textStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                wordView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                subView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8f) },
            )
        }

        exitContainer.addView(
            textStack,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                topMargin = dp(86f)
            },
        )
    }

    fun start() {
        if (started || canceled) return
        started = true
        handler.postDelayed(safetyDismiss, safetyCapMs)
        // Wait for layout + one Choreographer frame so WebView creation on
        // the main thread never steals or drops the opening frames.
        postOnAnimation {
            if (canceled || exiting) return@postOnAnimation
            val cb = Choreographer.FrameCallback {
                firstFrameCallback = null
                if (!canceled && !exiting) playIntro()
            }
            firstFrameCallback = cb
            Choreographer.getInstance().postFrameCallback(cb)
        }
    }

    fun markReady(immediate: Boolean) {
        if (canceled || exiting) return
        ready = true
        if (immediate) {
            removeAndFinish()
            return
        }
        if (!introStarted) return
        val elapsed = SystemClock.uptimeMillis() - startedAt
        val wait = minHoldMs - elapsed
        if (wait <= 0L) {
            maybeExit(false)
        } else {
            handler.removeCallbacks(dismissCheck)
            handler.postDelayed(dismissCheck, wait)
        }
    }

    fun cancel() {
        canceled = true
        firstFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        firstFrameCallback = null
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)
        introSet?.cancel()
        introSet = null
        animate().cancel()
        exitContainer.animate().cancel()
        releaseLayers()
    }

    override fun onDetachedFromWindow() {
        cancel()
        releaseOwnedBitmap()
        super.onDetachedFromWindow()
    }

    private fun playIntro() {
        if (introStarted || canceled || exiting) return
        introStarted = true
        startedAt = SystemClock.uptimeMillis()

        val smoothEase = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        val softExitEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)

        val glowAlpha = ObjectAnimator.ofPropertyValuesHolder(
            glowView,
            PropertyValuesHolder.ofKeyframe(
                View.ALPHA,
                Keyframe.ofFloat(0f, 0f),
                Keyframe.ofFloat(0.36f, 0.92f),
                Keyframe.ofFloat(1f, 0.42f),
            ),
        ).apply {
            duration = 1040L
            interpolator = softExitEase
        }
        val glowScale = ObjectAnimator.ofPropertyValuesHolder(
            glowView,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.40f, 1.05f, 1.18f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.40f, 1.05f, 1.18f),
        ).apply {
            duration = 1040L
            interpolator = softExitEase
        }

        val ringAlpha = ObjectAnimator.ofPropertyValuesHolder(
            ringView,
            PropertyValuesHolder.ofKeyframe(
                View.ALPHA,
                Keyframe.ofFloat(0f, 0f),
                Keyframe.ofFloat(0.12f, 0.82f),
                Keyframe.ofFloat(1f, 0f),
            ),
        ).apply {
            startDelay = 70L
            duration = 780L
            interpolator = softExitEase
        }
        val ringScale = ObjectAnimator.ofPropertyValuesHolder(
            ringView,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.24f, 1.0f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.24f, 1.0f),
        ).apply {
            startDelay = 70L
            duration = 780L
            interpolator = softExitEase
        }

        val iconScale = ObjectAnimator.ofPropertyValuesHolder(
            iconView,
            PropertyValuesHolder.ofKeyframe(
                View.SCALE_X,
                Keyframe.ofFloat(0f, 0.88f),
                Keyframe.ofFloat(0.58f, 1.055f),
                Keyframe.ofFloat(1f, 1f),
            ),
            PropertyValuesHolder.ofKeyframe(
                View.SCALE_Y,
                Keyframe.ofFloat(0f, 0.88f),
                Keyframe.ofFloat(0.58f, 1.055f),
                Keyframe.ofFloat(1f, 1f),
            ),
        ).apply {
            duration = 560L
            interpolator = smoothEase
        }

        val wordAnim = ObjectAnimator.ofPropertyValuesHolder(
            wordView,
            PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, wordView.translationY, 0f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.96f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.96f, 1f),
        ).apply {
            startDelay = 160L
            duration = 460L
            interpolator = smoothEase
        }

        val subAnim = ObjectAnimator.ofPropertyValuesHolder(
            subView,
            PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, subView.translationY, 0f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1f),
        ).apply {
            startDelay = 270L
            duration = 420L
            interpolator = smoothEase
        }

        introSet = AnimatorSet().apply {
            playTogether(glowAlpha, glowScale, ringAlpha, ringScale, iconScale, wordAnim, subAnim)
            start()
        }

        // If JS already reported ready while WebView booted, schedule exit
        // from this real first animated frame instead of dropping the intro.
        if (ready) {
            handler.removeCallbacks(dismissCheck)
            handler.postDelayed(dismissCheck, minHoldMs)
        }
    }

    private fun maybeExit(force: Boolean) {
        if (canceled || exiting) return
        if (!force && !ready) return
        exiting = true
        isClickable = false
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)

        val exitEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        exitContainer.animate()
            .scaleX(1.09f)
            .scaleY(1.09f)
            .alpha(0f)
            .setDuration(320L)
            .setInterpolator(exitEase)
            .start()

        animate()
            .alpha(0f)
            .setDuration(360L)
            .setInterpolator(exitEase)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeAndFinish()
                }
            })
            .start()
    }

    private fun removeAndFinish() {
        if (canceled) return
        canceled = true
        firstFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        firstFrameCallback = null
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)
        introSet?.cancel()
        introSet = null
        releaseLayers()
        (parent as? ViewGroup)?.removeView(this)
        releaseOwnedBitmap()
        onFinished?.invoke()
    }

    private fun releaseLayers() {
        glowView.setLayerType(View.LAYER_TYPE_NONE, null)
        ringView.setLayerType(View.LAYER_TYPE_NONE, null)
        iconView.setLayerType(View.LAYER_TYPE_NONE, null)
        wordView.setLayerType(View.LAYER_TYPE_NONE, null)
        subView.setLayerType(View.LAYER_TYPE_NONE, null)
    }

    private fun releaseOwnedBitmap() {
        iconView.setImageDrawable(null)
        ownedLogoBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        ownedLogoBitmap = null
    }

    private fun decodeScaledLogo(context: Context, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.assets.open("logo.webp").use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0 && reqW > 0 && reqH > 0) {
                while ((bounds.outWidth / (sample * 2)) >= reqW &&
                    (bounds.outHeight / (sample * 2)) >= reqH
                ) {
                    sample *= 2
                }
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.assets.open("logo.webp").use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        @Volatile private var cachedBold: Typeface? = null
        @Volatile private var cachedMed: Typeface? = null

        private fun getCachedTypefaces(context: Context): Pair<Typeface, Typeface> {
            val b = cachedBold
            val m = cachedMed
            if (b != null && m != null) return b to m
            val bold = loadFigtree(context, 800f, Typeface.BOLD)
            val med = loadFigtree(context, 500f, Typeface.NORMAL)
            cachedBold = bold
            cachedMed = med
            return bold to med
        }

        private fun loadFigtree(context: Context, weight: Float, fallbackStyle: Int): Typeface {
            return try {
                Typeface.Builder(context.assets, "fonts/Figtree.ttf")
                    .setFontVariationSettings(arrayOf(FontVariationAxis("wght", weight)))
                    .build() ?: Typeface.defaultFromStyle(fallbackStyle)
            } catch (_: Throwable) {
                try {
                    Typeface.create(
                        Typeface.createFromAsset(context.assets, "fonts/Figtree.ttf"),
                        fallbackStyle,
                    )
                } catch (_: Throwable) {
                    Typeface.defaultFromStyle(fallbackStyle)
                }
            }
        }
    }

    private class GlowView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val r = minOf(w, h) / 2f
            if (r > 0f) {
                paint.shader = RadialGradient(
                    w / 2f,
                    h / 2f,
                    r,
                    intArrayOf(
                        Color.argb(102, 255, 25, 43),
                        Color.argb(26, 255, 25, 43),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.44f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f, paint)
        }
    }

    private class RingView(context: Context, strokePx: Float) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = Color.argb(192, 255, 25, 43)
        }

        override fun onDraw(canvas: Canvas) {
            val r = (minOf(width, height) - paint.strokeWidth) / 2f
            if (r > 0f) {
                canvas.drawCircle(width / 2f, height / 2f, r, paint)
            }
        }
    }
}
