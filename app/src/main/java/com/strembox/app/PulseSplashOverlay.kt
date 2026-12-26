package com.strembox.app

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
 * Native Pulse splash driven strictly by RenderThread ViewPropertyAnimator.
 * - Starts on an opaque #000000 bgView with logo visible on frame 0 (no flash).
 * - Avoids full-screen offscreen alpha layers and per-child hardware FBO churn
 *   so cold-start WebView GPU spin-up never stalls or blurs the intro/exit.
 * - Animates each element directly on RenderNodes with zero ObjectAnimator/Keyframe
 *   main-thread evaluation during WebView boot.
 */
class PulseSplashOverlay(
    context: Context,
    private val onFinished: (() -> Unit)? = null,
) : FrameLayout(context) {

    private val handler = Handler(Looper.getMainLooper())
    private val bgView: View
    private val exitContainer: FrameLayout
    private val glowView: GlowView
    private val ringHolder: FrameLayout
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
    private var firstFrameCallback: Choreographer.FrameCallback? = null

    private val minHoldMs = 920L
    private val safetyCapMs = 2400L

    private val dismissCheck = Runnable { maybeExit(false) }
    private val safetyDismiss = Runnable { maybeExit(true) }

    init {
        background = null
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false

        bgView = View(context).apply {
            setBackgroundColor(Color.parseColor("#000000"))
        }
        addView(
            bgView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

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

        // Centered radial crimson glow; scaled directly via RenderNode.
        glowView = GlowView(context).apply {
            alpha = 0f
            scaleX = 0.40f
            scaleY = 0.40f
        }
        exitContainer.addView(
            glowView,
            LayoutParams(dp(280f), dp(280f), Gravity.CENTER),
        )

        // Separate holder drives the single unbroken scale curve while ringView
        // handles alpha flash -> fade independently without any speed kink.
        ringHolder = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            scaleX = 0.24f
            scaleY = 0.24f
        }
        ringView = RingView(context, d * 2.2f).apply {
            alpha = 0f
        }
        ringHolder.addView(
            ringView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        exitContainer.addView(
            ringHolder,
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
        cancelAnimators()
    }

    override fun onDetachedFromWindow() {
        cancel()
        releaseOwnedBitmap()
        super.onDetachedFromWindow()
    }

    private fun cancelAnimators() {
        bgView.animate().cancel()
        exitContainer.animate().cancel()
        glowView.animate().cancel()
        ringHolder.animate().cancel()
        ringView.animate().cancel()
        iconView.animate().cancel()
        wordView.animate().cancel()
        subView.animate().cancel()
    }

    private fun playIntro() {
        if (introStarted || canceled || exiting) return
        introStarted = true
        startedAt = SystemClock.uptimeMillis()

        val smoothEase = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        val softExitEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)

        // Glow rise -> gentle settle on RenderThread.
        glowView.animate()
            .alpha(0.92f)
            .scaleX(1.05f)
            .scaleY(1.05f)
            .setDuration(380L)
            .setInterpolator(softExitEase)
            .withEndAction {
                if (!canceled && !exiting) {
                    glowView.animate()
                        .alpha(0.42f)
                        .scaleX(1.18f)
                        .scaleY(1.18f)
                        .setDuration(640L)
                        .setInterpolator(softExitEase)
                        .start()
                }
            }
            .start()

        // Continuous ring expand (no midpoint kink) + independent alpha flash/fade.
        ringHolder.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setStartDelay(70L)
            .setDuration(780L)
            .setInterpolator(softExitEase)
            .start()

        ringView.animate()
            .alpha(0.84f)
            .setStartDelay(70L)
            .setDuration(95L)
            .withEndAction {
                if (!canceled && !exiting) {
                    ringView.animate()
                        .alpha(0f)
                        .setStartDelay(0L)
                        .setDuration(685L)
                        .setInterpolator(softExitEase)
                        .start()
                }
            }
            .start()

        // Icon pulse pop -> settle (alpha stays 1f throughout).
        iconView.animate()
            .scaleX(1.055f)
            .scaleY(1.055f)
            .setDuration(320L)
            .setInterpolator(smoothEase)
            .withEndAction {
                if (!canceled && !exiting) {
                    iconView.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(240L)
                        .setInterpolator(softExitEase)
                        .start()
                }
            }
            .start()

        // Wordmark & subtitle staggered rise.
        wordView.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(150L)
            .setDuration(460L)
            .setInterpolator(smoothEase)
            .start()

        subView.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(260L)
            .setDuration(420L)
            .setInterpolator(smoothEase)
            .start()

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

        // Cancel pending intro chains so nothing fights the exit fade.
        glowView.animate().cancel()
        ringHolder.animate().cancel()
        ringView.animate().cancel()
        iconView.animate().cancel()
        wordView.animate().cancel()
        subView.animate().cancel()

        // Zero full-screen offscreen FBOs: scale exitContainer without alpha,
        // and fade each leaf view + solid bgView rect directly on RenderThread.
        exitContainer.animate()
            .scaleX(1.07f)
            .scaleY(1.07f)
            .setDuration(280L)
            .setInterpolator(exitEase)
            .start()

        glowView.animate().alpha(0f).setStartDelay(0L).setDuration(220L).setInterpolator(exitEase).start()
        ringView.animate().alpha(0f).setStartDelay(0L).setDuration(180L).setInterpolator(exitEase).start()
        iconView.animate().alpha(0f).setStartDelay(0L).setDuration(220L).setInterpolator(exitEase).start()
        wordView.animate().alpha(0f).setStartDelay(0L).setDuration(200L).setInterpolator(exitEase).start()
        subView.animate().alpha(0f).setStartDelay(0L).setDuration(180L).setInterpolator(exitEase).start()

        bgView.animate()
            .alpha(0f)
            .setDuration(300L)
            .setInterpolator(exitEase)
            .withEndAction { removeAndFinish() }
            .start()
    }

    private fun removeAndFinish() {
        if (canceled) return
        canceled = true
        firstFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        firstFrameCallback = null
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)
        cancelAnimators()
        (parent as? ViewGroup)?.removeView(this)
        releaseOwnedBitmap()
        onFinished?.invoke()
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
