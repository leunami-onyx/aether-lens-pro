package com.leunami.aetherlens

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Dock bar from Imanuel's reference: black rounded bar
 * with a semicircular notch scooped out of one edge at
 * the active item, where the raised white circle sits.
 * Bottom dock notch opens upward; top dock is flipped,
 * notch opens downward. Colours stay black and white.
 * notchCenterX < 0 means no active item, plain bar.
 */
class NotchDockDrawable(
    private val density: Float,
    private val flipped: Boolean
) : Drawable() {

    var notchCenterX: Float = -1f
        set(value) {
            field = value
            invalidateSelf()
        }
    var notchRadius: Float = 30f * density
        set(value) {
            field = value
            invalidateSelf()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2000000.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33F5F0E8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val r = 16f * density
        val rect = RectF(
            b.left.toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom.toFloat()
        )
        val path = Path()
        path.addRoundRect(rect, r, r, Path.Direction.CW)
        if (notchCenterX >= 0f) {
            val cy = if (flipped) rect.bottom else rect.top
            val notch = Path()
            notch.addCircle(notchCenterX, cy, notchRadius, Path.Direction.CW)
            path.op(notch, Path.Op.DIFFERENCE)
        }
        canvas.drawPath(path, paint)
        canvas.drawPath(path, borderPaint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
