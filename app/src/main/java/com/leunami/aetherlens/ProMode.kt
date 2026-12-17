package com.leunami.aetherlens

import kotlin.math.abs

/**
 * Aether Lens Pro capture modes, clean-room layout inspired by
 * observing pro camera apps. Only modes that really work in this
 * build exist as states: PHOTO (JPEG or DNG RAW still), VIDEO
 * (manual video), DIRECT_LOG (the flat LOG pipeline, preview
 * and file, 8-bit or 10-bit HLG10 where the chain is proven),
 * RAW_VIDEO (RAW_SENSOR stream written as a DNG sequence,
 * only where the HAL exposes RAW).
 */
enum class ProCaptureMode(val label: String) {
    PHOTO("PHOTO"),
    VIDEO("VIDEO"),
    DIRECT_LOG("LOG"),
    RAW_VIDEO("RAW VIDEO")
}

object ProModeLogic {
    /** LOG curve is active only in Direct Log mode. */
    fun logEnabledFor(mode: ProCaptureMode): Boolean =
        mode == ProCaptureMode.DIRECT_LOG

    /** The big shutter button captures a still only in Photo mode. */
    fun shutterCapturesPhoto(mode: ProCaptureMode): Boolean =
        mode == ProCaptureMode.PHOTO

    /** Restore/migration: a stored LOG toggle means Direct Log. */
    fun modeForStored(storedName: String?, logEnabled: Boolean): ProCaptureMode =
        ProCaptureMode.values().firstOrNull { it.name == storedName }
            ?: if (logEnabled) ProCaptureMode.DIRECT_LOG else ProCaptureMode.VIDEO

    /** Lens chip cycles the existing digital-crop zoom steps. */
    fun nextZoom(current: Float): Float = when {
        current < 1.5f -> 2f
        current < 2.5f -> 3f
        current < 4f -> 5f
        else -> 1f
    }

    fun zoomLabel(zoom: Float): String =
        "LENS " + if (zoom == zoom.toInt().toFloat()) {
            "${zoom.toInt()}X"
        } else {
            "${zoom}X"
        }
}

/**
 * Pure JPEG still size choice. The still request carries the same
 * center-crop region as preview/video, so the JPEG output aspect
 * must match the crop aspect or the HAL would scale anisotropically.
 * Prefer the largest size whose aspect matches the target within 2%,
 * capped at 50 MP so a huge sensor mode does not stall capture;
 * otherwise the closest aspect, largest first.
 */
object PhotoSizeMath {
    private const val MAX_PIXELS = 50_000_000L

    fun chooseJpegSize(
        sizes: List<Pair<Int, Int>>,
        targetAspect: Double
    ): Pair<Int, Int>? {
        val valid = sizes.filter { it.first > 0 && it.second > 0 }
        if (valid.isEmpty() || targetAspect <= 0.0) return null
        val capped = valid.filter {
            it.first.toLong() * it.second <= MAX_PIXELS
        }.ifEmpty { valid }
        fun aspectError(s: Pair<Int, Int>): Double =
            abs(s.first.toDouble() / s.second - targetAspect) / targetAspect
        val matching = capped.filter { aspectError(it) <= 0.02 }
        if (matching.isNotEmpty()) {
            return matching.maxByOrNull { it.first.toLong() * it.second }
        }
        return capped.minWithOrNull(
            compareBy<Pair<Int, Int>> { aspectError(it) }
                .thenByDescending { it.first.toLong() * it.second }
        )
    }

    /** Same orientation convention as the video orientation hint. */
    fun jpegOrientation(sensorOrientation: Int, deviceOrientation: Int): Int =
        ((sensorOrientation - deviceOrientation) % 360 + 360) % 360

    /**
     * Largest RAW_SENSOR size the HAL exposes, by pixel count,
     * wider first on a tie. No aspect filter and no megapixel
     * cap: a DNG is the sensor readout as exposed, and shrinking
     * or cropping it to the video aspect would not be RAW.
     * Null when the HAL exposes no valid RAW size at all.
     */
    fun chooseRawSize(sizes: List<Pair<Int, Int>>): Pair<Int, Int>? =
        sizes.filter { it.first > 0 && it.second > 0 }
            .maxWithOrNull(
                compareBy<Pair<Int, Int>> { it.first.toLong() * it.second }
                    .thenBy { it.first }
                    .thenBy { it.second }
            )
}

/**
 * Photo still format. DNG is a real RAW_SENSOR capture written
 * with DngCreator, only where the HAL exposes RAW; it is never
 * a renamed JPEG and never silently falls back to JPEG.
 */
enum class PhotoFormat(val label: String) {
    JPEG("JPEG"),
    DNG("DNG RAW")
}

object PhotoFormatLogic {
    /** Unknown or missing stored value means JPEG, the safe default. */
    fun fromStored(storedName: String?): PhotoFormat =
        PhotoFormat.values().firstOrNull { it.name == storedName }
            ?: PhotoFormat.JPEG

    /**
     * DNG is offered only when the HAL both declares the RAW
     * capability and exposes at least one valid RAW_SENSOR size.
     * Either one missing means the option is disabled in the UI
     * and capture fails honestly instead of faking a RAW file.
     */
    fun dngAvailable(
        rawCapability: Boolean,
        rawSizes: List<Pair<Int, Int>>
    ): Boolean =
        rawCapability && PhotoSizeMath.chooseRawSize(rawSizes) != null

    /** JPEG always captures; DNG only where RAW is really exposed. */
    fun captureAllowed(format: PhotoFormat, dngAvailable: Boolean): Boolean =
        format == PhotoFormat.JPEG || dngAvailable

    /**
     * DngCreator.setOrientation takes an ExifInterface orientation
     * constant, not degrees (unlike JPEG_ORIENTATION). Values:
     * ORIENTATION_NORMAL=1, ORIENTATION_ROTATE_180=3,
     * ORIENTATION_ROTATE_90=6, ORIENTATION_ROTATE_270=8.
     */
    fun dngExifOrientation(orientationDegrees: Int): Int =
        when (((orientationDegrees % 360) + 360) % 360) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
}
