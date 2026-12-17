package com.leunami.aetherlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Batas area rekam di pinggir frame.
 *
 * Selalu tampil di atas preview, di semua rasio, supaya jelas
 * persis area mana yang benar-benar masuk file rekaman. Area di
 * luar garis rasio tetap terlihat tetapi digelapkan secukupnya,
 * lalu tepi area rekam digambar garis krim keliling dengan sudut
 * aksen merah-oranye berbentuk L di empat pojoknya.
 *
 * Persegi panjang aktif selalu dimuat utuh di ruang aman antara
 * dock atas dan bar bawah (FrameGeometry, rumus yang sama dengan
 * grid dan transform preview): garis rasio dan sudut aksen tidak
 * pernah masuk ke bawah dock atau bar dan tidak terpotong
 * keduanya. Transform preview diskala seragam dan digeser supaya
 * area rekam sensor persis menempati persegi panjang ini, jadi
 * batas ini sama dengan area file hasil, tidak gepeng. Grid
 * digambar sesudah view ini, hanya di dalam garis rasio.
 *
 * Overlay murni: tidak terhubung ke permukaan rekam, garis batas
 * tidak pernah ikut masuk file video, dan tidak mencuri sentuhan
 * dari kontrol. Dock atas dan bar bawah digambar sesudahnya di
 * layout, jadi panel dan menu tidak pernah tertutup batas ini.
 */
class RecordFrameOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Rasio efektif tampil area rekam, lebar dibagi tinggi di layar. */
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

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    /**
     * Penggelap area di luar garis rasio. Sengaja tidak terlalu
     * pekat: preview di luar garis tetap terlihat untuk
     * antisipasi subjek masuk frame, tapi jelas beda dari area
     * yang benar-benar terekam di dalam garis.
     */
    private val scrimPaint = Paint().apply {
        color = Color.argb(115, 0, 0, 0)
        style = Paint.Style.FILL
    }

    /** Garis bayangan gelap di bawah garis krim, terbaca di adegan terang. */
    private val borderShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
        strokeWidth = dp(3.5f)
        style = Paint.Style.STROKE
    }

    /** Garis krim keliling pinggir frame, penanda utama batas rekam. */
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 245, 240, 232)
        strokeWidth = dp(2.2f)
        style = Paint.Style.STROKE
    }

    /** Sudut aksen L merah-oranye di empat pojok area rekam. */
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 90, 60)
        strokeWidth = dp(3.5f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        setShadowLayer(dp(2f), 0f, dp(1f), Color.argb(140, 0, 0, 0))
    }

    init {
        isClickable = false
        isFocusable = false
    }

    /** Area rekam aktif: utuh di ruang aman antara dock dan bar. */
    private fun activeRect(): RectF =
        FrameGeometry.activeRect(width, height, previewAspect, safeTopPx, safeBottomPx)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val r = activeRect()

        // Di luar frame hanya latar hitam, preview tidak tampil
        // di sana lagi sejak preview dibatasi aspek rasio.

        // Garis batas keliling pinggir frame. Digeser masuk setengah
        // lebar garis supaya tidak terpotong tepi ruang aman.
        val inset = borderShadowPaint.strokeWidth / 2f
        val frame = RectF(
            r.left + inset, r.top + inset,
            r.right - inset, r.bottom - inset
        )
        canvas.drawRect(frame, borderShadowPaint)
        canvas.drawRect(frame, borderPaint)

        drawCorners(canvas, r)
    }

    /**
     * Sudut L aksen di empat pojok, sedikit di dalam pinggir frame
     * supaya selalu utuh terlihat di dalam ruang aman.
     */
    private fun drawCorners(canvas: Canvas, r: RectF) {
        val gap = dp(10f)
        val len = min(dp(30f), min(r.width(), r.height()) * 0.18f)
        val x0 = r.left + gap
        val x1 = r.right - gap
        val y0 = r.top + gap
        val y1 = r.bottom - gap
        // Kiri atas
        canvas.drawLine(x0, y0 + len, x0, y0, cornerPaint)
        canvas.drawLine(x0, y0, x0 + len, y0, cornerPaint)
        // Kanan atas
        canvas.drawLine(x1 - len, y0, x1, y0, cornerPaint)
        canvas.drawLine(x1, y0, x1, y0 + len, cornerPaint)
        // Kiri bawah
        canvas.drawLine(x0, y1 - len, x0, y1, cornerPaint)
        canvas.drawLine(x0, y1, x0 + len, y1, cornerPaint)
        // Kanan bawah
        canvas.drawLine(x1 - len, y1, x1, y1, cornerPaint)
        canvas.drawLine(x1, y1 - len, x1, y1, cornerPaint)
    }
}
