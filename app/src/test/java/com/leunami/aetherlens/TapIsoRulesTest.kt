package com.leunami.aetherlens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TapIsoRulesTest {

    @Test
    fun isoAutoTapMayFollowTappedArea() {
        assertTrue(TapIsoRules.tapMayMoveIso(
            isoAuto = true, isoLocked = false))
        assertTrue(TapIsoRules.tapExposureAllowed(
            isoAuto = true, isoLocked = false,
            shutterAuto = true, manualSensor = true))
        assertTrue(TapIsoRules.tapExposureAllowed(
            isoAuto = true, isoLocked = false,
            shutterAuto = false, manualSensor = true))
    }

    @Test
    fun isoLockTapNeverChangesIso() {
        // Locked ISO is exact: no tap movement, no AE tap region
        // or precapture that could let the HAL move it, whatever
        // the shutter mode is.
        assertFalse(TapIsoRules.tapMayMoveIso(
            isoAuto = false, isoLocked = true))
        assertFalse(TapIsoRules.tapMayMoveIso(
            isoAuto = true, isoLocked = true))
        assertFalse(TapIsoRules.tapExposureAllowed(
            isoAuto = false, isoLocked = true,
            shutterAuto = true, manualSensor = true))
        assertFalse(TapIsoRules.tapExposureAllowed(
            isoAuto = false, isoLocked = true,
            shutterAuto = false, manualSensor = true))
    }

    @Test
    fun isoManualTapNeverChangesIso() {
        assertFalse(TapIsoRules.tapMayMoveIso(
            isoAuto = false, isoLocked = false))
        assertFalse(TapIsoRules.tapExposureAllowed(
            isoAuto = false, isoLocked = false,
            shutterAuto = true, manualSensor = true))
        assertFalse(TapIsoRules.tapExposureAllowed(
            isoAuto = false, isoLocked = false,
            shutterAuto = false, manualSensor = true))
    }
}
