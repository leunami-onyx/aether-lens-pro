package com.leunami.aetherlens

/**
 * Crop window inside the full-sensor RAW Bayer stream.
 *
 * The HAL request keeps the full sensor readout (a cropped
 * RAW stream is rejected by many HALs), so zoom and Rust EIS
 * are applied where the Bayer frame is demosaiced: the GPU
 * shader maps the output onto this sub-rectangle of the RAW
 * texture. That makes zoom/EIS real in the recorded file and
 * in the recording preview, which share the same shader.
 *
 * Geometry mirrors the HAL crop used by the non-Bayer paths
 * (CameraEngine.recordCropRegion): zoom divides the base
 * size, Rust EIS then takes a fixed smaller size from the
 * strength only and the gyro correction only translates the
 * origin in whole 4px steps. Origin and size are always
 * even, so the CFA parity of the crop is the sensor parity.
 */
object BayerCropMath {

    data class Rect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    )

    fun cropRect(
        rawWidth: Int,
        rawHeight: Int,
        zoom: Float,
        rustEisOn: Boolean,
        rustEisStrength: Int,
        correctionX: Float,
        correctionY: Float
    ): Rect {
        val baseW = (rawWidth / 2 * 2).coerceAtLeast(2)
        val baseH = (rawHeight / 2 * 2).coerceAtLeast(2)
        val (zoomW, zoomH) =
            ZoomMath.zoomedCropSize(baseW, baseH, zoom)
        if (!rustEisOn) {
            val (left, top) = ZoomMath.centeredOrigin(
                0, 0, baseW, baseH, zoomW, zoomH
            )
            return Rect(left, top, zoomW, zoomH)
        }
        // Fixed size from strength only; gyro only translates
        // the origin, edge clamping never changes the size,
        // so a still phone means an exactly still frame.
        val w = RustEisMath.fixedSize(zoomW, rustEisStrength)
            .coerceAtMost(baseW)
        val h = RustEisMath.fixedSize(zoomH, rustEisStrength)
            .coerceAtMost(baseH)
        val (centerLeft, centerTop) = ZoomMath.centeredOrigin(
            0, 0, baseW, baseH, w, h
        )
        val left = RustEisMath.clampedOrigin(
            centerLeft,
            RustEisMath.quantizedShiftPx(correctionX, w),
            baseW, w
        ) / 2 * 2
        val top = RustEisMath.clampedOrigin(
            centerTop,
            RustEisMath.quantizedShiftPx(correctionY, h),
            baseH, h
        ) / 2 * 2
        return Rect(
            left.coerceIn(0, (baseW - w).coerceAtLeast(0)),
            top.coerceIn(0, (baseH - h).coerceAtLeast(0)),
            w, h
        )
    }
}
