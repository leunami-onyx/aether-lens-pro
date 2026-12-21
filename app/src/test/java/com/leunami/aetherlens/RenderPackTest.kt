package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pins RenderEngine.pack code values. Regression guard for
 * the 1.3.27 audit blocker: 10-bit BT.709 limited chroma is
 * centred on 512, not 64 (64 is the luma black / chroma
 * range floor). 8-bit chroma stays centred on 128.
 */
class RenderPackTest {

    // Half-float bit patterns used below.
    private val halfZero = 0x0000.toShort() // 0.0
    private val halfMid = 0x3800.toShort() // 0.5
    private val halfOne = 0x3C00.toShort() // 1.0

    /** RGBA half frame, every pixel the same colour. */
    private fun frame(
        r: Short, g: Short, b: Short, w: Int = 2, h: Int = 2
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(w * h * 4 * 2)
            .order(ByteOrder.nativeOrder())
        val shorts = buf.asShortBuffer()
        repeat(w * h) {
            shorts.put(r); shorts.put(g); shorts.put(b)
            shorts.put(halfOne)
        }
        buf.position(0)
        return buf
    }

    private fun u16le(bytes: ByteArray, byteOff: Int): Int =
        (bytes[byteOff].toInt() and 0xFF) or
            ((bytes[byteOff + 1].toInt() and 0xFF) shl 8)

    @Test
    fun neutralGrayTenBitChromaIs512() {
        val out = RenderEngine.pack(
            frame(halfMid, halfMid, halfMid),
            w = 2, h = 2, yStride = 2, sliceHeight = 2,
            tenBit = true
        )
        // P010: Y plane 2*2 shorts, then one Cb/Cr pair,
        // each code stored shifted left 6 bits.
        assertEquals(502, u16le(out, 0) shr 6) // Y, 64+0.5*876
        assertEquals(512, u16le(out, 8) shr 6) // Cb neutral
        assertEquals(512, u16le(out, 10) shr 6) // Cr neutral
    }

    @Test
    fun neutralGrayEightBitChromaIs128() {
        val out = RenderEngine.pack(
            frame(halfMid, halfMid, halfMid),
            w = 2, h = 2, yStride = 2, sliceHeight = 2,
            tenBit = false
        )
        // NV12: Y plane 2*2 bytes, then Cb, Cr bytes.
        assertEquals(125, out[0].toInt() and 0xFF) // 16+0.5*219
        assertEquals(128, out[4].toInt() and 0xFF)
        assertEquals(128, out[5].toInt() and 0xFF)
    }

    @Test
    fun pureRedTenBitMatchesBt709Limited() {
        val out = RenderEngine.pack(
            frame(halfOne, halfZero, halfZero),
            w = 2, h = 2, yStride = 2, sliceHeight = 2,
            tenBit = true
        )
        assertEquals(250, u16le(out, 0) shr 6) // Y
        assertEquals(409, u16le(out, 8) shr 6) // Cb below centre
        // Cr sits on the 960 ceiling; float rounding may
        // land one code below it, never near the old 64 base.
        val cr = u16le(out, 10) shr 6
        assertTrue("Cr=$cr", cr in 959..960)
    }

    @Test
    fun pureRedEightBitMatchesBt709Limited() {
        val out = RenderEngine.pack(
            frame(halfOne, halfZero, halfZero),
            w = 2, h = 2, yStride = 2, sliceHeight = 2,
            tenBit = false
        )
        assertEquals(62, out[0].toInt() and 0xFF) // Y
        assertEquals(102, out[4].toInt() and 0xFF) // Cb
        val cr = out[5].toInt() and 0xFF
        assertTrue("Cr=$cr", cr in 239..240)
    }

    /**
     * Regression guard for the 1.3.28 audit bug: the
     * encoder reports KEY_STRIDE in bytes, so a P010
     * encoder for width 3840 reports 7680. pack() takes
     * samples; feeding it the byte stride doubled the
     * frame and broke the layout.
     */
    @Test
    fun tenBitByteStrideConvertsToSamples() {
        // Stride byte = 2 * width -> exactly width samples.
        assertEquals(
            3840,
            RenderEngine.encoderStrideSamples(7680, 3840, true)
        )
        // Padded byte stride keeps its padding, in samples.
        assertEquals(
            6, RenderEngine.encoderStrideSamples(12, 4, true)
        )
        // Odd byte stride rounds up, never below width.
        assertEquals(
            5, RenderEngine.encoderStrideSamples(9, 4, true)
        )
        assertEquals(
            4, RenderEngine.encoderStrideSamples(4, 4, true)
        )
        // Missing stride falls back to width.
        assertEquals(
            4, RenderEngine.encoderStrideSamples(null, 4, true)
        )
        // 8-bit NV12: byte = sample, unchanged.
        assertEquals(
            8, RenderEngine.encoderStrideSamples(8, 4, false)
        )
        assertEquals(
            4, RenderEngine.encoderStrideSamples(null, 4, false)
        )
    }

    @Test
    fun tenBitPackWithByteStride2xWidth() {
        val w = 4
        val h = 2
        val stride = RenderEngine.encoderStrideSamples(
            2 * w, w, tenBit = true
        )
        val out = RenderEngine.pack(
            frame(halfMid, halfMid, halfMid, w, h),
            w = w, h = h, yStride = stride, sliceHeight = h,
            tenBit = true
        )
        // Y plane w*h shorts (16 bytes) + one UV row of
        // w shorts (8 bytes). The byte-stride bug produced
        // twice this size.
        assertEquals(24, out.size)
        assertEquals(502, u16le(out, 0) shr 6) // Y row 0
        assertEquals(502, u16le(out, 8) shr 6) // Y row 1
        assertEquals(512, u16le(out, 16) shr 6) // Cb
        assertEquals(512, u16le(out, 18) shr 6) // Cr
    }

    @Test
    fun tenBitPackWithPaddedByteStride() {
        val w = 4
        val h = 2
        // Encoder byte stride 12 = 6 samples: 2 samples of
        // padding after each row of 4.
        val stride = RenderEngine.encoderStrideSamples(
            12, w, tenBit = true
        )
        val out = RenderEngine.pack(
            frame(halfMid, halfMid, halfMid, w, h),
            w = w, h = h, yStride = stride, sliceHeight = h,
            tenBit = true
        )
        // Y plane 6*2 shorts (24 bytes) + UV 6 shorts
        // (12 bytes).
        assertEquals(36, out.size)
        assertEquals(502, u16le(out, 0) shr 6) // Y row 0
        assertEquals(0, u16le(out, 8)) // row 0 padding
        assertEquals(502, u16le(out, 12) shr 6) // Y row 1
        assertEquals(512, u16le(out, 24) shr 6) // Cb
        assertEquals(512, u16le(out, 26) shr 6) // Cr
    }
}
