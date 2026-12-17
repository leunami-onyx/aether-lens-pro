package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProPipelineTest {
    @Test
    fun rawVideoSizePrefersSustainable() {
        val sizes = listOf(
            4096 to 3072, 2560 to 1920, 1920 to 1440
        )
        assertEquals(
            2560 to 1920,
            RawVideoMath.chooseRawVideoSize(sizes)
        )
    }

    @Test
    fun rawVideoSizeFallsBackToSmallestFullSensor() {
        val sizes = listOf(4096 to 3072, 8192 to 6144)
        assertEquals(
            4096 to 3072,
            RawVideoMath.chooseRawVideoSize(sizes)
        )
        assertNull(RawVideoMath.chooseRawVideoSize(emptyList()))
        assertNull(
            RawVideoMath.chooseRawVideoSize(listOf(0 to 0))
        )
    }

    @Test
    fun rawQueueVerdictMatchesRust() {
        assertEquals(0, RawVideoMath.queueVerdict(0, 4, 4096))
        assertEquals(0, RawVideoMath.queueVerdict(3, 4, 4096))
        assertEquals(1, RawVideoMath.queueVerdict(4, 4, 4096))
        assertEquals(1, RawVideoMath.queueVerdict(0, 4, 511))
        assertEquals(0, RawVideoMath.queueVerdict(0, 4, 512))
    }

    @Test
    fun rawFrameNamingAndRate() {
        assertEquals("frame_000001.dng", RawVideoMath.frameFileName(1))
        assertEquals("frame_000123.dng", RawVideoMath.frameFileName(123))
        // 1920x1080 10-bit packed at 30 fps is about 78 MB/s.
        val mbps = RawVideoMath.rawMegabytesPerSecond(1920, 1080, 30.0)
        assertTrue(mbps in 70.0..85.0)
    }

    @Test
    fun tenBitChainNeedsEveryLink() {
        assertTrue(TenBitChain(36, true, true, true).ready)
        assertFalse(TenBitChain(32, true, true, true).ready)
        assertFalse(TenBitChain(36, false, true, true).ready)
        assertFalse(TenBitChain(36, true, false, true).ready)
        assertFalse(TenBitChain(36, true, true, false).ready)
        val missing = TenBitChain(36, false, true, false)
        assertEquals(2, missing.missingLinks().size)
        assertTrue(missing.summary().contains("8-bit"))
    }

    @Test
    fun p010CodesMatchRust() {
        assertEquals(64, P010Math.code(0.0))
        assertEquals(940, P010Math.code(1.0))
        assertEquals(502, P010Math.code(0.5))
        assertEquals(64, P010Math.code(-1.0))
        assertEquals(940, P010Math.code(2.0))
    }

    @Test
    fun rawModeIsRealStateAndLogOff() {
        assertEquals(
            ProCaptureMode.RAW_VIDEO,
            ProModeLogic.modeForStored("RAW_VIDEO", false)
        )
        assertFalse(ProModeLogic.logEnabledFor(ProCaptureMode.RAW_VIDEO))
        assertTrue(
            ProModeLogic.logEnabledFor(ProCaptureMode.DIRECT_LOG)
        )
    }

    // ----------------------------------------------------------
    // Direct Log transfer curves: published anchors.
    // Scene-linear 0 / 0.18 (18% grey) / 0.9 (90% white) /
    // 1.0, from each vendor or standards definition; see
    // docs/LOG_AUDIT.md for sources.
    // ----------------------------------------------------------

    @Test
    fun everyTransferCurveMatchesPublishedAnchors() {
        val anchors = mapOf(
            LogTransferCurve.CINEON to
                listOf(0.092864, 0.457320, 0.656333, 0.669599),
            LogTransferCurve.HLG to
                listOf(0.0, 0.378259, 0.729193, 0.75),
            LogTransferCurve.PQ to
                listOf(0.0, 0.410897, 0.569704, 0.580689),
            LogTransferCurve.BT709 to
                listOf(0.0, 0.409008, 0.949110, 1.0),
            LogTransferCurve.SRGB to
                listOf(0.0, 0.461356, 0.954687, 1.0),
            LogTransferCurve.VLOG to
                listOf(0.125, 0.423311, 0.588167, 0.599118),
            LogTransferCurve.DAVINCI_INTERMEDIATE to
                listOf(0.0, 0.336043, 0.502784, 0.513837),
            LogTransferCurve.ACES_CCT to
                listOf(0.072906, 0.413588, 0.546119, 0.554795),
            LogTransferCurve.CANON_LOG3 to
                listOf(0.125122, 0.343389, 0.564474, 0.580278),
            LogTransferCurve.SLOG3 to
                listOf(0.092864, 0.410557, 0.584453, 0.596027),
            LogTransferCurve.APPLE_LOG to
                listOf(0.150476, 0.488272, 0.681687, 0.694553),
            LogTransferCurve.ARRI_LOGC3 to
                listOf(0.092809, 0.391007, 0.559432, 0.570632),
            LogTransferCurve.SAMSUNG_LOG to
                listOf(0.125121, 0.527859, 0.708700, 0.720546),
            // Fujifilm anchors: 95/470/705 per 1023.
            LogTransferCurve.FLOG to
                listOf(0.092864, 0.459318, 0.689503, 0.704996),
            LogTransferCurve.LINEAR to
                listOf(0.0, 0.18, 0.9, 1.0)
        )
        assertEquals(
            LogTransferCurve.entries.toSet(), anchors.keys
        )
        val xs = listOf(0.0, 0.18, 0.9, 1.0)
        for ((curve, expected) in anchors) {
            for (i in xs.indices) {
                assertEquals(
                    "$curve at ${xs[i]}",
                    expected[i],
                    ColorPipeline.transfer(curve, xs[i]),
                    1e-5
                )
            }
        }
    }

    @Test
    fun everyTransferCurveIsMonotonicAndClamped() {
        // Includes the shadow toe: the old generic-log
        // approximations decreased below 1% for Canon,
        // DaVinci and Samsung; published curves must not.
        val xs = buildList {
            add(-0.04); add(-0.01); add(0.0)
            var x = 0.0001
            while (x < 20.0) { add(x); x *= 1.25 }
            add(20.0)
        }
        for (curve in LogTransferCurve.entries) {
            var prev = ColorPipeline.transfer(curve, xs.first())
            assertTrue(prev in 0.0..1.0)
            for (x in xs.drop(1)) {
                val y = ColorPipeline.transfer(curve, x)
                assertTrue("$curve at $x", y >= prev - 1e-12)
                assertTrue(y in 0.0..1.0)
                prev = y
            }
            // Strictly increasing across the working range.
            assertTrue(
                ColorPipeline.transfer(curve, 0.01) <
                    ColorPipeline.transfer(curve, 0.18)
            )
            assertTrue(
                ColorPipeline.transfer(curve, 0.18) <
                    ColorPipeline.transfer(curve, 0.9)
            )
            assertEquals(
                0.0, ColorPipeline.transfer(curve, Double.NaN), 0.0
            )
        }
    }

    @Test
    fun everyTransferCurveInvertsWithinUnclampedRange() {
        for (curve in LogTransferCurve.entries) {
            for (x in listOf(0.001, 0.01, 0.05, 0.18, 0.5, 0.9, 1.0, 4.0)) {
                val y = ColorPipeline.transfer(curve, x)
                if (y <= 0.0 || y >= 1.0) continue
                assertEquals(
                    "$curve roundtrip at $x",
                    x, ColorPipeline.inverseTransfer(curve, y),
                    maxOf(1e-6, x * 1e-6)
                )
            }
        }
    }

    @Test
    fun logHeadroomAnchorsReachFullSignal() {
        // Published top-of-curve points, before clamping.
        assertEquals(
            1.0,
            ColorPipeline.transfer(
                LogTransferCurve.SAMSUNG_LOG, 12.0
            ),
            1e-5
        )
        assertEquals(
            1.0,
            ColorPipeline.transfer(
                LogTransferCurve.DAVINCI_INTERMEDIATE, 100.0
            ),
            1e-5
        )
        // Apple Log clip at 1200% reflection.
        assertEquals(
            1.0,
            ColorPipeline.transfer(LogTransferCurve.APPLE_LOG, 12.0),
            2e-3
        )
    }

    // ----------------------------------------------------------
    // Direct Log gamuts: published primaries and whites.
    // ----------------------------------------------------------

    @Test
    fun gamutMatrixPreservesNeutralOnEveryGamut() {
        for (gamut in LogGamut.entries) {
            val m = ColorPipeline.gamutMatrix(gamut)
            for (row in 0..2) {
                val sum = m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2]
                assertEquals("$gamut row $row", 1.0f, sum, 1e-5f)
            }
        }
    }

    @Test
    fun gamutMatrixIdentitiesAndResolutions() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f
        )
        // Camera Native claims no conversion; sRGB and
        // BT.709 share primaries so their matrix is identity.
        assertTrue(
            identity.contentEquals(
                ColorPipeline.gamutMatrix(LogGamut.CAMERA_NATIVE)
            )
        )
        for (gamut in listOf(LogGamut.SRGB, LogGamut.BT709)) {
            val m = ColorPipeline.gamutMatrix(gamut)
            for (i in 0..8) assertEquals(identity[i], m[i], 1e-6f)
        }
        // Auto resolves to Rec.2020 exactly.
        assertTrue(
            ColorPipeline.gamutMatrix(LogGamut.AUTO)
                .contentEquals(
                    ColorPipeline.gamutMatrix(LogGamut.REC2020)
                )
        )
        // Every other gamut really differs from Rec.2020
        // and from BT.709 (no placeholder matrices).
        val rec2020 = ColorPipeline.gamutMatrix(LogGamut.REC2020)
        for (gamut in LogGamut.entries) {
            if (gamut in listOf(
                    LogGamut.AUTO, LogGamut.REC2020,
                    LogGamut.SRGB, LogGamut.BT709,
                    LogGamut.CAMERA_NATIVE
                )
            ) continue
            assertFalse(
                "$gamut must differ from Rec.2020",
                rec2020.contentEquals(
                    ColorPipeline.gamutMatrix(gamut)
                )
            )
        }
    }

    @Test
    fun rgbToXyzMapsWhiteToGamutWhitePoint() {
        for (gamut in LogGamut.entries) {
            if (gamut == LogGamut.CAMERA_NATIVE) continue
            val m = ColorPipeline.rgbToXyz(gamut)
            val white = DoubleArray(3) { row ->
                m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2]
            }
            val wp = ColorPipeline.whitePoint(gamut)
            val expected = doubleArrayOf(
                wp[0] / wp[1], 1.0, (1 - wp[0] - wp[1]) / wp[1]
            )
            for (i in 0..2) {
                assertEquals("$gamut white $i", expected[i], white[i], 1e-9)
            }
            // xyzToRgb is the true inverse.
            val inv = ColorPipeline.xyzToRgb(gamut)
            for (row in 0..2) for (col in 0..2) {
                var sum = 0.0
                for (k in 0..2) sum += inv[row * 3 + k] * m[k * 3 + col]
                assertEquals(
                    "$gamut inverse $row,$col",
                    if (row == col) 1.0 else 0.0, sum, 1e-9
                )
            }
        }
        // ACES AP1 white is the ACES white, not D65.
        assertEquals(
            0.32168,
            ColorPipeline.whitePoint(LogGamut.ACES_AP1)[0], 0.0
        )
        assertEquals(
            0.3127,
            ColorPipeline.whitePoint(LogGamut.REC2020)[0], 0.0
        )
    }

    @Test
    fun exactFlagsOnlyForPublishedDefinitions() {
        // Auto (resolves to Rec.2020) and Camera Native
        // (unknown sensor primaries) are the only gamuts
        // without a published definition; every transfer
        // curve now follows its published formula.
        assertEquals(
            setOf(LogGamut.AUTO, LogGamut.CAMERA_NATIVE),
            LogGamut.entries.filter { !it.exact }.toSet()
        )
        assertTrue(LogTransferCurve.entries.all { it.exact })
        assertEquals(13, LogGamut.entries.size)
        assertEquals(15, LogTransferCurve.entries.size)
    }

}
