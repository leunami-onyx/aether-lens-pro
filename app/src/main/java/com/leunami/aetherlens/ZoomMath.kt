package com.leunami.aetherlens

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Matematika zoom: crop digital lensa utama 1x/2x/3x/5x.
 * Zoom bukan pindah lensa: crop region tengah sensor dibagi
 * faktor zoom, aspek rasio tetap persis, tidak stretch.
 * 3x/5x adalah crop digital, result lebih soft dari 1x,
 * bukan zoom optik.
 */
object ZoomMath {
    val LEVELS = floatArrayOf(1f, 2f, 3f, 5f)

    /** Zoom tersimpan dari versi lama di bawah 1x dimigrasi ke 1x. */
    fun clampZoom(zoom: Float): Float = zoom.coerceIn(1f, 5f)

    /**
     * Ukuran crop sesudah zoom dari ukuran crop rasio 1x.
     * Genap (chroma 2x2), minimal 2, tidak melebihi crop 1x.
     */
    fun zoomedCropSize(
        baseWidth: Int,
        baseHeight: Int,
        zoom: Float
    ): Pair<Int, Int> {
        val z = clampZoom(zoom).coerceAtLeast(1f).toDouble()
        val w = ((baseWidth / z).roundToInt() / 2 * 2)
            .coerceIn(2, baseWidth)
        val h = ((baseHeight / z).roundToInt() / 2 * 2)
            .coerceIn(2, baseHeight)
        return w to h
    }

    /** Origin crop tengah, genap, di dalam active array. */
    fun centeredOrigin(
        activeLeft: Int,
        activeTop: Int,
        activeWidth: Int,
        activeHeight: Int,
        cropWidth: Int,
        cropHeight: Int
    ): Pair<Int, Int> {
        val left = activeLeft +
            ((activeWidth - cropWidth) / 2 / 2 * 2)
                .coerceIn(0, (activeWidth - cropWidth).coerceAtLeast(0))
        val top = activeTop +
            ((activeHeight - cropHeight) / 2 / 2 * 2)
                .coerceIn(0, (activeHeight - cropHeight).coerceAtLeast(0))
        return left to top
    }

    /** Smootherstep: turunan nol di kedua ujung, monoton. */
    fun easeInOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * x * (x * (x * 6f - 15f) + 10f)
    }

    /**
     * Interpolasi zoom di domain log supaya kecepatan visual
     * terasa rata seperti iPhone: antar level 1x/2x/3x/5x sama
     * halusnya, monoton ke target, tidak overshoot.
     */
    fun interpolateZoom(from: Float, to: Float, t: Float): Float {
        val e = easeInOut(t).toDouble()
        // Domain log 1x sampai 5x, satu kurva halus.
        val a = ln(clampZoom(from).toDouble())
        val b = ln(clampZoom(to).toDouble())
        return exp(a + (b - a) * e).toFloat()
    }

    /**
     * Langkah FOV relatif antar frame ramp zoom ratio
     * (1.0): rasio zoom frame ini terhadap frame
     * sebelumnya. Ramp zoom di 30fps tidak boleh
     * ada langkah di atas sekitar 3 persen, kalau ada itu
     * lompat yang terlihat user di video 1.0.
     */
    fun maxFrameFovStep(from: Float, to: Float, frames: Int): Float {
        var prev = interpolateZoom(from, to, 0f)
        var worst = 1f
        for (i in 1..frames) {
            val z = interpolateZoom(from, to, i.toFloat() / frames)
            val step = if (z >= prev) z / prev else prev / z
            if (step > worst) worst = step
            prev = z
        }
        return worst
    }
}
