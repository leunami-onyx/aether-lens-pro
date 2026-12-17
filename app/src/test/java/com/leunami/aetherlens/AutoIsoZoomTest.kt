package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log2
import kotlin.random.Random

class AutoIsoZoomTest {

    /** Simulasi scene: error = kebutuhan EV scene - log2(iso/base). */
    private fun simulate(
        sceneEv: (Double) -> Double,
        seconds: Double,
        startIso: Int = 200,
        noiseEv: Double = 0.0,
        seed: Int = 7
    ): List<Int> {
        val c = AutoIsoController()
        c.reset(startIso)
        var iso = startIso
        val history = mutableListOf(iso)
        val rnd = Random(seed)
        var t = 0.0
        var nowMs = 0L
        while (t < seconds) {
            val err = sceneEv(t) - log2(iso.toDouble() / startIso) +
                if (noiseEv > 0) (rnd.nextDouble() * 2 - 1) * noiseEv else 0.0
            val next = c.onSample(err, false, nowMs, 0.11, iso, 50, 2239)
            if (next != null) iso = next
            history.add(iso)
            t += 0.11
            nowMs += 110
        }
        return history
    }

    @Test
    fun noisyStableLightIsoDoesNotMove() {
        // Cahaya stabil, noise metering +-0,15 EV: ISO diam total.
        val h = simulate({ 0.0 }, 10.0, noiseEv = 0.15)
        assertTrue("ISO bergerak di cahaya stabil: $h", h.all { it == 200 })
    }

    @Test
    fun smallLightChangeIgnored() {
        // Perubahan 0,15 EV di bawah deadband mulai 0,25: diam.
        val h = simulate({ 0.15 }, 6.0)
        assertTrue(h.all { it == 200 })
    }

    @Test
    fun bigDarkeningMovesMonotonicAndSettles() {
        // Scene butuh +1,5 EV: ISO naik monoton, konvergen dekat
        // 200*2^1,5=566 (dalam deadband berhenti), lalu diam.
        val h = simulate({ 1.5 }, 12.0)
        for (i in 1 until h.size) {
            assertTrue("tidak monoton di $i: ${h[i-1]} -> ${h[i]}", h[i] >= h[i - 1])
        }
        val finalIso = h.last()
        assertTrue("final $finalIso jauh dari 566", abs(log2(finalIso / 566.0)) <= 0.16)
        val tail = h.takeLast(30)
        assertTrue("masih bergerak di akhir: $tail", tail.all { it == finalIso })
    }

    @Test
    fun bigBrighteningMovesDownMonotonicAndSettles() {
        val h = simulate({ -1.2 }, 12.0, startIso = 800)
        for (i in 1 until h.size) {
            assertTrue(h[i] <= h[i - 1])
        }
        val tail = h.takeLast(30)
        assertTrue(tail.all { it == h.last() })
        assertTrue(abs(log2(h.last() / (800 / 2.297))) <= 0.16)
    }

    @Test
    fun noDirectionOscillationAfterSettleWithNoise() {
        // Sesudah konvergen, noise kecil tidak membalik arah.
        val h = simulate({ 1.0 }, 14.0, noiseEv = 0.12)
        val tail = h.takeLast(50)
        assertTrue("osilasi sesudah settle: $tail", tail.all { it == tail.first() })
    }

    @Test
    fun zoomCropMath() {
        // 1x full, 2x setengah, 3x sepertiga, 5x seperlima.
        assertEquals(4096 to 2304, ZoomMath.zoomedCropSize(4096, 2304, 1f))
        assertEquals(2048 to 1152, ZoomMath.zoomedCropSize(4096, 2304, 2f))
        val (w3, h3) = ZoomMath.zoomedCropSize(4096, 2304, 3f)
        assertTrue(abs(w3 - 4096 / 3) <= 2 && abs(h3 - 2304 / 3) <= 2)
        val (w5, h5) = ZoomMath.zoomedCropSize(4096, 2304, 5f)
        assertTrue(abs(w5 - 4096 / 5) <= 2 && abs(h5 - 2304 / 5) <= 2)
        assertTrue(abs(w3.toDouble() / h3 - 4096.0 / 2304) < 0.01)
        assertTrue(abs(w5.toDouble() / h5 - 4096.0 / 2304) < 0.01)
        // Clamp zoom liar.
        // Zoom tersimpan di bawah 1x migrasi ke 1x.
        assertEquals(1f, ZoomMath.clampZoom(0.6f))
        assertEquals(1f, ZoomMath.clampZoom(0.5f))
        assertTrue(ZoomMath.LEVELS.contentEquals(floatArrayOf(1f, 2f, 3f, 5f)))
        assertEquals(5f, ZoomMath.clampZoom(9f))
    }

    @Test
    fun zoomCropCenteredInsideActiveArray() {
        val (w, h) = ZoomMath.zoomedCropSize(4096, 2304, 5f)
        val (left, top) = ZoomMath.centeredOrigin(0, 0, 4096, 3072, w, h)
        assertTrue(left >= 0 && top >= 0)
        assertTrue(left + w <= 4096 && top + h <= 3072)
        assertTrue(abs((left + w / 2) - 2048) <= 2)
        assertTrue(abs((top + h / 2) - 1536) <= 2)
    }

    @Test
    fun zoomTransitionMonotonicSmooth() {
        var prev = ZoomMath.interpolateZoom(1f, 5f, 0f)
        assertEquals(1f, prev, 0.001f)
        for (i in 1..50) {
            val z = ZoomMath.interpolateZoom(1f, 5f, i / 50f)
            assertTrue("tidak monoton", z >= prev)
            assertTrue("lompat kasar", z - prev < 0.35f)
            prev = z
        }
        assertEquals(5f, prev, 0.001f)
        // Turun juga monoton, tanpa overshoot.
        prev = ZoomMath.interpolateZoom(5f, 1f, 0f)
        for (i in 1..50) {
            val z = ZoomMath.interpolateZoom(5f, 1f, i / 50f)
            assertTrue(z <= prev && z >= 1f)
            prev = z
        }
        assertEquals(1f, prev, 0.001f)
    }
}

class ResolutionMathTest {
    @org.junit.Test fun below1080MigratesUp() {
        assertEquals(1920 to 1080, ResolutionMath.migrate(1280, 720))
        assertEquals(1080 to 1920, ResolutionMath.migrate(720, 1280))
        assertEquals(1920 to 1080, ResolutionMath.migrate(1920, 1080))
        assertEquals(3840 to 2160, ResolutionMath.migrate(3840, 2160))
        assertTrue(ResolutionMath.isAtLeast1080(1440, 1080))
        assertTrue(!ResolutionMath.isAtLeast1080(1280, 720))
    }
}
