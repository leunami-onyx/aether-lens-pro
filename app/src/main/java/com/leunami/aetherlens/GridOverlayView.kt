package com.leunami.aetherlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Grid 3x3 rule of thirds di atas preview.
 *
 * Hanya overlay: view ini tidak terhubung ke permukaan rekam sama
 * sekali, jadi garisnya tidak pernah ikut masuk file video. Garis
 * digambar hanya di dalam garis rasio area rekam, yang selalu utuh
 * di ruang aman antara dock atas dan bar bawah, mengikuti rasio
 * terpilih. Garis tipis krim semi
 * transparan dengan bayangan halus supaya terbaca di adegan terang
 * maupun gelap tanpa mengganggu.
 */
class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var gridEnabled: Boolean = true
        set(value) {
            field = value
            visibility = if (value) VISIBLE else GONE
            invalidate()
        }

    /** Rasio area preview aktif, lebar dibagi tinggi. */
    var previewAspect: Double = 9.0 / 16.0
        set(value) {
            field = value
            invalidate()
        }

    /** Batas atas ruang aman, tepat di bawah dock atas. Diukur MainActivity. */
    var safeTopPx: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    /** Batas bawah ruang aman, tepat di atas bar bawah. Diukur MainActivity. */
    var safeBottomPx: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        strokeWidth = 1f
        style = Paint.Style.STROKE
        setShadowLayer(2f, 0f, 1f, Color.argb(120, 0, 0, 0))
    }

    init {
        visibility = VISIBLE
        // Overlay murni, tidak boleh mencuri sentuhan dari kontrol.
        isClickable = false
        isFocusable = false
    }

    /** Area rekam aktif: rumus yang sama persis dengan garis rasio. */
    private fun activeRect(): RectF =
        FrameGeometry.activeRect(width, height, previewAspect, safeTopPx, safeBottomPx)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!gridEnabled || width == 0 || height == 0) return
        val r = activeRect()
        // Grid dipotong keras ke dalam garis rasio area rekam supaya
        // tidak pernah melebar ke area di luar garis atau ke bawah
        // dock dan bar. Batas frame digambar view terpisah di bawah grid.
        canvas.save()
        canvas.clipRect(r)
        for (i in 1 until 3) {
            val x = r.left + r.width() * i / 3
            val y = r.top + r.height() * i / 3
            canvas.drawLine(x, r.top, x, r.bottom, linePaint)
            canvas.drawLine(r.left, y, r.right, y, linePaint)
        }
        canvas.restore()
    }
}
