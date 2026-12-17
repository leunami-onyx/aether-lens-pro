package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kunci jarak fokus keras.
 * Fokus sesudah tap lock wajib benar-benar diam di preview
 * dan recording, tanpa micro-hunting dan tanpa retrigger
 * dari gerak, cahaya, zoom, atau record.
 */
class FocusLockTest {

    @Test
    fun lockedDistanceConstantAcross100RequestUpdates() {
        // Simulasi 100 pembangunan ulang request sesudah lock:
        // refresh ISO Auto, animasi zoom, slider, stabilizer,
        // torch, LOG, rasio, sesi rekam baru, precapture.
        // Semua lewat keputusan yang sama, jarak exact sama,
        // AF selalu OFF, nol region AF, nol trigger.
        val locked = FocusLockLogic.resolveLockedDistance(
            resultDiopters = 1.37f,
            scanDiopters = 1.40f,
            lastKnownDiopters = 0.8f,
            sliderFallbackDiopters = 0.5f,
            maxDiopters = 10f
        )
        assertEquals(1.37f, locked, 0f)
        var triggers = 0
        repeat(100) { i ->
            val state = if (i % 2 == 0) {
                TapFocusState.LOCKED
            } else {
                TapFocusState.FAILED
            }
            val d = FocusLockLogic.decide(
                state, locked,
                sliderFallbackDiopters = 0.5f,
                maxDiopters = 10f
            )
            assertTrue("update $i AF tidak OFF", d.afOff)
            assertEquals(
                "update $i jarak berubah",
                locked, d.distanceDiopters!!, 0f
            )
            assertFalse(d.includeAfRegion)
            if (d.triggerAllowed) triggers++
            // Sesi baru dan CaptureResult apa pun tidak melepas.
            assertEquals(state, TapFocusLogic.onSessionChanged(state))
            assertEquals(
                state,
                TapFocusLogic.onCaptureResult(state, true, true)
            )
            assertFalse(
                TapFocusLogic.shouldTrigger(state, armed = false, true)
            )
        }
        assertEquals(0, triggers)
    }

    @Test
    fun lockDistanceAlwaysExactNumberNeverNull() {
        // Frame terminal tanpa jarak: pakai jarak scan.
        assertEquals(
            2.1f,
            FocusLockLogic.resolveLockedDistance(
                null, 2.1f, 0.9f, 0.5f, 10f
            ),
            0f
        )
        // Scan pun tanpa jarak: jarak terakhir sebelum scan.
        assertEquals(
            0.9f,
            FocusLockLogic.resolveLockedDistance(
                null, null, 0.9f, 0.5f, 10f
            ),
            0f
        )
        // Tidak ada jarak sama sekali: fallback slider manual,
        // tetap angka pasti, tidak pernah AF OFF tanpa jarak.
        assertEquals(
            0.5f,
            FocusLockLogic.resolveLockedDistance(
                null, null, null, 0.5f, 10f
            ),
            0f
        )
        val d = FocusLockLogic.decide(
            TapFocusState.FAILED, lockedDiopters = null,
            sliderFallbackDiopters = 0.5f, maxDiopters = 10f
        )
        assertTrue(d.afOff)
        assertNotNull(d.distanceDiopters)
        assertEquals(0.5f, d.distanceDiopters!!, 0f)
        // Clamp ke batas lensa.
        assertEquals(
            10f,
            FocusLockLogic.resolveLockedDistance(
                99f, null, null, 0f, 10f
            ),
            0f
        )
    }

    @Test
    fun scanWindowIsOnlyAfAutoWindow() {
        for (state in listOf(
            TapFocusState.SCANNING, TapFocusState.SETTLING
        )) {
            val d = FocusLockLogic.decide(state, 1f, 0.5f, 10f)
            assertFalse(d.afOff)
            assertNull(d.distanceDiopters)
            assertTrue(d.includeAfRegion)
        }
        // Trigger hanya dari IDLE armed oleh tap user.
        assertTrue(
            FocusLockLogic.decide(
                TapFocusState.IDLE, null, 0f, 10f, armed = true
            ).triggerAllowed
        )
        // IDLE unarmed (Reset/restore/session restart): AF OFF
        // manual hold, never autofocus.
        val idle = FocusLockLogic.decide(
            TapFocusState.IDLE, null, 0.5f, 10f, armed = false
        )
        assertTrue(idle.afOff)
        assertEquals(0.5f, idle.distanceDiopters!!, 0f)
        assertFalse(idle.includeAfRegion)
        assertFalse(idle.triggerAllowed)
        assertFalse(
            FocusLockLogic.decide(
                TapFocusState.SCANNING, null, 0f, 10f
            ).triggerAllowed
        )
    }

    @Test
    fun driftGuardThreshold() {
        assertFalse(FocusLockLogic.drifted(1.37f, 1.40f))
        assertTrue(FocusLockLogic.drifted(1.37f, 1.80f))
        assertTrue(FocusLockLogic.drifted(0.2f, 0.45f))
        assertFalse(FocusLockLogic.drifted(0f, 0.02f))
    }

    @Test
    fun resetNeverCreatesAutofocusState() {
        // Model has exactly MANUAL and TAP, no AUTO value.
        assertEquals(
            listOf(FocusControl.MANUAL, FocusControl.TAP),
            FocusControl.values().toList()
        )
        for (start in FocusControl.values()) {
            val s = LensSettings(
                focusControl = start, focusLocked = true,
                focusDiopters = 0.2f, lockedFocusDiopters = 1.4f,
                tapFocusEnabled = true, tapFocusU = 0.5f,
                tapFocusV = 0.5f, isoAuto = false,
                shutterAuto = false
            )
            s.resetManualPanel()
            assertEquals(FocusControl.MANUAL, s.focusControl)
            assertEquals(1.4f, s.focusDiopters, 0f)
            assertFalse(s.focusLocked)
            assertFalse(s.tapFocusEnabled)
            assertEquals(-1f, s.tapFocusU, 0f)
            assertTrue(s.isoAuto)
            assertTrue(s.shutterAuto)
        }
    }

    @Test
    fun tapSharpThenStopNoSecondCorrectionNearAndFar() {
        for (distance in listOf(4.0f, 0.05f, 0.0f)) {
            // One tap arms exactly one trigger.
            assertTrue(TapFocusLogic.shouldTrigger(
                TapFocusState.IDLE, armed = true, tapActive = true))
            var state = TapFocusState.SCANNING
            state = TapFocusLogic.onCaptureResult(state, true, false)
            assertEquals(TapFocusState.SETTLING, state)
            state = TapFocusState.LOCKED
            // Sharp: stop. 1000 results/sessions/refreshes never
            // re-arm, never AF AUTO, distance exact.
            repeat(1000) {
                state = TapFocusLogic.onCaptureResult(state, true, false)
                state = TapFocusLogic.onSessionChanged(state)
                assertFalse(TapFocusLogic.shouldTrigger(
                    state, armed = false, tapActive = true))
                val d = FocusLockLogic.decide(
                    state, distance, 0.5f, 10f, armed = false)
                assertTrue(d.afOff)
                assertEquals(distance, d.distanceDiopters!!, 0f)
                assertFalse(d.includeAfRegion)
                assertFalse(d.triggerAllowed)
            }
        }
    }
}
