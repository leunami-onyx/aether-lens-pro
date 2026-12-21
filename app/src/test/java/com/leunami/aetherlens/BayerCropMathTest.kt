package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BayerCropMathTest {

    @Test
    fun zoom1NoEisIsFullFrame() {
        val r = BayerCropMath.cropRect(
            3840, 2160, 1f, false, 50, 0f, 0f
        )
        assertEquals(BayerCropMath.Rect(0, 0, 3840, 2160), r)
    }

    @Test
    fun zoom2IsCenteredHalf() {
        val r = BayerCropMath.cropRect(
            3840, 2160, 2f, false, 50, 0f, 0f
        )
        assertEquals(1920, r.width)
        assertEquals(1080, r.height)
        assertEquals(960, r.left)
        assertEquals(540, r.top)
    }

    @Test
    fun zoom5StaysInsideAndEven() {
        val r = BayerCropMath.cropRect(
            3840, 2160, 5f, false, 50, 0f, 0f
        )
        assertTrue(r.left % 2 == 0 && r.top % 2 == 0)
        assertTrue(r.width % 2 == 0 && r.height % 2 == 0)
        assertTrue(r.left + r.width <= 3840)
        assertTrue(r.top + r.height <= 2160)
        assertTrue(r.width in 760..776)
    }

    @Test
    fun eisShrinksFixedSizeAndCorrectionOnlyMovesOrigin() {
        val still = BayerCropMath.cropRect(
            3840, 2160, 1f, true, 50, 0f, 0f
        )
        val moved = BayerCropMath.cropRect(
            3840, 2160, 1f, true, 50, 0.01f, -0.01f
        )
        // Strength 50: cropScale 0.91, fixed size.
        assertEquals(3494, still.width)
        assertEquals(still.width, moved.width)
        assertEquals(still.height, moved.height)
        assertTrue(moved.left != still.left)
        assertTrue(moved.top != still.top)
    }

    @Test
    fun eisExtremeCorrectionClampsInside() {
        val r = BayerCropMath.cropRect(
            3840, 2160, 1f, true, 100, 1f, 1f
        )
        assertTrue(r.left >= 0 && r.top >= 0)
        assertTrue(r.left + r.width <= 3840)
        assertTrue(r.top + r.height <= 2160)
        assertTrue(r.left % 2 == 0 && r.top % 2 == 0)
    }

    @Test
    fun zoomAndEisCombine() {
        val r = BayerCropMath.cropRect(
            3840, 2160, 2f, true, 50, 0f, 0f
        )
        // 1920 zoomed, then 0.91 EIS fixed size.
        assertEquals(1747 / 2 * 2, r.width)
        assertTrue(r.left + r.width <= 3840)
        assertTrue(r.top + r.height <= 2160)
    }

    @Test
    fun oddRawSizeFloorsToEven() {
        val r = BayerCropMath.cropRect(
            3839, 2159, 1f, false, 50, 0f, 0f
        )
        assertEquals(3838, r.width)
        assertEquals(2158, r.height)
    }
}
