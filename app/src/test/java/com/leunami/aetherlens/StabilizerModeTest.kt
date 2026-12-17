package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StabilizerModeTest {

    @Test
    fun storedFactoryModesMigrateToRustModes() {
        assertEquals(StabilizerMode.RUST_EIS, StabilizerMode.fromStored("EIS_ONLY"))
        assertEquals(StabilizerMode.OIS_RUST_EIS, StabilizerMode.fromStored("EIS_OIS"))
        assertEquals(StabilizerMode.RUST_EIS, StabilizerMode.fromStored("RUST_EIS"))
        assertEquals(StabilizerMode.OIS_RUST_EIS, StabilizerMode.fromStored("OIS_RUST_EIS"))
        assertEquals(StabilizerMode.OIS_ONLY, StabilizerMode.fromStored("OIS_ONLY"))
        assertEquals(StabilizerMode.OFF, StabilizerMode.fromStored("OFF"))
        assertEquals(StabilizerMode.OFF, StabilizerMode.fromStored(null))
    }

    @Test
    fun halEisAlwaysOffOisFollowsMode() {
        for (mode in StabilizerMode.values()) {
            assertEquals(0, mode.eisRequestMode)
        }
        assertEquals(0, StabilizerMode.OFF.oisRequestMode)
        assertEquals(1, StabilizerMode.OIS_ONLY.oisRequestMode)
        assertEquals(0, StabilizerMode.RUST_EIS.oisRequestMode)
        assertEquals(1, StabilizerMode.OIS_RUST_EIS.oisRequestMode)
        assertEquals(4, StabilizerMode.values().size)
    }

    @Test
    fun cropSizeFixedForStrengthIncludingEdges() {
        val size = RustEisMath.fixedSize(3840, 50)
        repeat(1000) { i ->
            val shift = (i - 500) * 10
            val origin = RustEisMath.clampedOrigin(200, shift, 4096, size)
            assertTrue(origin in 0..(4096 - size))
            assertEquals(size, RustEisMath.fixedSize(3840, 50))
        }
    }

    @Test
    fun slowMoveNotFoughtThenCorrectionFrozenStill() {
        val c = RustEisController()
        var t = 0L
        c.onGyro(0f, 0f, t, 50, frozen = false)
        repeat(100) { // 0.1 rad/s for 1 s
            t += 10_000_000L
            c.onGyro(0f, 0.1f, t, 50, frozen = false) // below exit: still
        }
        assertTrue(abs(c.correctionX) < 0.012f)
        val frozenX = c.correctionX
        val frozenY = c.correctionY
        repeat(1000) { // handheld noise below still threshold
            t += 10_000_000L
            c.onGyro(0.01f, -0.01f, t, 50, frozen = false)
        }
        assertEquals(frozenX, c.correctionX, 0f)
        assertEquals(frozenY, c.correctionY, 0f)
    }

    @Test
    fun tapFreezeNeverMovesCorrection() {
        val c = RustEisController()
        var t = 0L
        c.onGyro(0f, 0f, t, 80, frozen = false)
        repeat(50) {
            t += 10_000_000L
            c.onGyro(0.5f, 0.5f, t, 80, frozen = true)
        }
        assertEquals(0f, c.correctionX, 0f)
        assertEquals(0f, c.correctionY, 0f)
    }

    @Test
    fun allStrengthsHandheldNoiseOriginIdentical1000Frames() {
        for (strength in listOf(1, 25, 50, 75, 100)) {
            val c = RustEisController()
            var t = 0L
            c.onGyro(0f, 0f, t, strength, frozen = false)
            val x0 = c.correctionX; val y0 = c.correctionY
            repeat(1000) { i ->
                t += 10_000_000L
                val wx = if (i % 2 == 0) 0.09f else -0.07f
                val wy = if (i % 3 == 0) -0.08f else 0.06f
                assertEquals(false, c.onGyro(wx, wy, t, strength, frozen = false))
                assertEquals(x0, c.correctionX, 0f)
                assertEquals(y0, c.correctionY, 0f)
                assertEquals(
                    RustEisMath.quantizedShiftPx(x0, 3360),
                    RustEisMath.quantizedShiftPx(c.correctionX, 3360)
                )
            }
        }
    }

    @Test
    fun allStrengthsWalkThenStopOriginIdenticalAfterStop() {
        for (strength in listOf(1, 25, 50, 75, 100)) {
            val c = RustEisController()
            var t = 0L
            c.onGyro(0f, 0f, t, strength, frozen = false)
            repeat(200) { i ->
                t += 10_000_000L
                c.onGyro(if (i % 2 == 0) 0.6f else -0.5f, 0.4f, t, strength, frozen = false)
            }
            repeat(30) {
                t += 10_000_000L
                c.onGyro(0.05f, -0.04f, t, strength, frozen = false)
            }
            val x0 = c.correctionX; val y0 = c.correctionY
            repeat(1000) { i ->
                t += 10_000_000L
                val changed = c.onGyro(
                    if (i % 2 == 0) 0.08f else -0.06f,
                    if (i % 3 == 0) 0.07f else -0.05f,
                    t, strength, frozen = false
                )
                assertEquals(false, changed)
                assertEquals(x0, c.correctionX, 0f)
                assertEquals(y0, c.correctionY, 0f)
            }
        }
    }

    @Test
    fun recordingsSaveToMoviesAether() {
        assertEquals("Movies/Aether", RecordingPath.RELATIVE_PATH)
        assertEquals("Aether", RecordingPath.FOLDER_NAME)
    }
}
