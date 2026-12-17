package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionFocus126Test {
    @Test fun settleWaitsForStableDistance() {
        assertFalse(FocusSettleLogic.settled(listOf(2f, 1f, 0.5f)))
        // Lens still traveling in the tail: not settled.
        assertFalse(FocusSettleLogic.settled(listOf(1f, 0.52f, 0.51f, 0.50f)))
        assertTrue(FocusSettleLogic.settled(listOf(0.52f, 0.51f, 0.50f, 0.50f)))
        assertEquals(0.515f, FocusSettleLogic.finalDistance(
            listOf(2f, 0.52f, 0.51f, 0.50f))!!, 0.001f)
        assertEquals(TapFocusState.SETTLING,
            TapFocusLogic.onCaptureResult(TapFocusState.SCANNING, true, false))
        assertTrue(TapFocusLogic.refreshBlocked(
            TapFocusState.SETTLING, true))
    }
    @Test fun sliderMappingMonotonicEndsAndFarFiner() {
        assertEquals(0f, FocusSliderLogic.diopters(0, 10f), 0f)
        assertEquals(10f, FocusSliderLogic.diopters(1000, 10f), 0f)
        var prev = -1f
        for (p in 0..1000 step 50) {
            val d = FocusSliderLogic.diopters(p, 10f)
            assertTrue(d > prev); prev = d
            assertEquals(p, FocusSliderLogic.progress(d, 10f))
        }
        // Separuh slider = 2,5 dioptri (40cm), bukan 5 (20cm).
        assertEquals(2.5f, FocusSliderLogic.diopters(500, 10f), 0.001f)
    }
    @Test fun zoomTransitionMonotonicNoOvershoot() {
        var prev = 1f
        for (i in 0..100) {
            val z = ZoomMath.interpolateZoom(1f, 2f, i / 100f)
            assertTrue(z >= prev - 0.0001f); assertTrue(z <= 2f); prev = z
        }
        assertEquals(1f, ZoomMath.interpolateZoom(1f, 2f, 0f), 0.0001f)
        assertEquals(2f, ZoomMath.interpolateZoom(1f, 2f, 1f), 0.0001f)
    }
    @Test fun regionCenterMatchesTap() {
        // Center region = titik tap: half size simetris.
        val half = TapFocusLogic.regionHalfSize(4096, 4096, 0.08f)
        assertEquals(328, half)
    }
}
