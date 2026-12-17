package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShutterMathTest {

    @Test
    fun denominatorAlwaysMultipleOfTwo() {
        // Every slider position across the HAL range quantizes
        // to an even denominator: 1/24, 1/48, 1/50, 1/60,
        // 1/100, 1/120, never 1/47 or 1/49.
        val minNs = 100_000L
        val maxNs = 1_000_000_000L
        for (denom in 2..2000) {
            val ns = 1_000_000_000L / denom
            val q = ShutterMath.quantize(ns, minNs, maxNs)
            assertEquals(0, ShutterMath.denominator(q) % 2)
            assertTrue(q in minNs..maxNs)
        }
        assertEquals(48, ShutterMath.denominator(
            ShutterMath.quantize(1_000_000_000L / 47)))
        assertEquals(50, ShutterMath.denominator(
            ShutterMath.quantize(1_000_000_000L / 49)))
        assertEquals(24, ShutterMath.denominator(
            ShutterMath.quantize(1_000_000_000L / 24)))
        assertEquals(120, ShutterMath.denominator(
            ShutterMath.quantize(1_000_000_000L / 119)))
    }

    @Test
    fun displayMatchesRequestExactly() {
        val q = ShutterMath.quantize(20_833_333L)
        assertEquals(48, ShutterMath.denominator(q))
        assertEquals(q, ShutterMath.exposureNsForDenominator(48))
        // Quantizing an already even value is a no-op.
        assertEquals(q, ShutterMath.quantize(q))
    }
}
