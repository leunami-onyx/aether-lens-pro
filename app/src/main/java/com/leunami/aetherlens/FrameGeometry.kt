package com.leunami.aetherlens

import android.graphics.RectF
import kotlin.math.min

/**
 * Satu-satunya rumus persegi panjang area rekam aktif.
 *
 * Garis rasio, sudut aksen, grid 3x3, dan transform preview semuanya
 * memakai hasil fungsi ini, jadi none tiga rumus yang bisa
 * meleset satu sama lain. Frame aktif selalu dimuat utuh di ruang
 * aman antara dock atas dan bar bawah: tidak masuk ke bawah dock
 * atau bar, dan tidak terpotong keduanya. Preview boleh tetap
 * tampil di belakangnya, area di luar garis digelapkan overlay.
 *
 * safeTopPx dan safeBottomPx diukur MainActivity dari posisi dock
 * yang sebenarnya sesudah layout, bukan angka tetap, jadi notch,
 * inset sistem, dan tinggi bar yang berubah tetap dihormati.
 * Nilai yang belum terukur (safeBottomPx <= safeTopPx) berarti
 * pakai seluruh tinggi view, hanya untuk frame pertama sebelum
 * layout selesai.
 */
object FrameGeometry {

    /**
     * Muat rasio [aspect] (lebar dibagi tinggi tampil) di tengah
     * ruang aman selebar [width] dan setinggi safeBottom-safeTop.
     * Hasilnya selalu utuh di dalam ruang aman itu.
     */
    fun activeRect(
        width: Int,
        height: Int,
        aspect: Double,
        safeTopPx: Float,
        safeBottomPx: Float
    ): RectF {
        if (width <= 0 || height <= 0 || aspect <= 0.0) return RectF()
        val top = if (safeBottomPx > safeTopPx) {
            safeTopPx.coerceIn(0f, height.toFloat())
        } else {
            0f
        }
        val bottom = if (safeBottomPx > safeTopPx) {
            safeBottomPx.coerceIn(top, height.toFloat())
        } else {
            height.toFloat()
        }
        val safeWidth = width.toFloat()
        val safeHeight = (bottom - top).coerceAtLeast(1f)
        // Skala terbesar yang masih memuat rasio utuh di ruang aman.
        val frameWidth = min(safeWidth, (safeHeight * aspect).toFloat())
        val frameHeight = (frameWidth / aspect).toFloat()
        val left = (width - frameWidth) / 2f
        val frameTop = top + (safeHeight - frameHeight) / 2f
        return RectF(left, frameTop, left + frameWidth, frameTop + frameHeight)
    }
}
