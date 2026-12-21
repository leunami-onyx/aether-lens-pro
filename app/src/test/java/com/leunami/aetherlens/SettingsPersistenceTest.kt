package com.leunami.aetherlens

import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Save-on-exit / restore-on-launch roundtrip. Every
 * persisted setting is set to a non-default value,
 * encoded exactly as SharedPreferences stores it, then
 * decoded into a fresh LensSettings (a relaunch) and
 * compared field by field. A setting dropped from
 * encode/decode fails here instead of resetting
 * silently on the user's phone.
 */
class SettingsPersistenceTest {

    private fun roundtrip(source: LensSettings): LensSettings {
        val restored = LensSettings()
        assertTrue(
            LensSettingsStore.decode(
                LensSettingsStore.encode(source), restored
            )
        )
        return restored
    }

    @Test
    fun logPresetTapFocusAndMonitorToolsSurviveRelaunch() {
        val s = LensSettings().apply {
            baseResolution = Size(3840, 2160)
            aspectRatio = AspectRatio.FULL_SENSOR
            fps = 30
            stabilizerMode = StabilizerMode.OIS_RUST_EIS
            rustEisStrength = 65
            gyroBiasX = 0.125f; gyroBiasY = -0.25f; gyroBiasZ = 0.5f
            gyroCalibrated = true
            // Preset: Apple Log / Rec.2020, HEVC 10-bit.
            applyLogPreset(LogPreset.APPLE_LOG)
            logColorSpace = LogColorSpace.AUTO
            logTransfer = LogTransfer.AUTO
            proCaptureMode = ProCaptureMode.DIRECT_LOG
            logEnabled = true
            photoFormat = PhotoFormat.DNG
            videoBitrateMbps = 100
            // Tap focus held at the locked distance.
            focusControl = FocusControl.TAP
            tapFocusEnabled = true
            tapFocusU = 0.25f; tapFocusV = 0.75f
            tapExposureU = 0.5f; tapExposureV = 0.5f
            focusDiopters = 2.5f
            focusLocked = false
            landscapeFocus = false
            lockedFocusDiopters = 1.25f
            // Manual ISO + shutter, both locked; WB manual.
            iso = 800; isoAuto = false
            isoLocked = true; lockedIso = 640
            exposureTimeNs = ShutterMath.exposureNsForDenominator(100)
            shutterAuto = false
            shutterLocked = true
            lockedExposureTimeNs =
                ShutterMath.exposureNsForDenominator(50)
            applyWbManualKelvin(4300)
            wbLocked = true; lockedWbKelvin = 4300
            wbLockFromAuto = false
            exposureCompensationEv = -1.5f
            syncManualEnabled()
            // Monitor tools, torch, zoom.
            histogramEnabled = true
            zebraEnabled = true
            peakingEnabled = true
            falseColorEnabled = true
            torchEnabled = true
            zoomRatio = 3f
        }
        val r = roundtrip(s)
        assertEquals(3840, r.baseResolution.width)
        assertEquals(2160, r.baseResolution.height)
        assertEquals(AspectRatio.FULL_SENSOR, r.aspectRatio)
        assertEquals(30, r.fps)
        assertEquals(StabilizerMode.OIS_RUST_EIS, r.stabilizerMode)
        assertEquals(65, r.rustEisStrength)
        assertEquals(0.125f, r.gyroBiasX, 0f)
        assertEquals(-0.25f, r.gyroBiasY, 0f)
        assertEquals(0.5f, r.gyroBiasZ, 0f)
        assertTrue(r.gyroCalibrated)
        assertEquals(VideoCodecChoice.HEVC, r.videoCodec)
        assertTrue(r.log10Bit)
        assertEquals(LogPreset.APPLE_LOG, r.logPreset)
        assertEquals(LogGamut.REC2020, r.logGamut)
        assertEquals(LogTransferCurve.APPLE_LOG, r.logTransferCurve)
        assertEquals(LogColorSpace.AUTO, r.logColorSpace)
        assertEquals(LogTransfer.AUTO, r.logTransfer)
        assertEquals(ProCaptureMode.DIRECT_LOG, r.proCaptureMode)
        assertTrue(r.logEnabled)
        assertEquals(PhotoFormat.DNG, r.photoFormat)
        assertEquals(CaptureFormat.VIDEO, r.captureFormat)
        assertEquals(100, r.videoBitrateMbps)
        assertEquals(FocusControl.TAP, r.focusControl)
        assertTrue(r.tapFocusEnabled)
        assertEquals(0.25f, r.tapFocusU, 0f)
        assertEquals(0.75f, r.tapFocusV, 0f)
        assertEquals(0.5f, r.tapExposureU, 0f)
        assertEquals(0.5f, r.tapExposureV, 0f)
        assertEquals(2.5f, r.focusDiopters, 0f)
        assertFalse(r.focusLocked)
        assertFalse(r.landscapeFocus)
        assertEquals(1.25f, r.lockedFocusDiopters, 0f)
        assertEquals(800, r.iso)
        assertFalse(r.isoAuto)
        assertTrue(r.isoLocked)
        assertEquals(640, r.lockedIso)
        assertEquals(s.exposureTimeNs, r.exposureTimeNs)
        assertFalse(r.shutterAuto)
        assertTrue(r.shutterLocked)
        assertEquals(s.lockedExposureTimeNs, r.lockedExposureTimeNs)
        assertEquals(WbPreset.MANUAL, r.wbPreset)
        assertEquals(4300, r.wbKelvin)
        assertFalse(r.wbAuto)
        assertTrue(r.wbLocked)
        assertEquals(4300, r.lockedWbKelvin)
        assertFalse(r.wbLockFromAuto)
        assertEquals(-1.5f, r.exposureCompensationEv, 0f)
        assertTrue(r.manualEnabled)
        assertTrue(r.histogramEnabled)
        assertTrue(r.zebraEnabled)
        assertTrue(r.peakingEnabled)
        assertTrue(r.falseColorEnabled)
        assertTrue(r.torchEnabled)
        assertEquals(3f, r.zoomRatio, 0f)
    }

    @Test
    fun sLogManualLocksAndAutoSurviveRelaunch() {
        val s = LensSettings().apply {
            baseResolution = Size(1920, 1080)
            aspectRatio = AspectRatio.RATIO_16_9
            fps = 24
            stabilizerMode = StabilizerMode.OIS_ONLY
            rustEisStrength = 40
            videoCodec = VideoCodecChoice.HEVC
            videoBitrateMbps = 0
            focusControl = FocusControl.MANUAL
            focusDiopters = 0.5f
            focusLocked = true
            lockedFocusDiopters = 0.5f
            iso = 100; isoAuto = true; isoLocked = false
            shutterAuto = true; shutterLocked = false
            applyWbPreset(WbPreset.CLOUDY)
            wbLocked = false
            exposureCompensationEv = 0.5f
            syncManualEnabled()
            histogramEnabled = false
            zebraEnabled = false
            peakingEnabled = false
            falseColorEnabled = false
            torchEnabled = false
            zoomRatio = 1f
        }
        val r = roundtrip(s)
        assertEquals(VideoCodecChoice.HEVC, r.videoCodec)
        assertTrue(r.log10Bit)
        assertEquals(0, r.videoBitrateMbps)
        assertEquals(StabilizerMode.OIS_ONLY, r.stabilizerMode)
        assertEquals(40, r.rustEisStrength)
        assertEquals(FocusControl.MANUAL, r.focusControl)
        assertTrue(r.focusLocked)
        assertEquals(0.5f, r.lockedFocusDiopters, 0f)
        assertFalse(r.tapFocusEnabled)
        assertEquals(100, r.iso)
        assertTrue(r.isoAuto)
        assertTrue(r.shutterAuto)
        assertEquals(WbPreset.CLOUDY, r.wbPreset)
        assertEquals(6500, r.wbKelvin)
        assertFalse(r.wbAuto)
        assertEquals(0.5f, r.exposureCompensationEv, 0f)
        assertFalse(r.manualEnabled)
        assertFalse(r.histogramEnabled)
        assertFalse(r.zebraEnabled)
        assertFalse(r.peakingEnabled)
        assertFalse(r.falseColorEnabled)
        assertFalse(r.torchEnabled)
        assertEquals(1f, r.zoomRatio, 0f)
    }

    @Test
    fun encodeCoversEveryPersistedKey() {
        // Removing a key here must be a deliberate,
        // reviewed change, not an accidental reset.
        assertEquals(
            setOf(
                "baseWidth", "baseHeight", "aspectRatio", "fps",
                "stabilizerMode", "rustEisStrength",
                "gyroBiasX", "gyroBiasY", "gyroBiasZ",
                "gyroCalibrated", "manualEnabled", "logEnabled",
                "proCaptureMode", "photoFormat", "log10Bit",
                "logColorSpace", "logTransfer", "logGamut",
                "logTransferCurve", "logPreset", "previewLut",
                "focusControl",
                "focusDiopters", "focusLocked", "landscapeFocus",
                "lockedFocusDiopters", "iso", "isoLocked",
                "lockedIso", "isoAuto", "shutterLocked",
                "lockedExposureTimeNs", "shutterAuto", "wbLocked",
                "lockedWbKelvin", "wbLockFromAuto",
                "exposureTimeNs", "wbPreset", "wbKelvin",
                "wbAuto", "ev", "histogram", "zebra", "peaking",
                "falseColor", "tapFocus", "tapFocusU",
                "tapFocusV", "tapExposureU", "tapExposureV",
                "videoCodec", "bitrateMbps", "captureFormat",
                "torch", "zoomRatio"
            ),
            LensSettingsStore.encode(LensSettings()).keys
        )
    }

    @Test
    fun nothingSavedKeepsFirstInstallDefaults() {
        val s = LensSettings()
        assertFalse(
            LensSettingsStore.decode(emptyMap<String, Any>(), s)
        )
        assertEquals(24, s.fps)
        assertEquals(VideoCodecChoice.HEVC, s.videoCodec)
    }

    @Test
    fun legacyH264MigratesToSLogPreset() {
        val stored = LensSettingsStore.encode(
            LensSettings().apply {
                videoCodec = VideoCodecChoice.H264
                log10Bit = false
            }
        )
        val r = LensSettings()
        assertTrue(LensSettingsStore.decode(stored, r))
        assertEquals(VideoCodecChoice.HEVC, r.videoCodec)
        assertTrue(r.log10Bit)
    }

}
