package com.leunami.aetherlens

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * EV saat ISO dan shutter dua-duanya manual/lock.
 *
 * AE mati di kombinasi itu, jadi kompensasi AE HAL tidak
 * punya variabel bebas. EV diterapkan sebagai offset gain
 * ISO: ISO efektif = ISO manual x 2^EV, shutter tidak
 * disentuh supaya motion blur tetap seperti dipilih user.
 * Hasil di-clamp ke rentang ISO sensor; di batas rentang
 * EV berhenti berpengaruh, itu batas hardware jujur.
 */
object EvMath {
    fun effectiveIso(baseIso: Int, ev: Float, isoMin: Int, isoMax: Int): Int {
        if (ev == 0f) return baseIso.coerceIn(isoMin, isoMax)
        val scaled = baseIso * 2.0.pow(ev.toDouble())
        return scaled.roundToInt().coerceIn(isoMin, isoMax)
    }
}
