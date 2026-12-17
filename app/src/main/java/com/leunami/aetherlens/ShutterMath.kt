package com.leunami.aetherlens

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Shutter speed quantization: the denominator is always a
 * multiple of 2 (1/24, 1/48, 1/50, 1/60, 1/100, 1/120), never
 * 1/47 or 1/49. Every path that sets exposure time goes
 * through here: slider, minus/plus, Auto stopping on the last
 * value, Lock, stored settings from older versions, and the
 * capture request itself as the final guard. The displayed
 * denominator and the requested exposure are the same value.
 */
object ShutterMath {

    /** Even denominator nearest to [exposureNs], at least 2. */
    fun evenDenominator(exposureNs: Long): Int {
        if (exposureNs <= 0L) return 48
        val denom = (1_000_000_000.0 / exposureNs).roundToInt()
        return ((denom + 1) / 2 * 2).coerceAtLeast(2)
    }

    /** Exposure ns for an even denominator, rounded exact. */
    fun exposureNsForDenominator(denominator: Int): Long {
        val even = ((denominator + 1) / 2 * 2).coerceAtLeast(2)
        return (1_000_000_000.0 / even).roundToLong()
    }

    /**
     * Quantize to the nearest even denominator inside the HAL
     * exposure range. Denominator bounds come from the range,
     * so the result is both in range and even.
     */
    fun quantize(exposureNs: Long, minNs: Long, maxNs: Long): Long {
        val lo = minOf(minNs, maxNs).coerceAtLeast(1L)
        val hi = maxOf(minNs, maxNs).coerceAtLeast(lo)
        // Smallest denominator = longest exposure, and vice versa.
        var denomMin = ceil(1_000_000_000.0 / hi).toInt()
        var denomMax = floor(1_000_000_000.0 / lo).toInt()
        if (denomMin % 2 != 0) denomMin += 1
        if (denomMax % 2 != 0) denomMax -= 1
        denomMin = denomMin.coerceAtLeast(2)
        if (denomMax < denomMin) denomMax = denomMin
        val denom = evenDenominator(exposureNs)
            .coerceIn(denomMin, denomMax)
        return exposureNsForDenominator(denom)
    }

    /** Quantize without a HAL range, for stored settings. */
    fun quantize(exposureNs: Long): Long =
        exposureNsForDenominator(evenDenominator(exposureNs))

    /** Display denominator, always even, matches the request. */
    fun denominator(exposureNs: Long): Int =
        evenDenominator(exposureNs)
}
