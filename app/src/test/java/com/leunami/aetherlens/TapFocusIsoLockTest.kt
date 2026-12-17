package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log2
import kotlin.random.Random

class TapFocusIsoLockTest {

    // ---------- Tap fokus: lock tidak lepas ----------

    @Test
    fun lockedAndFailedAlwaysHold() {
        assertTrue(TapFocusLogic.holdRequired(TapFocusState.LOCKED))
        assertTrue(TapFocusLogic.holdRequired(TapFocusState.FAILED))
        assertFalse(TapFocusLogic.holdRequired(TapFocusState.IDLE))
        assertFalse(TapFocusLogic.holdRequired(TapFocusState.SCANNING))
    }

    @Test
    fun captureResultNeverReleasesLock() {
        // Frame sesudah lock, apa pun AF state-nya, tidak melepas.
        for (focused in listOf(true, false)) {
            for (notFocused in listOf(true, false)) {
                assertEquals(
                    TapFocusState.LOCKED,
                    TapFocusLogic.onCaptureResult(
                        TapFocusState.LOCKED, focused, notFocused
                    )
                )
                assertEquals(
                    TapFocusState.FAILED,
                    TapFocusLogic.onCaptureResult(
                        TapFocusState.FAILED, focused, notFocused
                    )
                )
            }
        }
        // 1.0: terminal masuk SETTLING dulu, kunci exact
        // hanya sesudah distance settle.
        assertEquals(
            TapFocusState.SETTLING,
            TapFocusLogic.onCaptureResult(
                TapFocusState.SCANNING, true, false
            )
        )
        assertEquals(
            TapFocusState.SETTLING,
            TapFocusLogic.onCaptureResult(
                TapFocusState.SCANNING, false, true
            )
        )
        assertEquals(
            TapFocusState.SCANNING,
            TapFocusLogic.onCaptureResult(
                TapFocusState.SCANNING, false, false
            )
        )
    }

    @Test
    fun sessionChangeAndRefreshNeverReleaseLock() {
        // Sesi baru (rekam, refresh kamera) dan refresh request
        // (zoom animasi, ISO Auto, slider) tidak melepas lock.
        assertEquals(
            TapFocusState.LOCKED,
            TapFocusLogic.onSessionChanged(TapFocusState.LOCKED)
        )
        assertEquals(
            TapFocusState.FAILED,
            TapFocusLogic.onSessionChanged(TapFocusState.FAILED)
        )
        // Satu tap satu koreksi: sesi baru di tengah scan tidak
        // koreksi lagi, langsung kunci ditahan (FAILED hold).
        assertEquals(
            TapFocusState.FAILED,
            TapFocusLogic.onSessionChanged(TapFocusState.SCANNING)
        )
        // Refresh diblokir hanya di tengah scan, sesudah lock
        // refresh wajib jalan untuk memasang AF OFF penahan.
        assertTrue(
            TapFocusLogic.refreshBlocked(
                TapFocusState.SCANNING, tapActive = true,
            )
        )
        assertFalse(
            TapFocusLogic.refreshBlocked(
                TapFocusState.LOCKED, tapActive = true,
            )
        )
        assertFalse(
            TapFocusLogic.refreshBlocked(
                TapFocusState.FAILED, tapActive = true,
            )
        )
    }

    @Test
    fun oneTapExactlyOneCorrection() {
        // Tap: armed + IDLE = satu trigger, armed langsung habis.
        var armed = true
        var triggers = 0
        if (TapFocusLogic.shouldTrigger(
                TapFocusState.IDLE, armed, tapActive = true
            )
        ) { triggers++; armed = false }
        assertEquals(1, triggers)
        // Gagal/timeout/sesi baru/zoom/refresh: tidak ada trigger
        // kedua, fokus dikunci ditahan sampai tap lagi.
        var state = TapFocusLogic.onSessionChanged(
            TapFocusState.SCANNING
        )
        assertEquals(TapFocusState.FAILED, state)
        assertFalse(
            TapFocusLogic.shouldTrigger(state, armed, true)
        )
        assertFalse(
            TapFocusLogic.shouldTrigger(
                TapFocusState.LOCKED, armed, true
            )
        )
        // Titik tersimpan tanpa tap baru: tidak koreksi sendiri.
        assertFalse(
            TapFocusLogic.shouldTrigger(
                TapFocusState.IDLE, armed = false, tapActive = true
            )
        )
        // Tap baru: tepat satu trigger baru.
        state = TapFocusState.IDLE
        armed = true
        if (TapFocusLogic.shouldTrigger(state, armed, true)) {
            triggers++; armed = false
        }
        assertEquals(2, triggers)
        assertFalse(TapFocusLogic.shouldTrigger(state, armed, true))
    }

    @Test
    fun tapRegionDoesNotShrinkAtZoom() {
        // Active array 4096, crop terlihat 1x/3x/5x.
        val active = 4096
        val half1 = TapFocusLogic.regionHalfSize(4096, active, 0.05f)
        val half3 = TapFocusLogic.regionHalfSize(1365, active, 0.05f)
        val half5 = TapFocusLogic.regionHalfSize(819, active, 0.05f)
        // 1x perilaku lama persis.
        assertEquals(205, half1)
        // 3x/5x kotak fisik sensor tidak menyusut di bawah lantai,
        // regresi 1.0 adalah half 41 di 5x.
        assertTrue("half3=$half3", half3 >= 100)
        assertTrue("half5=$half5", half5 >= 100)
        // Tetap bukan area luas: maksimal 18 persen frame terlihat.
        assertTrue(half5 * 2 <= 819 * 0.36 + 2)
        assertTrue(half3 * 2 <= 1365 * 0.36 + 2)
    }

    // ---------- ISO tap lock ----------

    /** Simulasi scene seperti AutoIsoZoomTest, dengan tap lock. */
    private class Sim(startIso: Int = 200) {
        val c = AutoIsoController()
        var iso = startIso
        val base = startIso
        var nowMs = 0L
        init { c.reset(startIso) }
        fun sample(sceneEv: Double, emergency: Boolean = false): Int? {
            val err = sceneEv - log2(iso.toDouble() / base)
            val next = c.onSample(err, emergency, nowMs, 0.11, iso, 50, 2239)
            if (next != null) iso = next
            nowMs += 110
            return next
        }
        fun run(sceneEv: Double, seconds: Double) {
            var t = 0.0
            while (t < seconds) { sample(sceneEv); t += 0.11 }
        }
    }

    @Test
    fun tapOptimalLocksAndStays() {
        val s = Sim()
        s.c.armTapLock()
        // Scene butuh +1 EV: ISO naik ke optimal lalu lock.
        s.run(1.0, 8.0)
        assertTrue("belum lock, iso=${s.iso}", s.c.tapLocked)
        assertTrue(
            "iso ${s.iso} jauh dari 400",
            kotlin.math.abs(log2(s.iso / 400.0)) <= 0.2
        )
        val lockedIso = s.iso
        // Noise kecil sesudah lock tidak membuka, ISO diam.
        val rnd = Random(3)
        repeat(60) {
            s.sample(1.0 + (rnd.nextDouble() * 2 - 1) * 0.15)
        }
        assertTrue(s.c.tapLocked)
        assertEquals(lockedIso, s.iso)
    }

    @Test
    fun tapAlreadyOptimalLocksImmediately() {
        val s = Sim()
        s.c.armTapLock()
        // Sudah optimal: lock dalam beberapa sampel, ISO tidak gerak.
        s.run(0.0, 1.0)
        assertTrue(s.c.tapLocked)
        assertEquals(200, s.iso)
    }

    @Test
    fun bigLightChangeWakesAndRelocks() {
        val s = Sim()
        s.c.armTapLock()
        s.run(0.0, 1.0)
        assertTrue(s.c.tapLocked)
        // Pindah ruangan gelap, butuh +1,5 EV: bangun, kejar,
        // lock lagi di optimal baru.
        s.run(1.5, 10.0)
        assertTrue("tidak lock lagi iso=${s.iso}", s.c.tapLocked)
        assertTrue(
            kotlin.math.abs(log2(s.iso / (200 * 2.828))) <= 0.2
        )
        // Perubahan sedang 0,4 EV tidak membangunkan lock.
        val lockedIso = s.iso
        s.run(1.5 + 0.4, 3.0)
        assertTrue(s.c.tapLocked)
        assertEquals(lockedIso, s.iso)
    }

    @Test
    fun tapWhenIsoOptimalHasNoEffect() {
        val s = Sim()
        s.c.armTapLock()
        s.run(0.0, 1.0)
        assertTrue(s.c.tapLocked)
        // ISO sudah optimal: tap lagi tidak membuka lock, tidak
        // menggerakkan ISO, selama cahaya titik baru masih
        // dalam rentang optimal yang sama.
        s.c.armTapLock()
        assertTrue(s.c.tapLocked)
        s.run(0.0, 2.0)
        assertTrue(s.c.tapLocked)
        assertEquals(200, s.iso)
        s.c.armTapLock()
        s.run(0.4, 2.0)
        assertTrue(s.c.tapLocked)
        assertEquals(200, s.iso)
        // Titik baru jauh lebih terang: ISO bergerak sekali ke
        // optimal baru lalu lock lagi.
        s.c.armTapLock()
        s.run(-1.0, 8.0)
        assertTrue(s.c.tapLocked)
        assertTrue(kotlin.math.abs(log2(s.iso / 100.0)) <= 0.2)
        // Lepas manual: kembali Auto biasa, tidak lock sendiri.
        s.c.releaseTapLock()
        assertFalse(s.c.tapLockActive)
        s.run(-1.0, 2.0)
        assertFalse(s.c.tapLocked)
    }

    @Test
    fun tapLockAtIsoLimit() {
        val s = Sim(startIso = 2000)
        s.c.armTapLock()
        // Butuh jauh di atas ISO maks: lock di batas, tidak hunting.
        s.run(3.0, 8.0)
        assertTrue("iso=${s.iso}", s.c.tapLocked)
        assertTrue(s.iso <= 2239)
    }
}
