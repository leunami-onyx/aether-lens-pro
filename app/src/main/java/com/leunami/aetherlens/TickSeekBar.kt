package com.leunami.aetherlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatSeekBar

/**
 * Ruler-style slider from Imanuel's reference: a rounded
 * track container filled with tick marks (minor ticks
 * short and dim, every fifth tick longer and brighter),
 * and a tall needle thumb with a dot at each end marking
 * the value. Reference is black on white; this adapts it
 * to the Lens black skin, cream ticks and needle.
 * Touch behaviour is stock SeekBar, follows the finger.
 */
class TickSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.seekBarStyle
) : AppCompatSeekBar(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val containerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x14F5F0E8.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33F5F0E8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val minorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59F5F0E8.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val majorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3F5F0E8.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF5F0E8.toInt()
        strokeCap = Paint.Cap.ROUND
    }

    init {
        progressDrawable = null
        thumb = null
        splitTrack = false
        // Touch range must match the drawn tick range.
        val side = (13f * density).toInt()
        setPadding(side, 0, side, 0)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 6f * density
        val rect = RectF(pad / 2, 2f * density, w - pad / 2, h - 2f * density)
        val radius = 10f * density
        canvas.drawRoundRect(rect, radius, radius, containerPaint)
        canvas.drawRoundRect(rect, radius, radius, borderPaint)

        val left = rect.left + 10f * density
        val right = rect.right - 10f * density
        val cy = h / 2f
        val ticks = 41
        minorPaint.strokeWidth = 1.6f * density
        majorPaint.strokeWidth = 2f * density
        for (i in 0 until ticks) {
            val x = left + (right - left) * i / (ticks - 1)
            val major = i % 5 == 0
            val half = if (major) 9f * density else 6f * density
            canvas.drawLine(
                x, cy - half, x, cy + half,
                if (major) majorPaint else minorPaint
            )
        }

        val frac = if (max > 0) progress.toFloat() / max else 0f
        val tx = left + (right - left) * frac
        needlePaint.strokeWidth = 2.6f * density
        val needleHalf = 13f * density
        canvas.drawLine(tx, cy - needleHalf, tx, cy + needleHalf, needlePaint)
        canvas.drawCircle(tx, cy - needleHalf, 2.6f * density, needlePaint)
        canvas.drawCircle(tx, cy + needleHalf, 2.6f * density, needlePaint)
    }
}
