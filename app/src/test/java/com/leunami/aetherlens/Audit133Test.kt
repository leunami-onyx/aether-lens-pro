package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.3 audit rules: Bayer watchdog, codec/depth gate,
 *  histogram clip percentages, transfer curve count. */
class Audit133Test {

    @Test
    fun cfaSupportedOnlyForBayerMosaics() {
        for (cfa in 0..3) {
            assertTrue(BayerWatchdogMath.cfaSupported(cfa))
        }
        // RGB, MONO, NIR, missing (-1), garbage: not Bayer.
        for (cfa in listOf(4, 5, 6, -1, 99)) {
            assertFalse(BayerWatchdogMath.cfaSupported(cfa))
        }
    }

    @Test
    fun frameErrorsAbortOnlyBeforeFirstWrittenFrame() {
        assertFalse(
            BayerWatchdogMath.shouldAbortBeforeFirstFrame(0, 9)
        )
        assertTrue(
            BayerWatchdogMath.shouldAbortBeforeFirstFrame(0, 10)
        )
        assertTrue(
            BayerWatchdogMath.shouldAbortBeforeFirstFrame(0, 50)
        )
        // Partial file exists: errors drop frames, never abort.
        assertFalse(
            BayerWatchdogMath.shouldAbortBeforeFirstFrame(1, 50)
        )
    }

    @Test
    fun writtenWatchdogNeedsDeadlineAndZeroWritten() {
        assertFalse(
            BayerWatchdogMath.writtenWatchdogExpired(0, 7_999, 8_000)
        )
        assertTrue(
            BayerWatchdogMath.writtenWatchdogExpired(0, 8_000, 8_000)
        )
        assertFalse(
            BayerWatchdogMath.writtenWatchdogExpired(3, 60_000, 8_000)
        )
    }

    @Test
    fun tenBitPipelineOnlyForExplicitHevc10Selection() {
        assertTrue(
            DirectLogCodecLogic.tenBitPipelineSelected(
                VideoCodecChoice.HEVC, true
            )
        )
        assertFalse(
            DirectLogCodecLogic.tenBitPipelineSelected(
                VideoCodecChoice.HEVC, false
            )
        )
        // The 1.3.2 bug pair: H264 label, log10Bit forced.
        assertFalse(
            DirectLogCodecLogic.tenBitPipelineSelected(
                VideoCodecChoice.H264, true
            )
        )
        assertFalse(
            DirectLogCodecLogic.tenBitPipelineSelected(
                VideoCodecChoice.H264, false
            )
        )
    }

    @Test
    fun storedPairNormalizesToItsLabel() {
        assertTrue(
            DirectLogCodecLogic.normalizedLog10Bit(
                VideoCodecChoice.HEVC, true
            )
        )
        assertFalse(
            DirectLogCodecLogic.normalizedLog10Bit(
                VideoCodecChoice.H264, true
            )
        )
        assertFalse(
            DirectLogCodecLogic.normalizedLog10Bit(
                VideoCodecChoice.HEVC, false
            )
        )
    }

    @Test
    fun clipPercentsAreReal() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val mid = 0xFF808080.toInt()
        val redClip = 0xFFFF0000.toInt()
        val (shadow, highlight) = MonitorAnalyzer.clipPercents(
            intArrayOf(black, white, mid, redClip)
        )
        assertEquals(25.0, shadow, 0.001)
        // White and pure red both have a channel >= 250.
        assertEquals(50.0, highlight, 0.001)
        val (s0, h0) = MonitorAnalyzer.clipPercents(
            intArrayOf(mid, mid)
        )
        assertEquals(0.0, s0, 0.001)
        assertEquals(0.0, h0, 0.001)
        assertEquals(
            0.0 to 0.0,
            MonitorAnalyzer.clipPercents(intArrayOf())
        )
    }

    @Test
    fun fifteenTransferCurves() {
        assertEquals(15, LogTransferCurve.values().size)
        assertTrue(
            LogTransferCurve.values().any {
                it == LogTransferCurve.FLOG
            }
        )
        assertTrue(
            LogTransferCurve.values().any {
                it == LogTransferCurve.LINEAR
            }
        )
    }
}
