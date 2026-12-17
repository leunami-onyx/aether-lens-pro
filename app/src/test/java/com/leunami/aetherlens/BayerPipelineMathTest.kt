package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BayerPipelineMathTest {

    // --------------------------------------------------------------
    // CFA pattern
    // --------------------------------------------------------------

    @Test
    fun channelAtMatchesEveryPatternTile() {
        fun tile(p: CfaPattern) = listOf(
            p.channelAt(0, 0), p.channelAt(1, 0),
            p.channelAt(0, 1), p.channelAt(1, 1)
        )
        val r = BayerChannel.R
        val g = BayerChannel.G
        val b = BayerChannel.B
        assertEquals(listOf(r, g, g, b), tile(CfaPattern.RGGB))
        assertEquals(listOf(b, g, g, r), tile(CfaPattern.BGGR))
        assertEquals(listOf(g, r, b, g), tile(CfaPattern.GRBG))
        assertEquals(listOf(g, b, r, g), tile(CfaPattern.GBRG))
    }

    @Test
    fun channelAtRepeatsAndWrapsNegativeCoordinates() {
        val p = CfaPattern.RGGB
        assertEquals(BayerChannel.R, p.channelAt(4, 6))
        assertEquals(BayerChannel.B, p.channelAt(5, 7))
        // Floor-mod wrap: (-1, 0) is the G left of the R origin.
        assertEquals(BayerChannel.G, p.channelAt(-1, 0))
        assertEquals(BayerChannel.G, p.channelAt(0, -1))
        assertEquals(BayerChannel.B, p.channelAt(-1, -1))
        assertEquals(BayerChannel.R, p.channelAt(-2, -4))
    }

    @Test
    fun everyPatternHasTwoGreensOneRedOneBlue() {
        for (p in CfaPattern.entries) {
            val tile = (0..1).flatMap { y ->
                (0..1).map { x -> p.channelAt(x, y) }
            }
            assertEquals(2, tile.count { it == BayerChannel.G })
            assertEquals(1, tile.count { it == BayerChannel.R })
            assertEquals(1, tile.count { it == BayerChannel.B })
        }
    }

    @Test
    fun shiftedPatternFollowsCropOffsetParity() {
        assertEquals(CfaPattern.RGGB, CfaPattern.RGGB.shifted(0, 0))
        assertEquals(CfaPattern.RGGB, CfaPattern.RGGB.shifted(2, 4))
        assertEquals(CfaPattern.GRBG, CfaPattern.RGGB.shifted(1, 0))
        assertEquals(CfaPattern.GBRG, CfaPattern.RGGB.shifted(0, 1))
        assertEquals(CfaPattern.BGGR, CfaPattern.RGGB.shifted(1, 1))
        assertEquals(CfaPattern.GRBG, CfaPattern.RGGB.shifted(-1, 0))
        assertEquals(CfaPattern.RGGB, CfaPattern.BGGR.shifted(1, 1))
        // Shifting by (1, 0) twice returns the original pattern.
        for (p in CfaPattern.entries) {
            assertEquals(p, p.shifted(1, 0).shifted(1, 0))
            assertEquals(p, p.shifted(3, 5).shifted(1, 1))
        }
    }

    @Test
    fun camera2ArrangementMappingRejectsNonBayer() {
        assertEquals(CfaPattern.RGGB,
            CfaPattern.fromCamera2Arrangement(0))
        assertEquals(CfaPattern.GRBG,
            CfaPattern.fromCamera2Arrangement(1))
        assertEquals(CfaPattern.GBRG,
            CfaPattern.fromCamera2Arrangement(2))
        assertEquals(CfaPattern.BGGR,
            CfaPattern.fromCamera2Arrangement(3))
        // RGB, MONO, NIR and junk are not Bayer mosaics.
        for (v in listOf(4, 5, 6, -1, 99)) {
            assertNull(CfaPattern.fromCamera2Arrangement(v))
        }
    }

    // --------------------------------------------------------------
    // Black/white normalization
    // --------------------------------------------------------------

    @Test
    fun normalizeSampleEndpointsMidpointAndClamp() {
        // 10-bit sensor, black 64, white 1023.
        assertEquals(0.0,
            BayerPipelineMath.normalizeSample(64, 64, 1023), 0.0)
        assertEquals(1.0,
            BayerPipelineMath.normalizeSample(1023, 64, 1023), 0.0)
        assertEquals(0.5,
            BayerPipelineMath.normalizeSample(543, 64, 1022), 1e-9)
        assertEquals(0.0,
            BayerPipelineMath.normalizeSample(0, 64, 1023), 0.0)
        assertEquals(1.0,
            BayerPipelineMath.normalizeSample(4095, 64, 1023), 0.0)
    }

    @Test
    fun normalizeSampleDegenerateRangeIsZeroNotNaN() {
        assertEquals(0.0,
            BayerPipelineMath.normalizeSample(500, 500, 500), 0.0)
        assertEquals(0.0,
            BayerPipelineMath.normalizeSample(500, 600, 500), 0.0)
        assertEquals(0.0, BayerPipelineMath.normalizeSample(
            500, Double.NaN, 1023.0), 0.0)
        assertEquals(0.0, BayerPipelineMath.normalizeSample(
            500, 64.0, Double.NaN), 0.0)
    }

    @Test
    fun normalizeFrameScalarAndPerPhotositeBlackLevels() {
        val raw = intArrayOf(200, 200, 200, 200)
        val scalar = BayerPipelineMath.normalizeFrame(
            raw, 2, 2, blackLevel = 100, whiteLevel = 300)
        assertTrue(scalar.all { abs(it - 0.5) < 1e-9 })

        // 2x2 black pattern in (0,0),(1,0),(0,1),(1,1) order.
        val patterned = BayerPipelineMath.normalizeFrame(
            raw, 2, 2,
            blackLevels2x2 = doubleArrayOf(0.0, 100.0, 150.0, 50.0),
            whiteLevel = 300)
        assertEquals(200.0 / 300.0, patterned[0], 1e-9)
        assertEquals(0.5, patterned[1], 1e-9)
        assertEquals(50.0 / 150.0, patterned[2], 1e-9)
        assertEquals(0.6, patterned[3], 1e-9)
    }

    @Test
    fun normalizeFrameRejectsBadShapes() {
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.normalizeFrame(
                intArrayOf(1, 2, 3), 2, 2, 0, 1023)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.normalizeFrame(
                intArrayOf(), 0, 2, 0, 1023)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.normalizeFrame(
                intArrayOf(1, 2, 3, 4), 2, 2,
                doubleArrayOf(0.0, 0.0, 0.0), 1023)
        }
    }

    // --------------------------------------------------------------
    // Bilinear demosaic
    // --------------------------------------------------------------

    @Test
    fun demosaicConstantPlaneIsConstantColor() {
        for (pattern in CfaPattern.entries) {
            val raw = IntArray(6 * 4) { 512 }
            val rgb = BayerPipelineMath.demosaicBilinear(
                raw, 6, 4, pattern, blackLevel = 0, whiteLevel = 1024)
            assertEquals(6 * 4 * 3, rgb.size)
            assertTrue(rgb.all { abs(it - 0.5) < 1e-9 })
        }
        val black = BayerPipelineMath.demosaicBilinear(
            IntArray(4) { 64 }, 2, 2, CfaPattern.RGGB, 64, 1023)
        assertTrue(black.all { it == 0.0 })
        val white = BayerPipelineMath.demosaicBilinear(
            IntArray(4) { 1023 }, 2, 2, CfaPattern.RGGB, 64, 1023)
        assertTrue(white.all { it == 1.0 })
    }

    @Test
    fun demosaicLinearFieldReproducesInteriorAndAveragesEdges() {
        // Value = x + 10y, a linear field bilinear must
        // reproduce exactly in the interior.
        val plane = DoubleArray(16) { i -> (i % 4) + 10.0 * (i / 4) }
        val rgb = BayerPipelineMath.demosaicBilinearNormalized(
            plane, 4, 4, CfaPattern.RGGB)
        fun px(x: Int, y: Int) =
            Triple(rgb[(y * 4 + x) * 3],
                rgb[(y * 4 + x) * 3 + 1],
                rgb[(y * 4 + x) * 3 + 2])
        // Interior B site (1,1) and G site (2,1): exact field.
        assertEquals(Triple(11.0, 11.0, 11.0), px(1, 1))
        assertEquals(Triple(12.0, 12.0, 12.0), px(2, 1))
        // Corner R site (0,0): G from (1,0),(0,1); B from (1,1).
        assertEquals(Triple(0.0, 5.5, 11.0), px(0, 0))
        // Top-edge G site (1,0): R from (0,0),(2,0); B from
        // (0,1),(2,1).
        assertEquals(Triple(1.0, 1.0, 11.0), px(1, 0))
        // Corner B site (3,3): G from (2,3),(3,2); R from (2,2).
        assertEquals(Triple(22.0, 27.5, 33.0), px(3, 3))
    }

    @Test
    fun demosaicKeepsSampledChannelExact() {
        // A single hot red photosite must stay full red at its
        // own pixel and bleed only into neighbors' red channel.
        val raw = intArrayOf(1023, 0, 0, 0)
        val rgb = BayerPipelineMath.demosaicBilinear(
            raw, 2, 2, CfaPattern.RGGB, blackLevel = 0,
            whiteLevel = 1023)
        assertEquals(1.0, rgb[0], 0.0)          // R at (0,0)
        assertEquals(0.0, rgb[1], 0.0)          // G at (0,0)
        assertEquals(0.0, rgb[2], 0.0)          // B at (0,0)
        // B site (1,1) interpolates R from the hot photosite.
        assertEquals(1.0, rgb[(1 * 2 + 1) * 3], 0.0)
        assertEquals(0.0, rgb[(1 * 2 + 1) * 3 + 2], 0.0)
    }

    @Test
    fun demosaicSinglePixelIsGrayAndArgbPacks() {
        val rgb = BayerPipelineMath.demosaicBilinear(
            intArrayOf(500), 1, 1, CfaPattern.BGGR, 0, 1000)
        assertEquals(listOf(0.5, 0.5, 0.5), rgb.toList())

        val argb = BayerPipelineMath.demosaicBilinearArgb(
            intArrayOf(1023, 0, 0, 0), 2, 2, CfaPattern.RGGB,
            blackLevel = 0, whiteLevel = 1023)
        assertEquals(4, argb.size)
        assertEquals(0xFFFF0000.toInt(), argb[0])
        assertTrue(argb.all { (it ushr 24) == 0xFF })
    }

    @Test
    fun demosaicRejectsBadShapes() {
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.demosaicBilinear(
                intArrayOf(1, 2, 3), 2, 2, CfaPattern.RGGB, 0, 1023)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.demosaicBilinearNormalized(
                DoubleArray(4), 2, 0, CfaPattern.RGGB)
        }
    }

    // --------------------------------------------------------------
    // LOG curve
    // --------------------------------------------------------------

    @Test
    fun logCurveEndpointsKnownValuesAndMonotonic() {
        assertEquals(0.0, BayerPipelineMath.logCurve(0.0), 0.0)
        assertEquals(1.0, BayerPipelineMath.logCurve(1.0), 1e-12)
        // Rust direct_log_curve anchors at 12 stops.
        assertEquals(0.4492166,
            BayerPipelineMath.logCurve(0.01), 1e-6)
        assertEquals(0.7939727,
            BayerPipelineMath.logCurve(0.18), 1e-6)
        assertEquals(0.9166960,
            BayerPipelineMath.logCurve(0.5), 1e-6)
        var prev = BayerPipelineMath.logCurve(0.0)
        for (i in 1..100) {
            val y = BayerPipelineMath.logCurve(i / 100.0)
            assertTrue(y > prev)
            prev = y
        }
        // Shadows are lifted far above linear.
        assertTrue(BayerPipelineMath.logCurve(0.01) > 0.4)
    }

    @Test
    fun logCurveClampsInputsAndStops() {
        assertEquals(0.0, BayerPipelineMath.logCurve(-1.0), 0.0)
        assertEquals(1.0, BayerPipelineMath.logCurve(2.0), 1e-12)
        assertEquals(0.0, BayerPipelineMath.logCurve(Double.NaN), 0.0)
        assertEquals(
            BayerPipelineMath.logCurve(0.18, 1.0),
            BayerPipelineMath.logCurve(0.18, 0.0), 0.0)
        assertEquals(
            BayerPipelineMath.logCurve(0.18, 16.0),
            BayerPipelineMath.logCurve(0.18, 99.0), 0.0)
        // More stops, flatter curve, higher midtone.
        assertTrue(BayerPipelineMath.logCurve(0.18, 14.0) >
            BayerPipelineMath.logCurve(0.18, 8.0))
    }

    @Test
    fun inverseLogCurveRoundTrips() {
        assertEquals(0.0, BayerPipelineMath.inverseLogCurve(0.0), 0.0)
        assertEquals(1.0,
            BayerPipelineMath.inverseLogCurve(1.0), 1e-12)
        for (stops in listOf(8.0, 12.0, 14.0)) {
            for (x in listOf(0.001, 0.01, 0.18, 0.5, 0.9)) {
                val roundTrip = BayerPipelineMath.inverseLogCurve(
                    BayerPipelineMath.logCurve(x, stops), stops)
                assertEquals(x, roundTrip, 1e-9)
            }
        }
    }

    // --------------------------------------------------------------
    // BT.2020 YCbCr 10-bit limited
    // --------------------------------------------------------------

    @Test
    fun bt2020KnownColors() {
        fun conv(r: Double, g: Double, b: Double) =
            BayerPipelineMath.rgbToBt2020YCbCr10(r, g, b)
        assertEquals(YCbCr10(64, 512, 512), conv(0.0, 0.0, 0.0))
        assertEquals(YCbCr10(940, 512, 512), conv(1.0, 1.0, 1.0))
        assertEquals(YCbCr10(502, 512, 512), conv(0.5, 0.5, 0.5))
        assertEquals(YCbCr10(294, 387, 960), conv(1.0, 0.0, 0.0))
        assertEquals(YCbCr10(658, 189, 100), conv(0.0, 1.0, 0.0))
        assertEquals(YCbCr10(116, 960, 476), conv(0.0, 0.0, 1.0))
        assertEquals(YCbCr10(625, 397, 609), conv(0.8, 0.6, 0.4))
    }

    @Test
    fun bt2020CoefficientsSumToOneAndGrayIsNeutral() {
        assertEquals(1.0, BayerPipelineMath.BT2020_KR +
            BayerPipelineMath.BT2020_KG +
            BayerPipelineMath.BT2020_KB, 1e-9)
        for (v in listOf(0.0, 0.18, 0.5, 0.75, 1.0)) {
            val c = BayerPipelineMath.rgbToBt2020YCbCr10(v, v, v)
            assertEquals(512, c.cb)
            assertEquals(512, c.cr)
        }
    }

    @Test
    fun bt2020ClampsAndCodesStayInLimitedRange() {
        assertEquals(YCbCr10(940, 512, 512),
            BayerPipelineMath.rgbToBt2020YCbCr10(2.0, 2.0, 2.0))
        assertEquals(YCbCr10(64, 512, 512),
            BayerPipelineMath.rgbToBt2020YCbCr10(-1.0, -1.0, -1.0))
        assertEquals(YCbCr10(64, 512, 512),
            BayerPipelineMath.rgbToBt2020YCbCr10(
                Double.NaN, Double.NaN, Double.NaN))
        for (i in 0..20) {
            for (j in 0..20) {
                val c = BayerPipelineMath.rgbToBt2020YCbCr10(
                    i / 20.0, j / 20.0, (20 - i) / 20.0)
                assertTrue(c.y in 64..940)
                assertTrue(c.cb in 64..960)
                assertTrue(c.cr in 64..960)
            }
        }
        assertEquals(64, BayerPipelineMath.lumaCode(0.0))
        assertEquals(940, BayerPipelineMath.lumaCode(1.0))
        assertEquals(64, BayerPipelineMath.chromaCode(-0.5))
        assertEquals(512, BayerPipelineMath.chromaCode(0.0))
        assertEquals(960, BayerPipelineMath.chromaCode(0.5))
        assertEquals(960, BayerPipelineMath.chromaCode(5.0))
    }

    @Test
    fun lumaCodeWithinOneOfRustMirroredP010Code() {
        // P010Math.code truncates to mirror Rust; lumaCode
        // rounds. They must never disagree by more than 1.
        for (i in 0..1000) {
            val v = i / 1000.0
            val diff = abs(BayerPipelineMath.lumaCode(v) -
                P010Math.code(v))
            assertTrue(diff <= 1)
        }
    }

    // --------------------------------------------------------------
    // P010 layout
    // --------------------------------------------------------------

    @Test
    fun p010TightLayout() {
        val layout = BayerPipelineMath.p010Layout(2560, 1440)
        assertEquals(1280, layout.chromaWidth)
        assertEquals(720, layout.chromaHeight)
        assertEquals(5120, layout.yStrideBytes)
        assertEquals(5120, layout.uvStrideBytes)
        assertEquals(7_372_800L, layout.yPlaneBytes)
        assertEquals(3_686_400L, layout.uvPlaneBytes)
        assertEquals(layout.yPlaneBytes, layout.uvOffsetBytes)
        assertEquals(11_059_200L, layout.totalBytes)
    }

    @Test
    fun p010TightTotalIsThreeBytesPerPixel() {
        for ((w, h) in listOf(1920 to 1080, 1280 to 720,
            854 to 480, 2 to 2)) {
            val layout = BayerPipelineMath.p010Layout(w, h)
            assertEquals(3L * w * h, layout.totalBytes)
            assertEquals(w * 2, layout.yStrideBytes)
        }
    }

    @Test
    fun p010StrideAlignmentPadsRows() {
        // 854 wide: tight row 1708 bytes, 64-aligned is 1728.
        val layout = BayerPipelineMath.p010Layout(
            854, 480, strideAlignmentBytes = 64)
        assertEquals(1728, layout.yStrideBytes)
        assertEquals(1728, layout.uvStrideBytes)
        assertEquals(1728L * 480, layout.yPlaneBytes)
        assertEquals(1728L * 240, layout.uvPlaneBytes)
        assertEquals(1728L * 720, layout.totalBytes)
        // Alignment that already divides the row adds nothing.
        val aligned = BayerPipelineMath.p010Layout(
            1920, 1080, strideAlignmentBytes = 64)
        assertEquals(3840, aligned.yStrideBytes)
    }

    @Test
    fun p010RejectsOddOrInvalidSizes() {
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.p010Layout(1921, 1080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.p010Layout(1920, 1079)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.p010Layout(0, 1080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.p010Layout(1920, 1080, 0)
        }
    }

    @Test
    fun p010PackUnpackRoundTripsAndIgnoresLowBits() {
        for (code in listOf(0, 64, 512, 940, 960, 1023)) {
            assertEquals(code, BayerPipelineMath.unpackP010Code(
                BayerPipelineMath.packP010Code(code)))
        }
        assertEquals(940 shl 6, BayerPipelineMath.packP010Code(940))
        assertEquals(940, BayerPipelineMath.unpackP010Code(
            (940 shl 6) or 0x3F))
        // Out-of-range codes clamp instead of wrapping.
        assertEquals(1023, BayerPipelineMath.unpackP010Code(
            BayerPipelineMath.packP010Code(5000)))
        assertEquals(0, BayerPipelineMath.unpackP010Code(
            BayerPipelineMath.packP010Code(-5)))
    }

    // --------------------------------------------------------------
    // Buffer budget verdict
    // --------------------------------------------------------------

    @Test
    fun bufferVerdictMirrorsRustQueueCodes() {
        // With an ample byte budget the verdict must match
        // RawVideoMath.queueVerdict (the Rust mirror) exactly.
        for (depth in 0..6) {
            for (free in listOf(0L, 511L, 512L, 4096L)) {
                assertEquals(
                    RawVideoMath.queueVerdict(depth, 4, free),
                    BayerPipelineMath.bufferBudgetVerdict(
                        queueDepth = depth, maxQueue = 4,
                        inFlightBytes = 0L, nextFrameBytes = 1L,
                        budgetBytes = Long.MAX_VALUE / 2,
                        freeStorageMb = free))
            }
        }
        assertEquals(0, BayerPipelineMath.VERDICT_ACCEPT)
        assertEquals(1, BayerPipelineMath.VERDICT_DROP)
    }

    @Test
    fun bufferBudgetDropsOnlyWhenFrameWouldExceedBudget() {
        fun reason(inFlight: Long, next: Long, budget: Long) =
            BayerPipelineMath.bufferBudgetReason(
                queueDepth = 0, maxQueue = 8,
                inFlightBytes = inFlight, nextFrameBytes = next,
                budgetBytes = budget, freeStorageMb = 4096)
        // Exact fit is accepted; one byte over drops.
        assertEquals(BufferVerdictReason.ACCEPT,
            reason(900, 100, 1000))
        assertEquals(BufferVerdictReason.BUDGET_EXCEEDED,
            reason(901, 100, 1000))
        assertEquals(BufferVerdictReason.BUDGET_EXCEEDED,
            reason(0, 1001, 1000))
        assertEquals(BufferVerdictReason.ACCEPT,
            reason(0, 0, 0))
        // Negative byte counts count as zero.
        assertEquals(BufferVerdictReason.ACCEPT,
            reason(-500, 100, 1000))
    }

    @Test
    fun bufferBudgetReasonPrecedenceMatchesRustOrder() {
        // Low storage beats a full queue and a blown budget.
        assertEquals(BufferVerdictReason.LOW_STORAGE,
            BayerPipelineMath.bufferBudgetReason(
                queueDepth = 99, maxQueue = 4,
                inFlightBytes = 10_000, nextFrameBytes = 10_000,
                budgetBytes = 1, freeStorageMb = 511))
        // A full queue beats a blown budget.
        assertEquals(BufferVerdictReason.QUEUE_FULL,
            BayerPipelineMath.bufferBudgetReason(
                queueDepth = 4, maxQueue = 4,
                inFlightBytes = 10_000, nextFrameBytes = 10_000,
                budgetBytes = 1, freeStorageMb = 512))
        // Zero queue capacity accepts nothing.
        assertEquals(BayerPipelineMath.VERDICT_DROP,
            BayerPipelineMath.bufferBudgetVerdict(
                queueDepth = 0, maxQueue = 0,
                inFlightBytes = 0, nextFrameBytes = 0,
                budgetBytes = 1000, freeStorageMb = 4096))
    }

    @Test
    fun bayerFrameBytesAndBuffersWithinBudget() {
        // 3840x2160 RAW10 packed is about 10.4 MB.
        assertEquals(10_368_000L,
            BayerPipelineMath.bayerFrameBytes(3840, 2160, 10))
        assertEquals(4_147_200L,
            BayerPipelineMath.bayerFrameBytes(1920, 1080, 16))
        assertEquals(3_110_400L,
            BayerPipelineMath.bayerFrameBytes(1920, 1080, 12))
        // Odd bit counts round up to whole bytes.
        assertEquals(12L, BayerPipelineMath.bayerFrameBytes(3, 3, 10))
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.bayerFrameBytes(0, 1080, 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.bayerFrameBytes(1920, 1080, 0)
        }

        assertEquals(10, BayerPipelineMath.buffersWithinBudget(
            frameBytes = 100, budgetBytes = 1000))
        assertEquals(9, BayerPipelineMath.buffersWithinBudget(
            frameBytes = 100, budgetBytes = 999))
        assertEquals(0, BayerPipelineMath.buffersWithinBudget(
            frameBytes = 100, budgetBytes = 99))
        assertEquals(0, BayerPipelineMath.buffersWithinBudget(
            frameBytes = 0, budgetBytes = 1000))
        assertEquals(0, BayerPipelineMath.buffersWithinBudget(
            frameBytes = 100, budgetBytes = 0))
    }

    // --------------------------------------------------------------
    // Metadata timestamp matching
    // --------------------------------------------------------------

    @Test
    fun nearestTimestampExactAndClosest() {
        val stamps = longArrayOf(100, 200, 300)
        assertEquals(1, BayerPipelineMath.nearestTimestampIndex(
            stamps, 200))
        assertEquals(0, BayerPipelineMath.nearestTimestampIndex(
            stamps, 140))
        assertEquals(1, BayerPipelineMath.nearestTimestampIndex(
            stamps, 160))
        assertEquals(2, BayerPipelineMath.nearestTimestampIndex(
            stamps, 10_000))
        assertEquals(0, BayerPipelineMath.nearestTimestampIndex(
            stamps, -10_000))
        // Unsorted input still matches by value, not position.
        val shuffled = longArrayOf(300, 100, 200)
        assertEquals(2, BayerPipelineMath.nearestTimestampIndex(
            shuffled, 210))
    }

    @Test
    fun nearestTimestampTieGoesToEarlierThenLowerIndex() {
        // Equidistant: the earlier timestamp wins even when it
        // sits at the higher index.
        val match = BayerPipelineMath.matchNearestTimestamp(
            longArrayOf(110, 90), targetNs = 100)
        assertEquals(1, match?.index)
        assertEquals(90L, match?.timestampNs)
        assertEquals(-10L, match?.deltaNs)
        // Identical timestamps: lower index wins.
        assertEquals(0, BayerPipelineMath.nearestTimestampIndex(
            longArrayOf(100, 100), 100))
        // Signed delta reports direction.
        assertEquals(30L, BayerPipelineMath.matchNearestTimestamp(
            longArrayOf(130), 100)?.deltaNs)
    }

    @Test
    fun nearestTimestampRespectsMaxDelta() {
        val stamps = longArrayOf(100, 200)
        // Boundary is inclusive.
        assertEquals(0, BayerPipelineMath.nearestTimestampIndex(
            stamps, 150, maxDeltaNs = 50))
        assertEquals(-1, BayerPipelineMath.nearestTimestampIndex(
            stamps, 150, maxDeltaNs = 49))
        assertNull(BayerPipelineMath.matchNearestTimestamp(
            stamps, 150, maxDeltaNs = -1))
        assertEquals(-1, BayerPipelineMath.nearestTimestampIndex(
            longArrayOf(), 100))
        assertNull(BayerPipelineMath.matchNearestTimestamp(
            longArrayOf(), 100))
    }

    @Test
    fun nearestTimestampExtremeValuesDoNotOverflow() {
        val match = BayerPipelineMath.matchNearestTimestamp(
            longArrayOf(Long.MAX_VALUE),
            targetNs = Long.MIN_VALUE)
        assertEquals(0, match?.index)
        assertEquals(Long.MAX_VALUE, match?.deltaNs)
        // The nearer of two extremes still wins.
        assertEquals(1, BayerPipelineMath.nearestTimestampIndex(
            longArrayOf(Long.MAX_VALUE, Long.MIN_VALUE + 10),
            targetNs = Long.MIN_VALUE))
    }

    @Test
    fun nearestByTimestampPairsObjects() {
        val frames = listOf("a" to 100L, "b" to 200L, "c" to 300L)
        assertEquals("b" to 200L,
            BayerPipelineMath.nearestByTimestamp(
                frames, targetNs = 240) { it.second })
        assertNull(BayerPipelineMath.nearestByTimestamp(
            frames, targetNs = 240, maxDeltaNs = 10) { it.second })
        assertNull(BayerPipelineMath.nearestByTimestamp(
            emptyList<Pair<String, Long>>(), targetNs = 0) {
            it.second
        })
    }

    // --------------------------------------------------------------
    // Frame drop counting
    // --------------------------------------------------------------

    @Test
    fun expectedIntervalNsForCommonRates() {
        assertEquals(33_333_333L,
            BayerPipelineMath.expectedIntervalNs(30.0))
        assertEquals(41_666_667L,
            BayerPipelineMath.expectedIntervalNs(24.0))
        assertEquals(16_666_667L,
            BayerPipelineMath.expectedIntervalNs(60.0))
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.expectedIntervalNs(0.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.expectedIntervalNs(Double.NaN)
        }
    }

    @Test
    fun droppedBetweenRoundsGapToWholeIntervals() {
        fun drops(gap: Long) =
            BayerPipelineMath.droppedBetween(0L, gap, 100L)
        assertEquals(0L, drops(0))
        assertEquals(0L, drops(100))
        assertEquals(0L, drops(149))  // jitter, not loss
        assertEquals(1L, drops(150))  // 1.5 intervals rounds up
        assertEquals(1L, drops(200))
        assertEquals(2L, drops(300))
        assertEquals(9L, drops(1000))
        // Non-advancing timestamps infer no drops here.
        assertEquals(0L,
            BayerPipelineMath.droppedBetween(500L, 400L, 100L))
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.droppedBetween(0L, 100L, 0L)
        }
    }

    @Test
    fun frameDropCounterCountsGaps() {
        val counter = FrameDropCounter(expectedIntervalNs = 100)
        assertEquals(0L, counter.onFrame(0))
        assertEquals(0L, counter.onFrame(100))
        assertEquals(0L, counter.onFrame(200))
        assertEquals(2L, counter.onFrame(500))
        assertEquals(0L, counter.onFrame(600))
        val stats = counter.stats()
        assertEquals(5L, stats.received)
        assertEquals(2L, stats.dropped)
        assertEquals(0L, stats.nonMonotonic)
        assertEquals(600L, stats.lastTimestampNs)
        assertEquals(7L, stats.expected)
        assertEquals(2.0 / 7.0, stats.dropRate, 1e-9)
    }

    @Test
    fun frameDropCounterJitterIsNotLoss() {
        val counter = FrameDropCounter(expectedIntervalNs = 100)
        counter.onFrame(0)
        counter.onFrame(140)
        counter.onFrame(260)
        counter.onFrame(390)
        assertEquals(0L, counter.stats().dropped)
        assertEquals(4L, counter.stats().received)
    }

    @Test
    fun frameDropCounterDuplicatesDoNotManufactureDrops() {
        val counter = FrameDropCounter(expectedIntervalNs = 100)
        counter.onFrame(0)
        counter.onFrame(100)
        assertEquals(0L, counter.onFrame(100))  // duplicate
        assertEquals(0L, counter.onFrame(50))   // out of order
        // Reference time stayed at 100, so 200 is on time.
        assertEquals(0L, counter.onFrame(200))
        val stats = counter.stats()
        assertEquals(5L, stats.received)
        assertEquals(0L, stats.dropped)
        assertEquals(2L, stats.nonMonotonic)
        assertEquals(200L, stats.lastTimestampNs)
    }

    @Test
    fun frameDropCounterResetAndEmptyStats() {
        val counter = FrameDropCounter(expectedIntervalNs = 100)
        val empty = counter.stats()
        assertEquals(0L, empty.received)
        assertEquals(0L, empty.expected)
        assertEquals(0.0, empty.dropRate, 0.0)
        assertNull(empty.lastTimestampNs)

        counter.onFrame(0)
        counter.onFrame(300)
        assertEquals(0.5, counter.stats().dropRate, 1e-9)
        counter.reset()
        assertEquals(0L, counter.stats().received)
        assertEquals(0L, counter.stats().dropped)
        // After reset the next frame is a fresh first frame.
        assertEquals(0L, counter.onFrame(10_000))
        assertThrows(IllegalArgumentException::class.java) {
            FrameDropCounter(expectedIntervalNs = 0)
        }
    }

    // --------------------------------------------------------------
    // Output size choice
    // --------------------------------------------------------------

    @Test
    fun outputSizeCapsLongSideAt2560EvenDims() {
        fun out(w: Int, h: Int) =
            BayerPipelineMath.outputSizeFor(w, h)
        assertEquals(2560 to 1920, out(4096, 3072))
        assertEquals(2560 to 1440, out(3840, 2160))
        assertEquals(1920 to 2560, out(3072, 4096))  // portrait
        assertEquals(2560 to 1440, out(2560, 1440))  // at cap
        assertEquals(1920 to 1080, out(1920, 1080))  // under cap
        assertEquals(2560 to 2560, out(8000, 8000))
    }

    @Test
    fun outputSizeNeverUpscalesAndForcesEven() {
        fun out(w: Int, h: Int) =
            BayerPipelineMath.outputSizeFor(w, h)
        assertEquals(1280 to 720, out(1280, 720))
        // Odd native dims floor to even, never above source.
        assertEquals(2558 to 1438, out(2559, 1439))
        assertEquals(1918 to 1078, out(1919, 1079))
        // Degenerate sizes still yield valid even dims.
        assertEquals(2 to 2, out(1, 1))
        assertEquals(2 to 2560, out(3, 10_000))
        // Custom cap.
        assertEquals(1280 to 720,
            BayerPipelineMath.outputSizeFor(3840, 2160, 1280))
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.outputSizeFor(0, 1080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BayerPipelineMath.outputSizeFor(1920, 1080, 1)
        }
    }

    @Test
    fun outputSizeAlwaysEvenAndWithinCap() {
        val raws = listOf(
            8192 to 6144, 4096 to 2160, 4000 to 3000,
            3264 to 2448, 2560 to 1440, 2048 to 1536,
            1920 to 1080, 1440 to 1080, 1080 to 1920,
            4032 to 3024, 5312 to 2988
        )
        for ((w, h) in raws) {
            val (ow, oh) = BayerPipelineMath.outputSizeFor(w, h)
            assertTrue(ow % 2 == 0 && oh % 2 == 0)
            assertTrue(maxOf(ow, oh) <= 2560)
            assertTrue(ow <= w && oh <= h)
            // Aspect preserved within rounding to even dims.
            val srcAspect = w.toDouble() / h
            val outAspect = ow.toDouble() / oh
            assertTrue(abs(srcAspect - outAspect) < 0.01)
        }
    }

    @Test
    fun chooseOutputSizePicksMostOutputPixels() {
        // Full-sensor RAW scaled to the cap beats a smaller
        // native size.
        assertEquals(2560 to 1920,
            BayerPipelineMath.chooseOutputSize(
                listOf(1920 to 1440, 4096 to 3072)))
        // Under the cap, the largest native size wins.
        assertEquals(1920 to 1080,
            BayerPipelineMath.chooseOutputSize(
                listOf(1280 to 720, 1920 to 1080, 640 to 480)))
        // Invalid entries are ignored, not fatal.
        assertEquals(1920 to 1080,
            BayerPipelineMath.chooseOutputSize(
                listOf(0 to 0, -1 to 1080, 1920 to 1080)))
        // Tie on output pixels: first in the list wins.
        assertEquals(2560 to 1440,
            BayerPipelineMath.chooseOutputSize(
                listOf(2560 to 1440, 1440 to 2560)))
        // Custom cap applies to the choice too.
        assertEquals(1280 to 960,
            BayerPipelineMath.chooseOutputSize(
                listOf(4096 to 3072, 1920 to 1080),
                maxLongSide = 1280))
    }

    @Test
    fun chooseOutputSizeNullWhenNothingValid() {
        assertNull(BayerPipelineMath.chooseOutputSize(emptyList()))
        assertNull(BayerPipelineMath.chooseOutputSize(
            listOf(0 to 0, -1920 to 1080)))
    }
}
