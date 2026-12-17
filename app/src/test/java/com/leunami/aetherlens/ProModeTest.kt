package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProModeTest {

    @Test
    fun logOnlyInDirectLogMode() {
        assertFalse(ProModeLogic.logEnabledFor(ProCaptureMode.PHOTO))
        assertFalse(ProModeLogic.logEnabledFor(ProCaptureMode.VIDEO))
        assertTrue(ProModeLogic.logEnabledFor(ProCaptureMode.DIRECT_LOG))
    }

    @Test
    fun shutterCapturesPhotoOnlyInPhotoMode() {
        assertTrue(ProModeLogic.shutterCapturesPhoto(ProCaptureMode.PHOTO))
        assertFalse(ProModeLogic.shutterCapturesPhoto(ProCaptureMode.VIDEO))
        assertFalse(ProModeLogic.shutterCapturesPhoto(ProCaptureMode.DIRECT_LOG))
    }

    @Test
    fun storedModeMigrationFromLogToggle() {
        assertEquals(
            ProCaptureMode.DIRECT_LOG,
            ProModeLogic.modeForStored(null, logEnabled = true)
        )
        assertEquals(
            ProCaptureMode.VIDEO,
            ProModeLogic.modeForStored(null, logEnabled = false)
        )
        assertEquals(
            ProCaptureMode.PHOTO,
            ProModeLogic.modeForStored("PHOTO", logEnabled = true)
        )
        // RAW video is a real mode state since 1.1.0.
        assertEquals(
            ProCaptureMode.RAW_VIDEO,
            ProModeLogic.modeForStored("RAW_VIDEO", logEnabled = false)
        )
    }

    @Test
    fun lensChipCyclesZoomSteps() {
        assertEquals(2f, ProModeLogic.nextZoom(1f))
        assertEquals(3f, ProModeLogic.nextZoom(2f))
        assertEquals(5f, ProModeLogic.nextZoom(3f))
        assertEquals(1f, ProModeLogic.nextZoom(5f))
        assertEquals("LENS 1X", ProModeLogic.zoomLabel(1f))
        assertEquals("LENS 5X", ProModeLogic.zoomLabel(5f))
    }

    @Test
    fun jpegSizePrefersLargestAspectMatch() {
        val sizes = listOf(
            4000 to 3000,   // 4:3
            3840 to 2160,   // 16:9
            1920 to 1080,   // 16:9 smaller
            8000 to 6000    // 4:3, 48 MP
        )
        assertEquals(
            3840 to 2160,
            PhotoSizeMath.chooseJpegSize(sizes, 16.0 / 9.0)
        )
        assertEquals(
            8000 to 6000,
            PhotoSizeMath.chooseJpegSize(sizes, 4.0 / 3.0)
        )
    }

    @Test
    fun jpegSizeCapsAtFiftyMegapixels() {
        val sizes = listOf(12000 to 9000, 4000 to 3000) // 108 MP vs 12 MP
        assertEquals(
            4000 to 3000,
            PhotoSizeMath.chooseJpegSize(sizes, 4.0 / 3.0)
        )
    }

    @Test
    fun jpegSizeFallsBackToClosestAspect() {
        val sizes = listOf(4000 to 3000, 3000 to 3000)
        assertEquals(
            4000 to 3000,
            PhotoSizeMath.chooseJpegSize(sizes, 16.0 / 9.0)
        )
        assertNull(PhotoSizeMath.chooseJpegSize(emptyList(), 16.0 / 9.0))
        assertNull(PhotoSizeMath.chooseJpegSize(sizes, 0.0))
    }

    @Test
    fun photoFormatStoredValueMigration() {
        assertEquals(PhotoFormat.DNG, PhotoFormatLogic.fromStored("DNG"))
        assertEquals(PhotoFormat.JPEG, PhotoFormatLogic.fromStored("JPEG"))
        // Missing or unknown stored values fall back to JPEG.
        assertEquals(PhotoFormat.JPEG, PhotoFormatLogic.fromStored(null))
        assertEquals(PhotoFormat.JPEG, PhotoFormatLogic.fromStored("RAW"))
        assertEquals(PhotoFormat.JPEG, PhotoFormatLogic.fromStored(""))
    }

    @Test
    fun rawSizeIsLargestExposedWithoutAspectFilter() {
        val sizes = listOf(
            4000 to 3000,
            8160 to 6144,   // largest sensor readout
            3840 to 2160,   // 16:9 must not win over full RAW
            8000 to 6000
        )
        assertEquals(8160 to 6144, PhotoSizeMath.chooseRawSize(sizes))
        // No megapixel cap for RAW, unlike JPEG.
        assertEquals(
            12000 to 9000,
            PhotoSizeMath.chooseRawSize(listOf(12000 to 9000, 4000 to 3000))
        )
        // Tie on pixels: wider first.
        assertEquals(
            6000 to 4000,
            PhotoSizeMath.chooseRawSize(listOf(4000 to 6000, 6000 to 4000))
        )
        assertNull(PhotoSizeMath.chooseRawSize(emptyList()))
        assertNull(PhotoSizeMath.chooseRawSize(listOf(0 to 3000, -1 to 10)))
    }

    @Test
    fun dngAvailableOnlyWithCapabilityAndRawSize() {
        val sizes = listOf(4000 to 3000)
        assertTrue(PhotoFormatLogic.dngAvailable(true, sizes))
        // Capability without sizes, or sizes without capability:
        // DNG is not offered, never faked.
        assertFalse(PhotoFormatLogic.dngAvailable(true, emptyList()))
        assertFalse(PhotoFormatLogic.dngAvailable(false, sizes))
        assertFalse(PhotoFormatLogic.dngAvailable(false, emptyList()))
        assertFalse(
            PhotoFormatLogic.dngAvailable(true, listOf(0 to 0))
        )
    }

    @Test
    fun captureAllowedNeverSubstitutesJpegForDng() {
        assertTrue(
            PhotoFormatLogic.captureAllowed(PhotoFormat.JPEG, false)
        )
        assertTrue(
            PhotoFormatLogic.captureAllowed(PhotoFormat.JPEG, true)
        )
        assertTrue(
            PhotoFormatLogic.captureAllowed(PhotoFormat.DNG, true)
        )
        assertFalse(
            PhotoFormatLogic.captureAllowed(PhotoFormat.DNG, false)
        )
    }

    @Test
    fun dngExifOrientationConstants() {
        // ExifInterface: NORMAL=1, ROTATE_180=3, ROTATE_90=6,
        // ROTATE_270=8. DngCreator takes these, not degrees.
        assertEquals(1, PhotoFormatLogic.dngExifOrientation(0))
        assertEquals(6, PhotoFormatLogic.dngExifOrientation(90))
        assertEquals(3, PhotoFormatLogic.dngExifOrientation(180))
        assertEquals(8, PhotoFormatLogic.dngExifOrientation(270))
        assertEquals(6, PhotoFormatLogic.dngExifOrientation(450))
        assertEquals(8, PhotoFormatLogic.dngExifOrientation(-90))
    }

    @Test
    fun jpegOrientationMatchesVideoHintConvention() {
        assertEquals(90, PhotoSizeMath.jpegOrientation(90, 0))
        assertEquals(0, PhotoSizeMath.jpegOrientation(90, 90))
        assertEquals(180, PhotoSizeMath.jpegOrientation(90, 270))
        assertEquals(270, PhotoSizeMath.jpegOrientation(270, 0))
    }
}
