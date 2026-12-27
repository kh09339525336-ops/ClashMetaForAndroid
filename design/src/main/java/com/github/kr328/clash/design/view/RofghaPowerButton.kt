package com.github.kr328.clash.design.view

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R
import kotlin.math.PI
import kotlin.math.min

/**
 * Rofgha v2 animated Orb (60fps native Canvas):
 *  - 3 breathing ripples
 *  - rotating cyan / violet / gold arcs
 *  - frosted power core with glowing power glyph
 *  - tactile spring press animation
 */
class RofghaPowerButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        OFF,
        CONNECTING,
        VERIFYING,
        CONNECTED,
    }

    private val density = context.resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density

    /** Automatic day / night palette (v2.1.0): the orb core is frosted ivory in day mode. */
    private val isNight: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun color(resId: Int, fallback: Int): Int = try {
        ContextCompat.getColor(context, resId)
    } catch (_: Throwable) {
        fallback
    }

    private val colorCyan = color(R.color.rofgha_cyan, 0xFF2EE6E1.toInt())
    private val colorCyanBright = color(R.color.rofgha_cyan_bright, 0xFF34F5D2.toInt())
    private val colorViolet = color(R.color.rofgha_violet, 0xFF8A5CFF.toInt())
    private val colorGold = color(R.color.rofgha_gold, 0xFFEFD291.toInt())
    private val colorAmber = color(R.color.rofgha_amber, 0xFFF5C451.toInt())
    private val colorGlyph = color(R.color.rofgha_status_text, 0xFFF3E8CE.toInt())
    private val colorWhite = 0xFFFFFFFF.toInt()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val glyphRect = RectF()

    private var centerX = 0f
    private var centerY = 0f
    private var maxRadius = 0f

    private var haloConnected: RadialGradient? = null
    private var haloAmber: RadialGradient? = null
    private var haloOff: RadialGradient? = null
    private var discNormal: RadialGradient? = null
    private var discConnected: RadialGradient? = null

    var mode: Mode = Mode.OFF
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    // Animation state
    private var lastFrameNs = 0L
    private var timeSeconds = 0f
    private var energy = 0f
    private var spinSpeed = 0.35f
    private var arcAngle = 0f

    // Press animation
    private var pressScale = 1f
    private var pressAnimator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = dp(216f).toInt()
        val width = resolveSize(defaultSize, widthMeasureSpec)
        val height = resolveSize(defaultSize, heightMeasureSpec)
        val size = min(width, height)
        setMeasuredDimension(size, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)

        centerX = w / 2f
        centerY = h / 2f
        maxRadius = min(w, h) / 2f - dp(4f)

        if (maxRadius <= dp(8f)) return

        try {
            haloConnected = RadialGradient(
                centerX, centerY, maxRadius * 1.04f,
                intArrayOf(withAlpha(colorCyan, if (isNight) 0x5A else 0x40), withAlpha(colorCyan, 0x00)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            haloAmber = RadialGradient(
                centerX, centerY, maxRadius * 1.02f,
                intArrayOf(withAlpha(colorAmber, if (isNight) 0x40 else 0x30), withAlpha(colorAmber, 0x00)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            haloOff = RadialGradient(
                centerX, centerY, maxRadius,
                intArrayOf(if (isNight) 0x22EFD291 else 0x1FA5844A, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )

            val coreR = maxRadius * 0.28f
            discNormal = if (isNight) {
                RadialGradient(
                    centerX - coreR * 0.30f, centerY - coreR * 0.36f, coreR * 1.65f,
                    intArrayOf(0x33FFFFFF, 0xE6080F1C.toInt(), 0xFF050912.toInt()),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                RadialGradient(
                    centerX - coreR * 0.30f, centerY - coreR * 0.36f, coreR * 1.65f,
                    intArrayOf(0xF2FFFFFF.toInt(), 0xF2FBF4E6.toInt(), 0xD9E3D2B0.toInt()),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            discConnected = if (isNight) {
                RadialGradient(
                    centerX - coreR * 0.30f, centerY - coreR * 0.36f, coreR * 1.65f,
                    intArrayOf(0x552EE6E1, 0xE607101C.toInt(), 0xFF050912.toInt()),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                RadialGradient(
                    centerX - coreR * 0.30f, centerY - coreR * 0.36f, coreR * 1.65f,
                    intArrayOf(0xCCE6FFFB.toInt(), 0xF2F0FAF4.toInt(), 0xD9CBE6DA.toInt()),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        } catch (_: Throwable) {
            // ignore shader failure; the draw path falls back to flat colors
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animatePress(0.91f, spring = false)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePress(1f, spring = true)
        }
        return super.onTouchEvent(event)
    }

    private fun animatePress(target: Float, spring: Boolean) {
        try {
            pressAnimator?.cancel()
            pressAnimator = ValueAnimator.ofFloat(pressScale, target).apply {
                duration = if (spring) 270L else 120L
                interpolator = if (spring) OvershootInterpolator(2.4f) else DecelerateInterpolator()
                addUpdateListener {
                    pressScale = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } catch (_: Throwable) {
            pressScale = target
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pressAnimator?.cancel()
        pressAnimator = null
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (maxRadius <= dp(8f)) return

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
        lastFrameNs = now
        timeSeconds += dt

        val connected = mode == Mode.CONNECTED
        val active = mode != Mode.OFF

        // Smooth spring-like approaches (frame-rate independent enough for 60fps)
        val targetEnergy = when (mode) {
            Mode.CONNECTED -> 1f
            Mode.VERIFYING -> 0.35f
            Mode.CONNECTING -> 0.55f
            Mode.OFF -> 0.05f
        }
        val targetSpin = when (mode) {
            Mode.CONNECTING -> 4.5f
            Mode.VERIFYING -> 3.3f
            Mode.CONNECTED -> 1.35f
            Mode.OFF -> 0.35f
        }
        val approach = min(1f, dt * 5f + 0.02f)
        energy += (targetEnergy - energy) * approach
        spinSpeed += (targetSpin - spinSpeed) * approach
        arcAngle = (arcAngle + spinSpeed * dt) % (2.0 * PI).toFloat()

        try {
            canvas.save()
            canvas.scale(pressScale, pressScale, centerX, centerY)

            drawHalo(canvas, connected, active)
            drawRipples(canvas, connected, active)
            drawArcs(canvas, connected)
            drawCore(canvas, connected, active)

            canvas.restore()
        } catch (_: Throwable) {
            // Never let a drawing failure crash the home screen.
        }

        if (isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawHalo(canvas: Canvas, connected: Boolean, active: Boolean) {
        val shader = when {
            connected -> haloConnected
            active -> haloAmber
            else -> haloOff
        } ?: return
        haloPaint.shader = shader
        canvas.drawCircle(centerX, centerY, maxRadius * 1.04f, haloPaint)
        haloPaint.shader = null
    }

    private fun drawRipples(canvas: Canvas, connected: Boolean, active: Boolean) {
        if (!active) return

        val rate = if (connected) 0.42f else 0.85f
        val rippleColor = if (connected) colorCyan else colorAmber
        val baseAlpha = if (connected) 0.42f else 0.30f

        strokePaint.shader = null
        strokePaint.strokeWidth = dp(2.2f)
        for (i in 0 until 3) {
            val progress = ((timeSeconds * rate + i / 3f) % 1f)
            val radius = maxRadius * (0.48f + progress * 0.44f)
            if (radius > maxRadius * 0.98f) continue

            strokePaint.color = rippleColor
            strokePaint.alpha = (((1f - progress) * baseAlpha) * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(centerX, centerY, radius, strokePaint)
        }
        strokePaint.alpha = 255
    }

    private fun drawArcs(canvas: Canvas, connected: Boolean) {
        val arcRadius = maxRadius * 0.634f
        val fineRadius = maxRadius * 0.73f

        // subtle guide ring
        strokePaint.shader = null
        strokePaint.color = color(R.color.rofgha_orb_guide, if (isNight) 0x1FFFFFFF else 0x33241C10)
        strokePaint.strokeWidth = dp(1f)
        canvas.drawCircle(centerX, centerY, arcRadius, strokePaint)

        val alpha = if (connected) 235 else if (mode == Mode.OFF) (if (isNight) 72 else 110) else 200
        val baseDeg = Math.toDegrees(arcAngle.toDouble()).toFloat()

        drawGlowArc(canvas, arcRadius, baseDeg, 2.2f * RAD_TO_DEG, colorCyan, maxRadius * 0.045f, alpha)
        drawGlowArc(canvas, arcRadius, baseDeg + 2.4f * RAD_TO_DEG, 2.0f * RAD_TO_DEG, colorViolet, maxRadius * 0.045f, alpha)
        drawGlowArc(canvas, arcRadius, baseDeg + 4.7f * RAD_TO_DEG, 1.2f * RAD_TO_DEG, colorGold, maxRadius * 0.032f, alpha)

        val backStart = (-arcAngle * 1.6f) * RAD_TO_DEG
        drawGlowArc(canvas, fineRadius, backStart, 1.1f * RAD_TO_DEG, colorGold, maxRadius * 0.012f, if (connected) 200 else 130)
    }

    private fun drawGlowArc(
        canvas: Canvas,
        radius: Float,
        startDeg: Float,
        sweepDeg: Float,
        color: Int,
        strokeWidth: Float,
        alpha: Int
    ) {
        arcPaint.shader = null
        arcPaint.strokeWidth = strokeWidth

        // soft outer glow (no BlurMaskFilter: cheap & works on every GPU)
        arcPaint.color = color
        arcPaint.alpha = (alpha * 0.22f).toInt().coerceIn(0, 255)
        arcPaint.strokeWidth = strokeWidth * 3.2f
        canvas.drawArc(centerX - radius, centerY - radius, centerX + radius, centerY + radius, startDeg, sweepDeg, false, arcPaint)

        // crisp arc
        arcPaint.color = color
        arcPaint.alpha = alpha
        arcPaint.strokeWidth = strokeWidth
        canvas.drawArc(centerX - radius, centerY - radius, centerX + radius, centerY + radius, startDeg, sweepDeg, false, arcPaint)
        arcPaint.alpha = 255
    }

    private fun drawCore(canvas: Canvas, connected: Boolean, active: Boolean) {
        val coreRadius = maxRadius * 0.28f

        // frosted disc
        discPaint.shader = if (connected) discConnected else discNormal
        canvas.drawCircle(centerX, centerY, coreRadius, discPaint)
        discPaint.shader = null

        // rim
        strokePaint.shader = null
        strokePaint.strokeWidth = dp(1.4f)
        strokePaint.color = when {
            connected -> withAlpha(colorCyan, 0xB0)
            active -> withAlpha(colorAmber, 0xB0)
            else -> color(R.color.rofgha_orb_rim_off, 0x40FFFFFF)
        }
        canvas.drawCircle(centerX, centerY, coreRadius, strokePaint)

        // power glyph
        val glyphR = coreRadius * 0.48f
        val glyphStroke = coreRadius * 0.115f
        val glyphColor = when {
            connected -> if (isNight) colorWhite else colorCyan
            active -> colorAmber
            else -> colorGlyph
        }

        glyphPaint.color = glyphColor
        glyphRect.set(centerX - glyphR, centerY - glyphR, centerX + glyphR, centerY + glyphR)

        if (connected) {
            glyphPaint.strokeWidth = glyphStroke * 2.6f
            glyphPaint.alpha = 48
            glyphPaint.color = colorCyanBright
            canvas.drawArc(glyphRect, -60f, 300f, false, glyphPaint)
            canvas.drawLine(centerX, centerY - glyphR * 1.22f, centerX, centerY - glyphR * 0.14f, glyphPaint)
            glyphPaint.alpha = 255
            glyphPaint.color = glyphColor
        }

        glyphPaint.strokeWidth = glyphStroke
        canvas.drawArc(glyphRect, -60f, 300f, false, glyphPaint)
        canvas.drawLine(centerX, centerY - glyphR * 1.22f, centerX, centerY - glyphR * 0.14f, glyphPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
    }

    companion object {
        private val RAD_TO_DEG = (180.0 / PI).toFloat()
    }
}
