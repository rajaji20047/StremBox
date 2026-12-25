package com.strembox.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Hardware-accelerated native Pulse opening splash (no shine).
 * Drawn immediately inside MainActivity.onCreate() before WebView
 * finishes booting so there is zero black screen on cold start.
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

    private var startedAt = 0L
    private var started = false
    private var ready = false
    private var exiting = false
    private var canceled = false
    private var introSet: AnimatorSet? = null

    private val minHoldMs = 920L
    private val safetyCapMs = 2500L

    private val dismissCheck = Runnable { maybeExit(false) }
    private val safetyDismiss = Runnable { maybeExit(true) }

    init {
        setBackgroundColor(Color.parseColor("#070708"))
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

        // Icon + glow + ring centered at exact viewport center so
        // handoff from Android 12+ system splash never jumps vertically.
        glowView = GlowView(context).apply {
            alpha = 0f
            scaleX = 0.42f
            scaleY = 0.42f
        }
        exitContainer.addView(
            glowView,
            LayoutParams(dp(280f), dp(280f), Gravity.CENTER),
        )

        ringView = RingView(context, d * 2f).apply {
            alpha = 0f
            scaleX = 0.60f
            scaleY = 0.60f
        }
        exitContainer.addView(
            ringView,
            LayoutParams(dp(100f), dp(100f), Gravity.CENTER),
        )

        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val bmp = try {
                context.assets.open("logo.webp").use { BitmapFactory.decodeStream(it) }
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                setImageBitmap(bmp)
            } else {
                setImageResource(R.drawable.ic_launcher_foreground)
            }
            // Start visible (alpha=1) to avoid any blink after system splash.
            alpha = 1f
            scaleX = 0.90f
            scaleY = 0.90f
        }
        exitContainer.addView(
            iconView,
            LayoutParams(dp(84f), dp(92f), Gravity.CENTER),
        )

        val boldFace = loadFigtree(context, 800f, Typeface.BOLD)
        val medFace = loadFigtree(context, 500f, Typeface.NORMAL)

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
            translationY = dp(10f).toFloat()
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
                // Position cleanly below the centered icon.
                topMargin = dp(86f)
            },
        )
    }

    fun start() {
        if (started || canceled) return
        started = true
        startedAt = SystemClock.uptimeMillis()
        handler.postDelayed(safetyDismiss, safetyCapMs)
        post {
            if (!canceled && !exiting) playIntro()
        }
    }

    fun markReady(immediate: Boolean) {
        if (canceled || exiting) return
        ready = true
        if (immediate) {
            removeAndFinish()
            return
        }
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
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)
        introSet?.cancel()
        introSet = null
        animate().cancel()
        exitContainer.animate().cancel()
    }

    override fun onDetachedFromWindow() {
        cancel()
        super.onDetachedFromWindow()
    }

    private fun playIntro() {
        val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        val hexEase = PathInterpolator(0.16f, 1f, 0.3f, 1f)

        val glowAlpha = ObjectAnimator.ofFloat(glowView, View.ALPHA, 0f, 1f, 0.48f).apply {
            duration = 980L
            interpolator = easeOut
        }
        val glowSX = ObjectAnimator.ofFloat(glowView, View.SCALE_X, 0.42f, 1.06f, 1.22f).apply {
            duration = 980L
            interpolator = easeOut
        }
        val glowSY = ObjectAnimator.ofFloat(glowView, View.SCALE_Y, 0.42f, 1.06f, 1.22f).apply {
            duration = 980L
            interpolator = easeOut
        }

        val ringAlpha = ObjectAnimator.ofFloat(ringView, View.ALPHA, 0.85f, 0f).apply {
            startDelay = 80L
            duration = 740L
            interpolator = easeOut
        }
        val ringSX = ObjectAnimator.ofFloat(ringView, View.SCALE_X, 0.60f, 2.65f).apply {
            startDelay = 80L
            duration = 740L
            interpolator = easeOut
        }
        val ringSY = ObjectAnimator.ofFloat(ringView, View.SCALE_Y, 0.60f, 2.65f).apply {
            startDelay = 80L
            duration = 740L
            interpolator = easeOut
        }

        val iconSX = ObjectAnimator.ofFloat(iconView, View.SCALE_X, 0.90f, 1.07f, 1f).apply {
            duration = 500L
            interpolator = hexEase
        }
        val iconSY = ObjectAnimator.ofFloat(iconView, View.SCALE_Y, 0.90f, 1.07f, 1f).apply {
            duration = 500L
            interpolator = hexEase
        }

        val wordAlpha = ObjectAnimator.ofFloat(wordView, View.ALPHA, 0f, 1f).apply {
            startDelay = 180L
            duration = 440L
            interpolator = easeOut
        }
        val wordY = ObjectAnimator.ofFloat(wordView, View.TRANSLATION_Y, wordView.translationY, 0f).apply {
            startDelay = 180L
            duration = 440L
            interpolator = easeOut
        }
        val wordSX = ObjectAnimator.ofFloat(wordView, View.SCALE_X, 0.96f, 1f).apply {
            startDelay = 180L
            duration = 440L
            interpolator = easeOut
        }
        val wordSY = ObjectAnimator.ofFloat(wordView, View.SCALE_Y, 0.96f, 1f).apply {
            startDelay = 180L
            duration = 440L
            interpolator = easeOut
        }

        val subAlpha = ObjectAnimator.ofFloat(subView, View.ALPHA, 0f, 1f).apply {
            startDelay = 300L
            duration = 400L
            interpolator = easeOut
        }
        val subY = ObjectAnimator.ofFloat(subView, View.TRANSLATION_Y, subView.translationY, 0f).apply {
            startDelay = 300L
            duration = 400L
            interpolator = easeOut
        }
        val subSX = ObjectAnimator.ofFloat(subView, View.SCALE_X, 0.94f, 1f).apply {
            startDelay = 300L
            duration = 400L
            interpolator = easeOut
        }
        val subSY = ObjectAnimator.ofFloat(subView, View.SCALE_Y, 0.94f, 1f).apply {
            startDelay = 300L
            duration = 400L
            interpolator = easeOut
        }

        introSet = AnimatorSet().apply {
            playTogether(
                glowAlpha, glowSX, glowSY,
                ringAlpha, ringSX, ringSY,
                iconSX, iconSY,
                wordAlpha, wordY, wordSX, wordSY,
                subAlpha, subY, subSX, subSY,
            )
            start()
        }
    }

    private fun maybeExit(force: Boolean) {
        if (canceled || exiting) return
        if (!force && !ready) return
        exiting = true
        isClickable = false
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)

        val exitEase = PathInterpolator(0.32f, 0.72f, 0f, 1f)
        exitContainer.animate()
            .scaleX(1.14f)
            .scaleY(1.14f)
            .alpha(0f)
            .setDuration(320L)
            .setInterpolator(exitEase)
            .start()

        animate()
            .alpha(0f)
            .setDuration(340L)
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
        handler.removeCallbacks(dismissCheck)
        handler.removeCallbacks(safetyDismiss)
        introSet?.cancel()
        introSet = null
        (parent as? ViewGroup)?.removeView(this)
        onFinished?.invoke()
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
