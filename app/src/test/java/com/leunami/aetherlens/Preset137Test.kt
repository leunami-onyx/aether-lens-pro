package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.15: PRESET picks a log, never a codec. */
class Preset137Test {
    @Test
    fun defaultsAreSLogPreset() {
        val s = LensSettings()
        assertEquals(LogPreset.S_LOG3, s.logPreset)
        assertEquals(LogGamut.SONY_SGAMUT3, s.logGamut)
        assertEquals(LogTransferCurve.SLOG3, s.logTransferCurve)
        assertEquals(VideoCodecChoice.HEVC, s.videoCodec)
        assertTrue(s.log10Bit)
    }

    @Test
    fun everyPresetPairsCurveWithNativeGamut() {
        // Published pairings (docs/LOG_AUDIT.md).
        val expected = mapOf(
            LogPreset.S_LOG3 to
                (LogTransferCurve.SLOG3 to LogGamut.SONY_SGAMUT3),
            LogPreset.APPLE_LOG to
                (LogTransferCurve.APPLE_LOG to LogGamut.REC2020),
            LogPreset.APPLE_LOG_2 to
                (LogTransferCurve.APPLE_LOG to LogGamut.APPLE_LOG2),
            LogPreset.V_LOG to
                (LogTransferCurve.VLOG to LogGamut.PANASONIC_WIDE),
            LogPreset.CANON_LOG3 to
                (LogTransferCurve.CANON_LOG3 to LogGamut.CANON_CINEMA),
            LogPreset.ARRI_LOGC3 to
                (LogTransferCurve.ARRI_LOGC3 to LogGamut.ARRI_WG3),
            LogPreset.F_LOG to
                (LogTransferCurve.FLOG to LogGamut.REC2020),
            LogPreset.SAMSUNG_LOG to
                (LogTransferCurve.SAMSUNG_LOG to LogGamut.REC2020),
            LogPreset.DAVINCI_INTERMEDIATE to
                (LogTransferCurve.DAVINCI_INTERMEDIATE to
                    LogGamut.DAVINCI_WIDE),
            LogPreset.ACES_CCT to
                (LogTransferCurve.ACES_CCT to LogGamut.ACES_AP1),
            LogPreset.CINEON to
                (LogTransferCurve.CINEON to LogGamut.REC2020)
        )
        assertEquals(expected.keys, LogPreset.values().toSet())
        for ((preset, pair) in expected) {
            assertEquals(pair.first, preset.curve)
            assertEquals(pair.second, preset.gamut)
            assertTrue(preset.curve.exact)
            assertTrue(preset.gamut.exact)
        }
    }

    @Test
    fun applyingPresetNeverChangesCodec() {
        val s = LensSettings()
        for (preset in LogPreset.values()) {
            s.applyLogPreset(preset)
            assertEquals(preset, s.logPreset)
            assertEquals(preset.curve, s.logTransferCurve)
            assertEquals(preset.gamut, s.logGamut)
            assertEquals(VideoCodecChoice.HEVC, s.videoCodec)
            assertTrue(s.log10Bit)
        }
    }

    @Test
    fun storedProResMigratesToHevcSLog() {
        // 1.3.14 stored videoCodec=PRORES with the forced
        // S-Log3/S-Gamut3.Cine pair and no logPreset key.
        val stored = mapOf<String, Any>(
            "fps" to 30,
            "videoCodec" to "PRORES",
            "logGamut" to "SONY_SGAMUT3",
            "logTransferCurve" to "SLOG3"
        )
        val s = LensSettings()
        assertTrue(LensSettingsStore.decode(stored, s))
        assertEquals(VideoCodecChoice.HEVC, s.videoCodec)
        assertEquals(LogPreset.S_LOG3, s.logPreset)
        assertTrue(s.log10Bit)
    }
}
