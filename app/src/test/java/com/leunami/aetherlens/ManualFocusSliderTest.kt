package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualFocusSliderTest {

    @Test
    fun sliderProgressMapsToExactRequestDistance() {
        // Quadratic mapping, exact endpoints, monotonic.
        assertEquals(0f, FocusRequestLogic.sliderDistance(0, 10f), 0f)
        assertEquals(2.5f, FocusRequestLogic.sliderDistance(500, 10f), 0.001f)
        assertEquals(10f, FocusRequestLogic.sliderDistance(1000, 10f), 0f)
        var prev = -1f
        for (progress in 0..1000 step 25) {
            val d = FocusRequestLogic.sliderDistance(progress, 10f)
            assertTrue(d > prev || progress == 0)
            prev = d
        }
    }

    @Test
    fun minusPlusStepChangesDistance() {
        val base = FocusRequestLogic.sliderDistance(500, 10f)
        val plus = FocusRequestLogic.sliderDistance(505, 10f)
        val minus = FocusRequestLogic.sliderDistance(495, 10f)
        assertTrue(plus > base)
        assertTrue(minus < base)
    }

    @Test
    fun unknownHalRangeStillDrivesSlider() {
        // HAL reporting no minimum focus must not pin the
        // slider at 0.00 diopters.
        assertTrue(FocusRequestLogic.sliderDistance(500, 0f) > 0f)
        assertEquals(
            FocusRequestLogic.FALLBACK_MAX_DIOPTERS,
            FocusRequestLogic.sliderDistance(1000, 0f), 0f
        )
    }

    @Test
    fun manualDecisionIsAfOffExactAndBeatsTapHold() {
        val slider = FocusRequestLogic.sliderDistance(500, 10f)
        val decision = FocusRequestLogic.manualDecision(
            focusLocked = false,
            sliderDiopters = slider,
            lockedDiopters = 0f,
            reportedMax = 10f
        )
        assertTrue(decision.afOff)
        assertEquals(slider, decision.distanceDiopters!!, 0f)
        assertFalse(decision.includeAfRegion)
        assertFalse(decision.triggerAllowed)
        // Locked manual value wins over the slider position.
        val locked = FocusRequestLogic.manualDecision(
            focusLocked = true,
            sliderDiopters = slider,
            lockedDiopters = 1.25f,
            reportedMax = 10f
        )
        assertEquals(1.25f, locked.distanceDiopters!!, 0f)
        // Clamp only to a known lens range.
        val clamped = FocusRequestLogic.manualDecision(
            focusLocked = false,
            sliderDiopters = 99f,
            lockedDiopters = 0f,
            reportedMax = 8f
        )
        assertEquals(8f, clamped.distanceDiopters!!, 0f)
    }
}
