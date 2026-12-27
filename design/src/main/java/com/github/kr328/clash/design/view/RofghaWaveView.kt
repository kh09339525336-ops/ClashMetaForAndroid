package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin

/**
 * Silky fluid 60fps dual waveform for live Clash traffic.
 * Two waves: download (cyan) and upload (gold/violet), amplitude follows real bytes/s.
 *
 * Idle / disconnected: no bright flat bar — only a thin, faint dimmed baseline.
 * Connected with real traffic: smoothly ramps into the glowing dual-wave curve.
 */
class RofghaWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    private fun dp(value: Float): Float = value * density

    private fun color(resId: Int, fallback: Int): Int = try {
        ContextCompat.getColor(context, resId)
    } catch (_: Throwable) {
        fallback
    }

    private val colorCyan = color(R.color.rofgha_cyan, 0xFF2EE6E1.toInt())
    private val colorGoldWave = color(R.color.rofgha_wave_gold, 0xFFD8B872.toInt())

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = color(R.color.rofgha_grid, 0x0FFFFFFF)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val strokePath = Path()
    private val fillPath = Path()

    private var viewWidth = 0f
    private var viewHeight = 0f

    private var fillGradientDown: LinearGradient? = null
    private var fillGradientUp: LinearGradient? = null

    private var lastFrameNs = 0L
    private var timeSeconds = 0f

    private var connected = false
    private var downloadBps = 0L
    private var uploadBps = 0L

    private var ampDown = 0f
    private var ampUp = 0f
    private var energy = 0f

    fun setTraffic(downBps: Long, upBps: Long) {
        downloadBps = downBps.coerceAtLeast(0L)
        uploadBps = upBps.coerceAtLeast(0L)
    }

    fun setConnected(value: Boolean) {
        connected = value
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewWidth = w.toFloat()
        viewHeight = h.toFloat()

        if (w <= 0 || h <= 0) return

        try {
            fillGradientDown = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(withAlpha(colorCyan, 0x66), withAlpha(colorCyan, 0x00)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            fillGradientUp = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(withAlpha(colorGoldWave, 0x44), withAlpha(colorGoldWave, 0x00)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        } catch (_: Throwable) {
            // ignore
        }
    }

    /** 0 = idle (no glow at all), 1 = full glowing wave. */
    private fun targetEnergy(): Float {
        if (!connected) return 0f
        val total = downloadBps + uploadBps
        if (total <= 0L) return 0.06f
        val kbps = total / 1024f
        val normalized = (ln(1f + kbps) / ln(1f + 8192f)).coerceIn(0f, 1f)
        return 0.30f + 0.70f * normalized
    }

    private fun targetAmplitude(bps: Long): Float {
        if (!connected) return 0f
        if (bps <= 0L) return 0.10f
        val kbps = bps / 1024f
        val normalized = (ln(1f + kbps) / ln(1f + 8192f)).coerceIn(0f, 1f)
        return 0.16f + 0.84f * normalized
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (viewWidth <= 0f || viewHeight <= 0f) return

        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
        lastFrameNs = now
        timeSeconds += dt

        val approach = min(1f, dt * 2.4f + 0.02f)
        ampDown += (targetAmplitude(downloadBps) - ampDown) * approach
        ampUp += (targetAmplitude(uploadBps) - ampUp) * approach
        energy += (targetEnergy() - energy) * approach

        try {
            // faint grid lines
            canvas.drawLine(0f, viewHeight * 0.33f, viewWidth, viewHeight * 0.33f, gridPaint)
            canvas.drawLine(0f, viewHeight * 0.66f, viewWidth, viewHeight * 0.66f, gridPaint)

            if (energy < 0.05f || !connected) {
                // Idle / disconnected: a subtle, dim baseline instead of a bright flat bar.
                val y = viewHeight * 0.82f
                baselinePaint.color = colorCyan
                baselinePaint.alpha = 40
                baselinePaint.strokeWidth = dp(1f)
                canvas.drawLine(dp(3f), y, viewWidth - dp(3f), y, baselinePaint)
            } else {
                val glow = energy.coerceIn(0f, 1f)
                val widthScale = 0.55f + 0.45f * glow
                val fillAlpha = (255f * glow).toInt().coerceIn(0, 255)
                val strokeAlpha = (235f * glow).toInt().coerceIn(0, 255)

                // violet/gold (upload) wave behind
                drawWave(
                    canvas, colorGoldWave, fillGradientUp,
                    phase = 1.4f, freq = 5.2f, ampScale = 0.55f, amp = ampUp,
                    stroke = dp(3.2f) * widthScale, fillAlpha = (fillAlpha * 0.72f).toInt(), strokeAlpha = (strokeAlpha * 0.82f).toInt()
                )
                // cyan (download) wave in front
                drawWave(
                    canvas, colorCyan, fillGradientDown,
                    phase = 0f, freq = 6.4f, ampScale = 1.05f, amp = ampDown,
                    stroke = dp(3.6f) * widthScale, fillAlpha = fillAlpha, strokeAlpha = strokeAlpha
                )
            }
        } catch (_: Throwable) {
            // Never crash the home screen
        }

        if (isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawWave(
        canvas: Canvas,
        color: Int,
        gradient: LinearGradient?,
        phase: Float,
        freq: Float,
        ampScale: Float,
        amp: Float,
        stroke: Float,
        fillAlpha: Int,
        strokeAlpha: Int
    ) {
        val w = viewWidth
        val h = viewHeight
        val step = dp(4f).coerceAtLeast(2f)
        val baseY = h * 0.84f
        val maxAmp = h * 0.28f * ampScale * amp

        strokePath.reset()

        var x = 0f
        var first = true
        while (x <= w) {
            val nx = x / w
            val env = 0.25f + 0.75f * sin((nx * PI).toFloat())
            val t = timeSeconds
            val v = (
                sin(nx * freq - t * 3.2f + phase) * 0.45f +
                    sin(nx * freq * 1.8f - t * 4.7f + phase * 1.4f) * 0.30f +
                    cos(nx * freq * 0.6f + t * 1.9f) * 0.25f + 1.0f
                )
            val y = baseY - v * maxAmp * env

            if (first) {
                strokePath.moveTo(x, y)
                first = false
            } else {
                strokePath.lineTo(x, y)
            }
            x += step
        }

        // fill under the wave
        if (fillAlpha > 0) {
            fillPath.set(strokePath)
            fillPath.lineTo(w, h)
            fillPath.lineTo(0f, h)
            fillPath.close()

            fillPaint.shader = gradient
            fillPaint.alpha = fillAlpha
            canvas.drawPath(fillPath, fillPaint)
            fillPaint.shader = null
        }

        strokePaint.color = color
        strokePaint.strokeWidth = stroke
        strokePaint.alpha = strokeAlpha
        canvas.drawPath(strokePath, strokePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
    }
}
