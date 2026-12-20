package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Test

class EvMathTest {
    @Test fun zeroEvKeepsManualIso() {
        assertEquals(400, EvMath.effectiveIso(400, 0f, 50, 3200))
    }

    @Test fun plusOneEvDoublesIso() {
        assertEquals(800, EvMath.effectiveIso(400, 1f, 50, 3200))
    }

    @Test fun minusOneEvHalvesIso() {
        assertEquals(200, EvMath.effectiveIso(400, -1f, 50, 3200))
    }

    @Test fun clampsAtSensorLimits() {
        assertEquals(3200, EvMath.effectiveIso(1600, 2f, 50, 3200))
        assertEquals(50, EvMath.effectiveIso(100, -2f, 50, 3200))
    }
}
