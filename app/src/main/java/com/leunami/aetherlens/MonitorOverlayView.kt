package com.leunami.aetherlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/**
 * Overlay monitoring profesional, hanya preview, tidak pernah masuk
 * file: zebra clipping, focus peaking, false color, dan penanda tap
 * fokus/exposure. Bitmap mask dibuat MonitorAnalyzer dari sampel
 * preview kecil beresolusi terbatas, lalu digambar persis di dalam
 * garis rasio area rekam. Di luar garis none mask sama sekali.
 *
 * Analisisnya dari preview Camera2 biasa
 * sesudah koreksi warna dan tonemap, jadi zebra dan false color
 * membaca level tampil, bukan level sensor mentah. README jujur
 * soal itu.
 */
class MonitorOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Aspek tampil area rekam, lebar dibagi tinggi portrait. */
    var previewAspect: Double = 9.0 / 16.0
    var safeTopPx: Float = 0f
    var safeBottomPx: Float = 0f

    /** Mask hasil analisis, diganti dari thread analisis. */
    @Volatile var maskBitmap: Bitmap? = null
        set(value) {
            val old = field
            field = value
            if (old != null && old !== value && !old.isRecycled) old.recycle()
            postInvalidate()
        }

    /** Titik tap ternormalisasi di dalam frame, -1 berarti none. */
    @Volatile var tapFocusU: Float = -1f
    @Volatile var tapFocusV: Float = -1f
    @Volatile var tapExposureU: Float = -1f
    @Volatile var tapExposureV: Float = -1f

    private val bitmapPaint = Paint().apply {
        isFilterBitmap = true
        isAntiAlias = false
    }
    private val focusPaint = Paint().apply {
        color = Color.rgb(245, 240, 232)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        isAntiAlias = true
    }
    private val exposurePaint = Paint().apply {
        color = Color.rgb(255, 176, 32)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        isAntiAlias = true
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = FrameGeometry.activeRect(
            width, height, previewAspect, safeTopPx, safeBottomPx
        )
        if (frame.width() <= 0f || frame.height() <= 0f) return
        maskBitmap?.let { bmp ->
            if (!bmp.isRecycled) canvas.drawBitmap(bmp, null, frame, bitmapPaint)
        }
        drawMarker(canvas, frame, tapFocusU, tapFocusV, focusPaint, square = true)
        drawMarker(canvas, frame, tapExposureU, tapExposureV, exposurePaint, square = false)
    }

    private fun drawMarker(
        canvas: Canvas,
        frame: RectF,
        u: Float,
        v: Float,
        paint: Paint,
        square: Boolean
    ) {
        if (u < 0f || v < 0f) return
        val cx = frame.left + u.coerceIn(0f, 1f) * frame.width()
        val cy = frame.top + v.coerceIn(0f, 1f) * frame.height()
        val r = 26f * resources.displayMetrics.density
        if (square) {
            canvas.drawRect(cx - r, cy - r, cx + r, cy + r, paint)
            canvas.drawLine(cx - r, cy, cx - r * 0.45f, cy, paint)
            canvas.drawLine(cx + r * 0.45f, cy, cx + r, cy, paint)
        } else {
            canvas.drawCircle(cx, cy, r * 0.82f, paint)
            canvas.drawLine(cx, cy - r, cx, cy - r * 0.45f, paint)
            canvas.drawLine(cx, cy + r * 0.45f, cx, cy + r, paint)
        }
    }

    override fun onDetachedFromWindow() {
        maskBitmap?.let { if (!it.isRecycled) it.recycle() }
        maskBitmap = null
        super.onDetachedFromWindow()
    }
}

/**
 * Histogram luminance kecil di sudut frame. Bins dari sampel preview
 * yang sama dengan overlay lain, skala log supaya bayangan tetap
 * terbaca. Hanya preview, tidak terekam.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile var bins: IntArray? = null
        set(value) {
            field = value
            postInvalidate()
        }

    private val bgPaint = Paint().apply {
        color = Color.argb(150, 10, 10, 10)
        style = Paint.Style.FILL
    }
    private val barPaint = Paint().apply {
        color = Color.argb(235, 245, 240, 232)
        style = Paint.Style.FILL
    }
    private val clipPaint = Paint().apply {
        color = Color.argb(255, 255, 92, 56)
        style = Paint.Style.FILL
    }
    private val edgePaint = Paint().apply {
        color = Color.argb(120, 245, 240, 232)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRoundRect(0f, 0f, w, h, 10f, 10f, bgPaint)
        val data = bins ?: return
        if (data.isEmpty()) return
        val maxBin = max(1, data.maxOrNull() ?: 1)
        val logMax = ln(1.0 + maxBin)
        val barWidth = w / data.size
        for (i in data.indices) {
            val fraction = (ln(1.0 + data[i]) / logMax).toFloat()
            val barHeight = fraction * (h - 6f)
            val paint = if (i >= data.size - 2) clipPaint else barPaint
            canvas.drawRect(
                i * barWidth + 0.5f,
                h - 3f - barHeight,
                (i + 1) * barWidth - 0.5f,
                h - 3f,
                paint
            )
        }
        canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, 10f, 10f, edgePaint)
    }
}

/**
 * Analisis sampel preview kecil untuk monitoring. Semua fungsi murni
 * dari piksel ARGB, tanpa akses kamera, jadi tidak menyentuh sesi,
 * LOG, atau rekaman. Resolusi dan frekuensi dibatasi pemanggil.
 */
object MonitorAnalyzer {

    const val HISTOGRAM_BINS = 64
    /** Ambang zebra: kanal mana pun hampir clip di level tampil.
        Luminance saja melewatkan lampu berwarna yang satu kanalnya
        sudah clip tapi luminance-nya belum tinggi, itu yang terasa
        kurang akurat di tes perangkat. */
    const val ZEBRA_THRESHOLD = 250
    /** Ambang tepi Sobel ternormalisasi untuk focus peaking. */
    const val PEAKING_THRESHOLD = 42

    fun luminance(pixel: Int): Int {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (r * 54 + g * 182 + b * 19) shr 8
    }

    /**
     * Real shadow/highlight clip percentages for the two
     * numbers over the histogram, from the same preview
     * sample as the bins. Left: luminance at or below 2
     * (crushed black). Right: any channel at or above the
     * zebra threshold (clipping). In 1.3.2 both labels were
     * static "0.0%" layout text that nothing ever updated.
     * Pure shifts, no android.graphics.Color, so the rule
     * is unit-testable on the JVM.
     */
    fun clipPercents(pixels: IntArray): Pair<Double, Double> {
        if (pixels.isEmpty()) return 0.0 to 0.0
        var shadow = 0
        var highlight = 0
        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val lum = (r * 54 + g * 182 + b * 19) shr 8
            if (lum <= 2) shadow++
            if (maxOf(r, g, b) >= ZEBRA_THRESHOLD) highlight++
        }
        return shadow * 100.0 / pixels.size to
            highlight * 100.0 / pixels.size
    }

    fun histogram(pixels: IntArray): IntArray {
        val bins = IntArray(HISTOGRAM_BINS)
        for (pixel in pixels) {
            val bin = (luminance(pixel) * HISTOGRAM_BINS / 256)
                .coerceIn(0, HISTOGRAM_BINS - 1)
            bins[bin]++
        }
        return bins
    }

    /**
     * Warna false color per band luminance, konvensi monitoring
     * umum: ungu untuk hitam pekat, biru bayangan, hijau tengah,
     * merah muda kulit terang, kuning hampir clipping, merah
     * clipping. Semi transparan supaya subjek tetap terbaca.
     */
    fun falseColor(lum: Int): Int = when {
        lum < 8 -> Color.argb(190, 92, 0, 140)
        lum < 32 -> Color.argb(170, 0, 64, 255)
        lum < 72 -> Color.argb(150, 0, 150, 255)
        lum < 118 -> Color.argb(140, 0, 200, 90)
        lum < 165 -> Color.argb(140, 120, 210, 60)
        lum < 205 -> Color.argb(150, 255, 170, 170)
        lum < 235 -> Color.argb(170, 255, 220, 0)
        lum < 250 -> Color.argb(190, 255, 110, 0)
        else -> Color.argb(210, 255, 0, 0)
    }

    /**
     * Bangun bitmap mask dari sampel. Urutan gambar: false color
     * sebagai dasar, zebra garis diagonal di atasnya, peaking tepi
     * paling atas. Null bila none overlay yang aktif.
     */
    fun buildMask(
        pixels: IntArray,
        width: Int,
        height: Int,
        zebra: Boolean,
        peaking: Boolean,
        falseColorEnabled: Boolean
    ): Bitmap? {
        if (!zebra && !peaking && !falseColorEnabled) return null
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val count = width * height
        val lum = IntArray(count)
        val out = IntArray(count)
        // LUT false color sekali, bukan when per piksel.
        val falseLut = if (falseColorEnabled) {
            IntArray(256) { falseColor(it) }
        } else {
            null
        }
        for (i in 0 until count) {
            val pixel = pixels[i]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val l = (r * 54 + g * 182 + b * 19) shr 8
            lum[i] = l
            var color = Color.TRANSPARENT
            if (falseLut != null) color = falseLut[l]
            if (zebra && maxOf(r, g, b) >= ZEBRA_THRESHOLD) {
                val x = i % width
                val y = i / width
                if (((x + y) % 8) < 4) {
                    color = Color.argb(225, 255, 64, 48)
                }
            }
            out[i] = color
        }
        if (peaking) {
            for (y in 1 until height - 1) {
                val row = y * width
                for (x in 1 until width - 1) {
                    val i = row + x
                    val gx = -lum[i - width - 1] - 2 * lum[i - 1] -
                        lum[i + width - 1] + lum[i - width + 1] +
                        2 * lum[i + 1] + lum[i + width + 1]
                    val gy = -lum[i - width - 1] - 2 * lum[i - width] -
                        lum[i - width + 1] + lum[i + width - 1] +
                        2 * lum[i + width] + lum[i + width + 1]
                    if ((abs(gx) + abs(gy)) / 8 >= PEAKING_THRESHOLD) {
                        out[i] = Color.argb(235, 255, 92, 56)
                    }
                }
            }
        }
        return Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888)
    }
}
