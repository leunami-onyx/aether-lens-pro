package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 1.3.16 audit: switching log preset looked unchanged
 * because the idle HAL tonemap always encoded S-Log3-like,
 * while the Bayer recording path already applied the
 * selected curve/gamut. Idle preview now encodes the
 * selected preset curve.
 */
class IdlePreviewCurveTest {
    @Test
    fun idleEncodeIsSelectedPresetCurve() {
        for (preset in LogPreset.values()) {
            for (x in listOf(0.0, 0.01, 0.18, 0.5, 1.0)) {
                assertEquals(
                    ColorPipeline.transfer(preset.curve, x),
                    IdlePreviewCurve.encode(preset.curve, x),
                    1e-12
                )
            }
        }
    }

    @Test
    fun switchingPresetVisiblyChangesIdleGrey() {
        // 18% grey anchors differ by design; idle preview
        // must show that instead of one fixed S-Log3 curve.
        val grey = LogPreset.values().associateWith {
            IdlePreviewCurve.encode(it.curve, 0.18)
        }
        assertEquals(0.411, grey.getValue(LogPreset.S_LOG3), 0.002)
        assertEquals(0.488, grey.getValue(LogPreset.APPLE_LOG), 0.002)
        assertTrue(
            abs(
                grey.getValue(LogPreset.APPLE_LOG) -
                    grey.getValue(LogPreset.S_LOG3)
            ) > 0.05
        )
        assertTrue(
            grey.getValue(LogPreset.DAVINCI_INTERMEDIATE) <
                grey.getValue(LogPreset.S_LOG3) - 0.05
        )
        assertTrue(
            grey.getValue(LogPreset.SAMSUNG_LOG) >
                grey.getValue(LogPreset.APPLE_LOG)
        )
    }

    @Test
    fun idleCurveIsMonotonicTonemap() {
        // HAL interpolates linearly between tonemap points;
        // every preset curve must be monotonic on 0..1.
        for (preset in LogPreset.values()) {
            var prev = -1.0
            var x = 0.0
            while (x <= 1.0001) {
                val y = IdlePreviewCurve.encode(preset.curve, x)
                assertTrue("$preset at $x", y >= prev)
                assertTrue(y in 0.0..1.0)
                prev = y
                x += 0.01
            }
        }
    }

    @Test
    fun sLogMeteringValuesStayLegacy() {
        assertEquals(
            0.398,
            IdlePreviewCurve.meteringTarget(
                LogTransferCurve.SLOG3
            ),
            0.0
        )
        assertEquals(
            0.585f,
            IdlePreviewCurve.highlightP98Limit(
                LogTransferCurve.SLOG3
            ),
            0f
        )
    }

    @Test
    fun meteringTargetIsSameSceneLevelPerCurve() {
        val scene = IdlePreviewCurve.decode(
            LogTransferCurve.SLOG3, 0.398
        )
        for (preset in LogPreset.values()) {
            val target =
                IdlePreviewCurve.meteringTarget(preset.curve)
            assertEquals(
                scene,
                IdlePreviewCurve.decode(preset.curve, target),
                1e-9
            )
        }
    }
}
