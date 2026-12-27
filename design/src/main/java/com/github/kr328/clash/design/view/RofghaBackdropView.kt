package com.github.kr328.clash.design.view

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Ambient 60fps backdrop for the Rofgha v2 home screen (Takht-e Jamshid night):
 *  - drifting aurora glow at the top (cyan / violet / gold radial blobs)
 *  - gentle golden shimmer sweep
 *  - delicate gold stepped crenellation borders (top & bottom)
 *  - floating golden stardust particles
 *
 * Everything is drawn directly on the Canvas (nobody allocates bitmaps), so the memory
 * cost stays tiny and the view can never OOM on low-end Android phones.
 */
class RofghaBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density

    /** Automatic day / night palette (v2.1.0). */
    private val isNight: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun themed(colorRes: Int, fallback: Int): Int = try {
        ContextCompat.getColor(context, colorRes)
    } catch (_: Throwable) {
        fallback
    }

    private val auroraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = if (isNight) 150 else 120 }
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = if (isNight) 120 else 90 }
    private val crenelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themed(R.color.rofgha_crenel, if (isNight) 0xBFEFD291.toInt() else 0x66A5844A)
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themed(R.color.rofgha_star, if (isNight) 0xFFEFD291.toInt() else 0x59A5844A)
    }

    private var auroraCyan: RadialGradient? = null
    private var auroraViolet: RadialGradient? = null
    private var auroraGold: RadialGradient? = null
    private var shimmerShader: LinearGradient? = null

    private var viewWidth = 0f
    private var viewHeight = 0f

    private var lastFrameNs = 0L
    private var timeSeconds = 0f

    /** 0 = idle, 1 = connected: gently accelerates particles when traffic flows. */
    var energy: Float = 0f
        set(value) {
            targetEnergy = value.coerceIn(0f, 1f)
        }

    private var targetEnergy = 0f
    private var smoothEnergy = 0f

    private val particleCount = 34
    private val particleX = FloatArray(particleCount)
    private val particleY = FloatArray(particleCount)
    private val particleR = FloatArray(particleCount)
    private val particleVx = FloatArray(particleCount)
    private val particleVy = FloatArray(particleCount)
    private val particleAlpha = FloatArray(particleCount)
    private val particlePhase = FloatArray(particleCount)

    init {
        val random = Random(20261227)
        for (i in 0 until particleCount) {
            particleX[i] = random.nextFloat()
            particleY[i] = random.nextFloat()
            particleR[i] = (0.7f + random.nextFloat() * 1.8f) * density
            particleVx[i] = (random.nextFloat() - 0.5f) * 0.012f
            particleVy[i] = -(0.006f + random.nextFloat() * 0.014f)
            particleAlpha[i] = 0.15f + random.nextFloat() * 0.5f
            particlePhase[i] = random.nextFloat() * 6.28f
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewWidth = w.toFloat()
        viewHeight = h.toFloat()

        if (w <= 0 || h <= 0) return

        try {
            val r1 = w * 0.58f
            auroraCyan = RadialGradient(
                0f, 0f, r1,
                if (isNight) intArrayOf(0x5922F2D1.toInt(), 0x0022F2D1)
                else intArrayOf(0x2E13A39B, 0x0013A39B),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )

            val r2 = w * 0.50f
            auroraViolet = RadialGradient(
                0f, 0f, r2,
                if (isNight) intArrayOf(0x528A5CFF, 0x008A5CFF)
                else intArrayOf(0x1F6A48C7, 0x006A48C7),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )

            val r3 = w * 0.44f
            auroraGold = RadialGradient(
                0f, 0f, r3,
                if (isNight) intArrayOf(0x33F0CF80, 0x00F0CF80)
                else intArrayOf(0x33A87A1E, 0x00A87A1E),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )

            val band = w * 0.55f
            shimmerShader = LinearGradient(
                0f, 0f, band, 0f,
                if (isNight) intArrayOf(0x00F0CF80, 0x47F0CF80, 0x00F0CF80)
                else intArrayOf(0x00B8862B, 0x33B8862B, 0x00B8862B),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        } catch (_: Throwable) {
            // Shader creation failure should never crash the home screen.
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (viewWidth <= 0f || viewHeight <= 0f) return

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
        lastFrameNs = now
        timeSeconds += dt

        smoothEnergy += (targetEnergy - smoothEnergy) * kotlin.math.min(1f, dt * 3.5f + 0.02f)

        try {
            drawAurora(canvas)
            drawShimmer(canvas)
            drawStardust(canvas, dt)
            drawCrenels(canvas)
        } catch (_: Throwable) {
            // Never let a drawing failure crash the home screen.
        }

        if (isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawAurora(canvas: Canvas) {
        val drift = sin(timeSeconds * (2.0 * PI / 9.0)).toFloat() * viewWidth * 0.04f

        auroraCyan?.let { shader ->
            auroraPaint.shader = shader
            canvas.save()
            canvas.translate(viewWidth * 0.25f + drift, viewHeight * 0.10f)
            canvas.drawCircle(0f, 0f, viewWidth * 0.58f, auroraPaint)
            canvas.restore()
        }

        auroraViolet?.let { shader ->
            auroraPaint.shader = shader
            canvas.save()
            canvas.translate(viewWidth * 0.78f - drift, viewHeight * 0.09f)
            canvas.drawCircle(0f, 0f, viewWidth * 0.50f, auroraPaint)
            canvas.restore()
        }

        auroraGold?.let { shader ->
            auroraPaint.shader = shader
            canvas.save()
            canvas.translate(viewWidth * 0.55f + drift * 0.5f, viewHeight * 0.03f)
            canvas.drawCircle(0f, 0f, viewWidth * 0.44f, auroraPaint)
            canvas.restore()
        }

        auroraPaint.shader = null
    }

    private fun drawShimmer(canvas: Canvas) {
        val shader = shimmerShader ?: return
        val shimmerHeight = kotlin.math.min(viewHeight * 0.34f, dp(240f))
        val bandWidth = viewWidth * 0.55f
        val cycle = timeSeconds % 5.5f
        val progress = kotlin.math.min(cycle / 3.1f, 1f) // sweep in ~3.1s, rest for the remainder
        val centerX = if (progress < 0.001f) viewWidth * 1.25f else viewWidth * 1.25f - viewWidth * 1.85f * progress

        shimmerPaint.shader = shader
        canvas.save()
        canvas.rotate(-12f, viewWidth / 2f, shimmerHeight / 2f)
        canvas.translate(centerX - bandWidth / 2f, 0f)
        canvas.drawRect(0f, 0f, bandWidth, shimmerHeight, shimmerPaint)
        canvas.restore()
        shimmerPaint.shader = null
    }

    private fun drawStardust(canvas: Canvas, dt: Float) {
        val speedFactor = 1f + smoothEnergy * 2.6f
        for (i in 0 until particleCount) {
            var x = particleX[i] + particleVx[i] * dt * speedFactor
            var y = particleY[i] + particleVy[i] * dt * speedFactor * 1.4f

            if (y < -0.02f) {
                y = 1.02f
                x = (x * 1.37f + 0.31f) % 1f
            }
            if (x < 0f) x += 1f
            if (x > 1f) x -= 1f

            particleX[i] = x
            particleY[i] = y

            val twinkle = 0.45f + 0.55f * sin(timeSeconds * 1.8f + particlePhase[i])
            val dayScale = if (isNight) 1f else 0.55f
            val alpha = (particleAlpha[i] * twinkle * dayScale * 255f).toInt().coerceIn(0, 255)
            if (alpha <= 2) continue

            starPaint.alpha = alpha
            canvas.drawCircle(x * viewWidth, y * viewHeight, particleR[i], starPaint)
        }
        starPaint.alpha = 255
    }

    private fun drawCrenels(canvas: Canvas) {
        val barWidth = dp(20f)
        val gapWidth = dp(20f)
        val period = barWidth + gapWidth
        val barHeight = dp(8f)

        var x = -dp(10f)
        while (x < viewWidth + period) {
            canvas.drawRect(x, 0f, x + barWidth, barHeight, crenelPaint)
            canvas.drawRect(x, viewHeight - barHeight, x + barWidth, viewHeight, crenelPaint)
            x += period
        }
    }
}
