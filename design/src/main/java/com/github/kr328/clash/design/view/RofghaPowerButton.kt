package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.github.kr328.clash.design.R

/**
 * Achaemenid style power button: concentric antique-gold, turquoise and lapis rings
 * with a crisp power glyph drawn directly on canvas (no bitmap assets needed).
 */
class RofghaPowerButton @JvmOverloads constructor(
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

    private val colorGold = color(R.color.rofgha_gold, 0xFFB78B3E.toInt())
    private val colorGoldLight = color(R.color.rofgha_gold_light, 0xFFF0D491.toInt())
    private val colorGoldMid = color(R.color.rofgha_gold_mid, 0x99B78B3E.toInt())
    private val colorTurquoise = color(R.color.rofgha_turquoise, 0xFF1F8F94.toInt())
    private val colorLapis = color(R.color.rofgha_lapis, 0xFF27408B.toInt())
    private val colorDiscInner = color(R.color.rofgha_disc_inner, 0xFFFFFDF6.toInt())
    private val colorDiscOuter = color(R.color.rofgha_disc_outer, 0xFFF3E6C9.toInt())
    private val colorGlowCenter = color(R.color.rofgha_glow_center, 0x33E7C983)
    private val colorGlowEdge = color(R.color.rofgha_glow_edge, 0x00E7C983)
    private val colorGlyph = color(R.color.rofgha_glyph, 0xFF1C2940.toInt())
    private val colorDotOn = color(R.color.rofgha_dot_on, 0xFF1F9E8F.toInt())
    private val colorPressed = color(R.color.rofgha_pressed, 0x1F8C6B2E)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val glyphOval = RectF()

    var connected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var connecting: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = dp(216f).toInt()
        val width = resolveSize(defaultSize, widthMeasureSpec)
        val height = resolveSize(defaultSize, heightMeasureSpec)
        val size = minOf(width, height)
        setMeasuredDimension(size, size)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f - dp(5f)
        if (maxR <= dp(8f)) return

        try {
            // Soft halo behind the button
            if (connected) {
                fillPaint.shader = RadialGradient(
                    cx, cy, maxR * 1.08f,
                    intArrayOf(withAlpha(colorDotOn, 0x55), withAlpha(colorDotOn, 0x00)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                fillPaint.shader = RadialGradient(
                    cx, cy, maxR,
                    intArrayOf(colorGlowCenter, colorGlowEdge),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(cx, cy, maxR, fillPaint)
            fillPaint.shader = null

            // Outer antique-gold ring (swept gradient)
            strokePaint.shader = SweepGradient(
                cx, cy,
                intArrayOf(colorGold, colorGoldLight, colorGold, colorGoldLight, colorGold),
                null
            )
            strokePaint.strokeWidth = dp(4f)
            canvas.drawCircle(cx, cy, maxR - dp(2f), strokePaint)
            strokePaint.shader = null

            // Thin inner gold ring
            strokePaint.color = colorGoldMid
            strokePaint.strokeWidth = dp(1f)
            canvas.drawCircle(cx, cy, maxR * 0.88f, strokePaint)

            // Turquoise ring
            strokePaint.color = if (connecting) colorGoldLight else colorTurquoise
            strokePaint.strokeWidth = dp(2.5f)
            canvas.drawCircle(cx, cy, maxR * 0.78f, strokePaint)

            // Lapis-rimmed central disc
            fillPaint.shader = RadialGradient(
                cx, cy, maxR * 0.68f,
                intArrayOf(colorDiscInner, colorDiscOuter),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, maxR * 0.68f, fillPaint)
            fillPaint.shader = null

            strokePaint.color = colorLapis
            strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(cx, cy, maxR * 0.68f, strokePaint)

            // Power glyph
            val r = maxR * 0.34f
            glyphPaint.color = colorGlyph
            glyphPaint.strokeWidth = dp(6.5f)
            glyphOval.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(glyphOval, -60f, 300f, false, glyphPaint)
            canvas.drawLine(cx, cy - r * 1.18f, cx, cy - r * 0.12f, glyphPaint)

            // Pressed feedback
            if (isPressed) {
                fillPaint.color = colorPressed
                canvas.drawCircle(cx, cy, maxR * 0.68f, fillPaint)
            }
        } catch (_: Throwable) {
            // Never let a drawing failure crash the home screen.
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
    }
}
