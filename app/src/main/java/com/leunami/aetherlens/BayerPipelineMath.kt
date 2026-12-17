package com.leunami.aetherlens

import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure math for the Bayer (RAW_SENSOR) pipeline: CFA layout,
 * black/white normalization, a bilinear demosaic reference,
 * the LOG transfer curve, BT.2020 10-bit limited-range
 * conversion, P010 plane layout, buffer budgeting, metadata
 * timestamp matching, frame-drop counting, and output size
 * choice.
 *
 * No Android types here, so every rule is unit-testable on
 * the JVM and reusable from a GPU/native path as the
 * reference implementation. The demosaic is a correctness
 * reference and fallback, not the production path: it is
 * O(width * height) with plain allocations and no noise
 * reduction, white balance, or color matrix. Color stays
 * sensor-native until a caller applies calibration; nothing
 * here claims calibrated color.
 */

/** One color channel of a Bayer mosaic. */
enum class BayerChannel { R, G, B }

/**
 * The four 2x2 Bayer color filter array patterns. The name
 * reads row-major from the top-left photosite: RGGB means
 * row 0 is R G and row 1 is G B.
 */
enum class CfaPattern(
    private val tile: Array<BayerChannel>
) {
    RGGB(
        arrayOf(
            BayerChannel.R, BayerChannel.G,
            BayerChannel.G, BayerChannel.B
        )
    ),
    BGGR(
        arrayOf(
            BayerChannel.B, BayerChannel.G,
            BayerChannel.G, BayerChannel.R
        )
    ),
    GRBG(
        arrayOf(
            BayerChannel.G, BayerChannel.R,
            BayerChannel.B, BayerChannel.G
        )
    ),
    GBRG(
        arrayOf(
            BayerChannel.G, BayerChannel.B,
            BayerChannel.R, BayerChannel.G
        )
    );

    /**
     * Channel sampled at ([x], [y]). Negative coordinates wrap
     * with floor-mod, so crop offsets can be applied directly
     * without pre-normalizing them.
     */
    fun channelAt(x: Int, y: Int): BayerChannel =
        tile[Math.floorMod(y, 2) * 2 + Math.floorMod(x, 2)]

    /**
     * The pattern as seen after cropping [dx] columns and [dy]
     * rows off the top-left: the pattern whose (0, 0) photosite
     * is this pattern's ([dx], [dy]) photosite. An odd crop
     * offset changes the pattern; an even one keeps it.
     */
    fun shifted(dx: Int, dy: Int): CfaPattern =
        entries.first { candidate ->
            (0..1).all { y ->
                (0..1).all { x ->
                    candidate.channelAt(x, y) ==
                        channelAt(x + dx, y + dy)
                }
            }
        }

    companion object {
        /**
         * Map a Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
         * value to a pattern, passed as a plain Int so this
         * file stays Android-free: 0 = RGGB, 1 = GRBG,
         * 2 = GBRG, 3 = BGGR. Null for RGB (4), MONO (5),
         * NIR (6), and anything else: those are not Bayer
         * mosaics and must not be demosaiced as one.
         */
        fun fromCamera2Arrangement(value: Int): CfaPattern? =
            when (value) {
                0 -> RGGB
                1 -> GRBG
                2 -> GBRG
                3 -> BGGR
                else -> null
            }
    }
}

/** BT.2020 YCbCr codes, 10-bit limited range. */
data class YCbCr10(val y: Int, val cb: Int, val cr: Int)

/**
 * P010 plane layout for one frame. P010 stores 10-bit
 * samples in the most significant bits of 16-bit
 * little-endian words: a full-resolution luma plane, then
 * one interleaved Cb/Cr plane at half resolution in both
 * axes (4:2:0). Strides are bytes per row including any
 * alignment padding; plane sizes include that padding.
 */
data class P010Layout(
    val width: Int,
    val height: Int,
    val chromaWidth: Int,
    val chromaHeight: Int,
    val yStrideBytes: Int,
    val uvStrideBytes: Int,
    val yPlaneBytes: Long,
    val uvPlaneBytes: Long,
    val uvOffsetBytes: Long,
    val totalBytes: Long
)

/** Why a frame was accepted or dropped by the buffer budget. */
enum class BufferVerdictReason {
    ACCEPT,
    LOW_STORAGE,
    QUEUE_FULL,
    BUDGET_EXCEEDED
}

/** Result of matching a target time to the nearest timestamp. */
data class TimestampMatch(
    val index: Int,
    val timestampNs: Long,
    /** Signed offset: matched timestamp minus target. */
    val deltaNs: Long
)

/** Snapshot of a [FrameDropCounter]. */
data class FrameDropStats(
    /** Frames presented, duplicates included. */
    val received: Long,
    /** Frames inferred missing from timestamp gaps. */
    val dropped: Long,
    /** Frames whose timestamp did not advance. */
    val nonMonotonic: Long,
    val lastTimestampNs: Long?
) {
    /** Frames that should have arrived: received + dropped. */
    val expected: Long get() = received + dropped

    /** Dropped share of expected frames, 0 when none seen. */
    val dropRate: Double
        get() = if (expected == 0L) 0.0
        else dropped.toDouble() / expected.toDouble()
}

object BayerPipelineMath {
    /** Long-side cap for pipeline output, about 5 MP at 4:3. */
    const val MAX_OUTPUT_LONG_SIDE = 2560

    /**
     * Buffer verdict codes, mirroring the Rust core
     * (raw_queue_verdict in rust/aether-core): 0 accepts the
     * frame, 1 drops it. Dropping is counted and reported,
     * never hidden.
     */
    const val VERDICT_ACCEPT = 0
    const val VERDICT_DROP = 1

    /** Free-storage floor in MB, same value as the Rust core. */
    const val MIN_FREE_STORAGE_MB = 512L

    // 10-bit limited range: luma 64..940, chroma 64..960
    // with neutral chroma at 512.
    const val LUMA_CODE_MIN = 64
    const val LUMA_CODE_MAX = 940
    const val CHROMA_CODE_MIN = 64
    const val CHROMA_CODE_MAX = 960
    const val CHROMA_CODE_NEUTRAL = 512

    // BT.2020 luma coefficients.
    const val BT2020_KR = 0.2627
    const val BT2020_KG = 0.6780
    const val BT2020_KB = 0.0593

    // ------------------------------------------------------------------
    // Black/white normalization
    // ------------------------------------------------------------------

    /**
     * Normalize one raw sample to linear 0..1:
     * (raw - black) / (white - black), clamped. Samples at or
     * below black are 0, at or above white are 1. A degenerate
     * range (white <= black, or NaN levels) yields 0 rather
     * than NaN: a broken calibration must not poison a frame.
     */
    fun normalizeSample(
        raw: Int,
        blackLevel: Double,
        whiteLevel: Double
    ): Double {
        if (blackLevel.isNaN() || whiteLevel.isNaN()) return 0.0
        val range = whiteLevel - blackLevel
        if (range <= 0.0) return 0.0
        return ((raw - blackLevel) / range).coerceIn(0.0, 1.0)
    }

    /** [normalizeSample] with integer black/white levels. */
    fun normalizeSample(
        raw: Int,
        blackLevel: Int,
        whiteLevel: Int
    ): Double =
        normalizeSample(
            raw,
            blackLevel.toDouble(),
            whiteLevel.toDouble()
        )

    /**
     * Normalize a whole Bayer plane with one black level.
     * [raw] is row-major, [width] * [height] samples.
     */
    fun normalizeFrame(
        raw: IntArray,
        width: Int,
        height: Int,
        blackLevel: Int,
        whiteLevel: Int
    ): DoubleArray {
        requirePlane(raw.size, width, height)
        return DoubleArray(raw.size) { i ->
            normalizeSample(raw[i], blackLevel, whiteLevel)
        }
    }

    /**
     * Normalize a whole Bayer plane with a per-photosite black
     * level pattern, as HALs report it: [blackLevels2x2] holds
     * the four levels in row-major tile order, (0, 0), (1, 0),
     * (0, 1), (1, 1), repeating over the frame. This matches
     * the Camera2 SENSOR_BLACK_LEVEL_PATTERN ordering.
     */
    fun normalizeFrame(
        raw: IntArray,
        width: Int,
        height: Int,
        blackLevels2x2: DoubleArray,
        whiteLevel: Int
    ): DoubleArray {
        requirePlane(raw.size, width, height)
        require(blackLevels2x2.size == 4) {
            "blackLevels2x2 must hold 4 levels, " +
                "got ${blackLevels2x2.size}"
        }
        val out = DoubleArray(raw.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                out[i] = normalizeSample(
                    raw[i],
                    blackLevels2x2[(y and 1) * 2 + (x and 1)],
                    whiteLevel.toDouble()
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Bilinear demosaic reference
    // ------------------------------------------------------------------

    /**
     * Bilinear demosaic of a raw Bayer plane to interleaved
     * linear RGB, [width] * [height] * 3 values in 0..1,
     * row-major, R then G then B per pixel.
     *
     * Each pixel keeps its own sampled channel; a missing
     * channel is the average of the in-bounds neighbors in
     * the 3x3 window that sample it. In the interior that is
     * exactly classic bilinear (green from the 4 orthogonal
     * neighbors at a red/blue site, red/blue from the 4
     * diagonal or 2 opposite neighbors). At edges the average
     * uses the neighbors that exist; a channel with no
     * neighbor at all (1x1 frame) falls back to the pixel's
     * own value, i.e. gray.
     */
    fun demosaicBilinear(
        raw: IntArray,
        width: Int,
        height: Int,
        pattern: CfaPattern,
        blackLevel: Int,
        whiteLevel: Int
    ): DoubleArray = demosaicBilinearNormalized(
        normalizeFrame(raw, width, height, blackLevel, whiteLevel),
        width, height, pattern
    )

    /** [demosaicBilinear] on an already-normalized plane. */
    fun demosaicBilinearNormalized(
        plane: DoubleArray,
        width: Int,
        height: Int,
        pattern: CfaPattern
    ): DoubleArray {
        requirePlane(plane.size, width, height)
        val out = DoubleArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val own = pattern.channelAt(x, y)
                val base = (y * width + x) * 3
                for (channel in BayerChannel.entries) {
                    out[base + channel.ordinal] =
                        if (channel == own) {
                            plane[y * width + x]
                        } else {
                            neighborAverage(
                                plane, width, height,
                                pattern, x, y, channel
                            )
                        }
                }
            }
        }
        return out
    }

    /**
     * Demosaic straight to packed ARGB ints (alpha 0xFF),
     * linear values clamped and scaled to 8 bits. For tests
     * and preview fallback only; the recording path stays
     * 10-bit and never goes through 8-bit RGB.
     */
    fun demosaicBilinearArgb(
        raw: IntArray,
        width: Int,
        height: Int,
        pattern: CfaPattern,
        blackLevel: Int,
        whiteLevel: Int
    ): IntArray {
        val rgb = demosaicBilinear(
            raw, width, height, pattern, blackLevel, whiteLevel
        )
        return IntArray(width * height) { i ->
            val r = toByte(rgb[i * 3])
            val g = toByte(rgb[i * 3 + 1])
            val b = toByte(rgb[i * 3 + 2])
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun neighborAverage(
        plane: DoubleArray,
        width: Int,
        height: Int,
        pattern: CfaPattern,
        x: Int,
        y: Int,
        channel: BayerChannel
    ): Double {
        var sum = 0.0
        var count = 0
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx
                val ny = y + dy
                if (nx !in 0 until width) continue
                if (ny !in 0 until height) continue
                if (pattern.channelAt(nx, ny) != channel) continue
                sum += plane[ny * width + nx]
                count++
            }
        }
        return if (count == 0) plane[y * width + x]
        else sum / count
    }

    private fun toByte(v: Double): Int =
        if (v.isNaN()) 0
        else (v.coerceIn(0.0, 1.0) * 255.0).roundToInt()

    // ------------------------------------------------------------------
    // LOG curve
    // ------------------------------------------------------------------

    /**
     * Generic log transfer curve from linear 0..1,
     * identical to the Rust core direct_log_curve. This is
     * not any vendor log and is not one of the 13 Direct
     * Log transfer choices (those live in ColorPipeline
     * with published formulas); nothing in the recording
     * path may label this curve with a vendor name:
     * log2(1 + x * (2^stops - 1)) / stops, with [stops]
     * clamped to 1..16. Endpoints are exact: 0 -> 0, 1 -> 1.
     * NaN input yields 0. This is a transfer curve only; it
     * does not change gamut or bit depth by itself.
     */
    fun logCurve(linear: Double, stops: Double = 12.0): Double {
        if (linear.isNaN() || stops.isNaN()) return 0.0
        val x = linear.coerceIn(0.0, 1.0)
        val s = stops.coerceIn(1.0, 16.0)
        val scale = 2.0.pow(s) - 1.0
        return log2(1.0 + x * scale) / s
    }

    /** Inverse of [logCurve]: LOG value back to linear 0..1. */
    fun inverseLogCurve(log: Double, stops: Double = 12.0): Double {
        if (log.isNaN() || stops.isNaN()) return 0.0
        val y = log.coerceIn(0.0, 1.0)
        val s = stops.coerceIn(1.0, 16.0)
        val scale = 2.0.pow(s) - 1.0
        return (2.0.pow(y * s) - 1.0) / scale
    }

    // ------------------------------------------------------------------
    // RGB -> BT.2020 YCbCr, 10-bit limited range
    // ------------------------------------------------------------------

    /**
     * Convert non-linear R'G'B' (each 0..1, e.g. after the LOG
     * curve) to BT.2020 YCbCr 10-bit limited-range codes.
     * Inputs are clamped; NaN counts as 0. Codes are rounded
     * to nearest, so luma can differ by at most 1 from
     * P010Math.code in ProPipeline, which truncates to mirror
     * the Rust p010_code exactly.
     */
    fun rgbToBt2020YCbCr10(
        r: Double,
        g: Double,
        b: Double
    ): YCbCr10 {
        val rr = clamp01(r)
        val gg = clamp01(g)
        val bb = clamp01(b)
        val y = BT2020_KR * rr + BT2020_KG * gg + BT2020_KB * bb
        val cb = 0.5 * (bb - y) / (1.0 - BT2020_KB)
        val cr = 0.5 * (rr - y) / (1.0 - BT2020_KR)
        return YCbCr10(
            y = lumaCode(y),
            cb = chromaCode(cb),
            cr = chromaCode(cr)
        )
    }

    /** Limited-range 10-bit luma code for Y in 0..1: 64..940. */
    fun lumaCode(y: Double): Int =
        (LUMA_CODE_MIN +
            clamp01(y) * (LUMA_CODE_MAX - LUMA_CODE_MIN))
            .roundToInt()
            .coerceIn(LUMA_CODE_MIN, LUMA_CODE_MAX)

    /**
     * Limited-range 10-bit chroma code for Cb/Cr in
     * -0.5..0.5: 64..960, neutral 512 at 0.
     */
    fun chromaCode(c: Double): Int {
        val v = if (c.isNaN()) 0.0 else c.coerceIn(-0.5, 0.5)
        return (CHROMA_CODE_NEUTRAL + v * 896.0)
            .roundToInt()
            .coerceIn(CHROMA_CODE_MIN, CHROMA_CODE_MAX)
    }

    private fun clamp01(v: Double): Double =
        if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0)

    // ------------------------------------------------------------------
    // P010 plane sizes and strides
    // ------------------------------------------------------------------

    /**
     * P010 layout for an even-sized frame. [strideAlignmentBytes]
     * rounds each row stride up to a multiple of it; the
     * default 1 is tight packing. Pass the encoder's reported
     * alignment when writing into encoder buffers, and write
     * rows at [P010Layout.yStrideBytes] / [P010Layout.uvStrideBytes]
     * intervals, never assuming tight packing there.
     */
    fun p010Layout(
        width: Int,
        height: Int,
        strideAlignmentBytes: Int = 1
    ): P010Layout {
        require(width > 0 && height > 0) {
            "P010 size must be positive, got ${width}x$height"
        }
        require(width % 2 == 0 && height % 2 == 0) {
            "P010 needs even dimensions for 4:2:0 chroma, " +
                "got ${width}x$height"
        }
        require(strideAlignmentBytes > 0) {
            "stride alignment must be positive"
        }
        // Luma: width 16-bit words per row. Chroma: width/2
        // interleaved Cb/Cr pairs, also width words per row,
        // over height/2 rows.
        val rowBytes = width.toLong() * 2L
        val yStride = alignUp(rowBytes, strideAlignmentBytes)
        val uvStride = alignUp(rowBytes, strideAlignmentBytes)
        val yPlane = yStride * height
        val uvPlane = uvStride * (height / 2)
        return P010Layout(
            width = width,
            height = height,
            chromaWidth = width / 2,
            chromaHeight = height / 2,
            yStrideBytes = yStride.toIntChecked(),
            uvStrideBytes = uvStride.toIntChecked(),
            yPlaneBytes = yPlane,
            uvPlaneBytes = uvPlane,
            uvOffsetBytes = yPlane,
            totalBytes = yPlane + uvPlane
        )
    }

    /** Pack a 10-bit code into its P010 16-bit container. */
    fun packP010Code(code: Int): Int =
        code.coerceIn(0, 1023) shl 6

    /** Unpack the 10-bit code from a P010 16-bit container. */
    fun unpackP010Code(sample: Int): Int =
        (sample ushr 6) and 0x3FF

    private fun alignUp(value: Long, alignment: Int): Long {
        val a = alignment.toLong()
        return (value + a - 1L) / a * a
    }

    private fun Long.toIntChecked(): Int {
        require(this <= Int.MAX_VALUE) { "stride overflows Int" }
        return toInt()
    }

    // ------------------------------------------------------------------
    // Buffer budget verdict
    // ------------------------------------------------------------------

    /**
     * Bytes for one Bayer frame at [bitsPerPixel] (10 for
     * RAW10 packed, 12 for RAW12, 16 for RAW16), rounded up
     * to whole bytes, row padding aside.
     */
    fun bayerFrameBytes(
        width: Int,
        height: Int,
        bitsPerPixel: Int
    ): Long {
        require(width > 0 && height > 0) {
            "frame size must be positive, got ${width}x$height"
        }
        require(bitsPerPixel in 1..32) {
            "bitsPerPixel out of range: $bitsPerPixel"
        }
        val bits = width.toLong() * height.toLong() * bitsPerPixel
        return (bits + 7L) / 8L
    }

    /** Whole frames of [frameBytes] that fit in [budgetBytes]. */
    fun buffersWithinBudget(
        frameBytes: Long,
        budgetBytes: Long
    ): Int {
        if (frameBytes <= 0L || budgetBytes <= 0L) return 0
        val count = budgetBytes / frameBytes
        return if (count > Int.MAX_VALUE) Int.MAX_VALUE
        else count.toInt()
    }

    /**
     * Decide whether the next frame may enter the pipeline.
     * Check order mirrors the Rust core: free storage first,
     * then queue depth, then the byte budget. The budget
     * check is prospective: the frame is dropped when
     * accepting it would push in-flight bytes past
     * [budgetBytes], so in-flight bytes never exceed budget.
     * Negative depths and byte counts count as 0.
     */
    fun bufferBudgetReason(
        queueDepth: Int,
        maxQueue: Int,
        inFlightBytes: Long,
        nextFrameBytes: Long,
        budgetBytes: Long,
        freeStorageMb: Long
    ): BufferVerdictReason = when {
        freeStorageMb < MIN_FREE_STORAGE_MB ->
            BufferVerdictReason.LOW_STORAGE
        queueDepth.coerceAtLeast(0) >= maxQueue ->
            BufferVerdictReason.QUEUE_FULL
        inFlightBytes.coerceAtLeast(0L) +
            nextFrameBytes.coerceAtLeast(0L) > budgetBytes ->
            BufferVerdictReason.BUDGET_EXCEEDED
        else -> BufferVerdictReason.ACCEPT
    }

    /**
     * [bufferBudgetReason] as the Rust-mirrored verdict code:
     * [VERDICT_ACCEPT] (0) or [VERDICT_DROP] (1).
     */
    fun bufferBudgetVerdict(
        queueDepth: Int,
        maxQueue: Int,
        inFlightBytes: Long,
        nextFrameBytes: Long,
        budgetBytes: Long,
        freeStorageMb: Long
    ): Int =
        if (bufferBudgetReason(
                queueDepth, maxQueue, inFlightBytes,
                nextFrameBytes, budgetBytes, freeStorageMb
            ) == BufferVerdictReason.ACCEPT
        ) VERDICT_ACCEPT else VERDICT_DROP

    // ------------------------------------------------------------------
    // Metadata timestamp matching
    // ------------------------------------------------------------------

    /**
     * Match [targetNs] to the nearest entry in [timestampsNs],
     * which need not be sorted. Capture metadata and image
     * buffers arrive on separate callbacks; this pairs a frame
     * with the metadata whose sensor timestamp is closest.
     *
     * Ties go to the earlier timestamp, then the lower index.
     * Null when the array is empty or the nearest entry is
     * farther than [maxDeltaNs] (a negative limit matches
     * nothing).
     */
    fun matchNearestTimestamp(
        timestampsNs: LongArray,
        targetNs: Long,
        maxDeltaNs: Long = Long.MAX_VALUE
    ): TimestampMatch? {
        if (timestampsNs.isEmpty() || maxDeltaNs < 0L) return null
        var bestIndex = -1
        var bestDelta = Long.MAX_VALUE
        for (i in timestampsNs.indices) {
            val delta = absDiff(timestampsNs[i], targetNs)
            val better = bestIndex < 0 || delta < bestDelta ||
                (delta == bestDelta &&
                    timestampsNs[i] < timestampsNs[bestIndex])
            if (better) {
                bestIndex = i
                bestDelta = delta
            }
        }
        if (bestIndex < 0 || bestDelta > maxDeltaNs) return null
        return TimestampMatch(
            index = bestIndex,
            timestampNs = timestampsNs[bestIndex],
            deltaNs = signedDiff(timestampsNs[bestIndex], targetNs)
        )
    }

    /** Index of the nearest timestamp, or -1 for no match. */
    fun nearestTimestampIndex(
        timestampsNs: LongArray,
        targetNs: Long,
        maxDeltaNs: Long = Long.MAX_VALUE
    ): Int =
        matchNearestTimestamp(timestampsNs, targetNs, maxDeltaNs)
            ?.index ?: -1

    /**
     * Nearest item by an extracted timestamp, for pairing
     * frame and metadata objects directly. Same tie and
     * limit rules as [matchNearestTimestamp].
     */
    fun <T> nearestByTimestamp(
        items: List<T>,
        targetNs: Long,
        maxDeltaNs: Long = Long.MAX_VALUE,
        timestampOf: (T) -> Long
    ): T? {
        val stamps = LongArray(items.size) { timestampOf(items[it]) }
        val match = matchNearestTimestamp(stamps, targetNs, maxDeltaNs)
        return match?.let { items[it.index] }
    }

    // ------------------------------------------------------------------
    // Frame drop counting
    // ------------------------------------------------------------------

    /** Expected frame interval in ns for a frame rate. */
    fun expectedIntervalNs(fps: Double): Long {
        require(fps > 0.0 && fps.isFinite()) {
            "fps must be positive and finite, got $fps"
        }
        return (1_000_000_000.0 / fps).roundToInt().toLong()
            .coerceAtLeast(1L)
    }

    /**
     * Frames inferred dropped between two consecutive frame
     * timestamps at a fixed [intervalNs]: the gap rounded to
     * whole intervals, minus the frame that did arrive. A gap
     * under 1.5 intervals drops nothing, so ordinary jitter
     * is not counted as loss. Non-advancing timestamps drop
     * nothing here; [FrameDropCounter] counts those separately.
     */
    fun droppedBetween(
        previousNs: Long,
        nextNs: Long,
        intervalNs: Long
    ): Long {
        require(intervalNs in 1..(Long.MAX_VALUE / 2)) {
            "intervalNs out of range: $intervalNs"
        }
        val gap = signedDiff(nextNs, previousNs)
        if (gap <= 0L) return 0L
        var intervals = gap / intervalNs
        if ((gap % intervalNs) * 2L >= intervalNs) intervals++
        return (intervals - 1L).coerceAtLeast(0L)
    }

    // ------------------------------------------------------------------
    // Output size choice
    // ------------------------------------------------------------------

    /**
     * Output size for one RAW size: scaled down
     * proportionally so the long side is at most
     * [maxLongSide], never scaled up, both dimensions even
     * (4:2:0 chroma and encoders require it) and at least 2.
     * Scaling uses exact integer ratios, so 3840x2160 capped
     * at 2560 is exactly 2560x1440, not 2558x1440.
     */
    fun outputSizeFor(
        rawWidth: Int,
        rawHeight: Int,
        maxLongSide: Int = MAX_OUTPUT_LONG_SIDE
    ): Pair<Int, Int> {
        require(rawWidth > 0 && rawHeight > 0) {
            "RAW size must be positive, got ${rawWidth}x$rawHeight"
        }
        require(maxLongSide >= 2) {
            "maxLongSide must be at least 2, got $maxLongSide"
        }
        val longSide = maxOf(rawWidth, rawHeight)
        if (longSide <= maxLongSide) {
            return evenFloor(rawWidth) to evenFloor(rawHeight)
        }
        val w = rawWidth.toLong() * maxLongSide / longSide
        val h = rawHeight.toLong() * maxLongSide / longSide
        return evenFloor(w) to evenFloor(h)
    }

    /**
     * Choose the pipeline output size from the RAW sizes a HAL
     * exposes: the size whose capped, even output (see
     * [outputSizeFor]) has the most pixels. A full-sensor RAW
     * size scaled down to the cap therefore beats a smaller
     * native size. Aspect ratio is not filtered here; a caller
     * that needs 16:9 should pass only 16:9 RAW sizes. Ties go
     * to the first size in the list. Null when no valid RAW
     * size exists.
     */
    fun chooseOutputSize(
        rawSizes: List<Pair<Int, Int>>,
        maxLongSide: Int = MAX_OUTPUT_LONG_SIDE
    ): Pair<Int, Int>? {
        require(maxLongSide >= 2) {
            "maxLongSide must be at least 2, got $maxLongSide"
        }
        return rawSizes
            .filter { it.first > 0 && it.second > 0 }
            .map { outputSizeFor(it.first, it.second, maxLongSide) }
            .maxByOrNull { it.first.toLong() * it.second.toLong() }
    }

    private fun evenFloor(value: Int): Int =
        (value / 2 * 2).coerceAtLeast(2)

    private fun evenFloor(value: Long): Int =
        (value / 2L * 2L).coerceAtLeast(2L).toInt()

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    private fun requirePlane(size: Int, width: Int, height: Int) {
        require(width > 0 && height > 0) {
            "plane size must be positive, got ${width}x$height"
        }
        require(size == width * height) {
            "plane has $size samples, expected ${width * height} " +
                "for ${width}x$height"
        }
    }

    /** Saturating a - b, so extreme timestamps cannot wrap. */
    internal fun signedDiff(a: Long, b: Long): Long = try {
        Math.subtractExact(a, b)
    } catch (e: ArithmeticException) {
        if (a >= b) Long.MAX_VALUE else Long.MIN_VALUE
    }

    private fun absDiff(a: Long, b: Long): Long {
        val d = signedDiff(a, b)
        return if (d == Long.MIN_VALUE) Long.MAX_VALUE
        else if (d < 0L) -d else d
    }
}

/**
 * Counts received and dropped frames from sensor timestamps
 * at a fixed expected interval. A frame arriving k intervals
 * after the previous one implies k - 1 dropped frames (see
 * [BayerPipelineMath.droppedBetween]); the first frame drops
 * nothing. A timestamp that does not advance counts as
 * non-monotonic and never moves the reference time backward,
 * so one duplicate cannot manufacture drops later.
 *
 * Methods are synchronized; a recorder may feed frames from
 * a callback thread and read stats from the UI thread.
 */
class FrameDropCounter(private val expectedIntervalNs: Long) {
    private var received = 0L
    private var dropped = 0L
    private var nonMonotonic = 0L
    private var lastTimestampNs: Long? = null

    init {
        require(
            expectedIntervalNs in 1..(Long.MAX_VALUE / 2)
        ) {
            "expectedIntervalNs out of range: $expectedIntervalNs"
        }
    }

    /**
     * Record one frame. Returns how many frames were inferred
     * dropped immediately before it (0 for the first frame,
     * duplicates, and on-time frames).
     */
    @Synchronized
    fun onFrame(timestampNs: Long): Long {
        received++
        val last = lastTimestampNs
        if (last == null) {
            lastTimestampNs = timestampNs
            return 0L
        }
        if (timestampNs <= last) {
            nonMonotonic++
            return 0L
        }
        val inferred = BayerPipelineMath.droppedBetween(
            last, timestampNs, expectedIntervalNs
        )
        dropped += inferred
        lastTimestampNs = timestampNs
        return inferred
    }

    @Synchronized
    fun stats(): FrameDropStats = FrameDropStats(
        received = received,
        dropped = dropped,
        nonMonotonic = nonMonotonic,
        lastTimestampNs = lastTimestampNs
    )

    @Synchronized
    fun reset() {
        received = 0L
        dropped = 0L
        nonMonotonic = 0L
        lastTimestampNs = null
    }
}

/**
 * Pure failure rules for the Bayer Direct Log watchdog.
 *
 * A configured RAW session can fail in ways a frame counter
 * alone cannot see: frames arrive but every one throws in
 * demosaic (unsupported CFA), the GPU returns null, or the
 * encoder never accepts a frame. In 1.3.2 the watchdog only
 * checked "no frames received", so those cases recorded an
 * empty file until the user stopped. These rules fail the
 * pipeline while zero frames are written, so the caller can
 * fall back to the next labelled pipeline instead.
 */
object BayerWatchdogMath {
    /** Consecutive frame errors, with nothing written yet,
        that prove the pipeline cannot produce a file. */
    const val FRAME_ERROR_THRESHOLD = 10

    /** Only the four Bayer mosaics can be demosaiced. RGB,
        MONO, NIR, and a missing characteristic (-1) cannot. */
    fun cfaSupported(camera2Arrangement: Int): Boolean =
        CfaPattern.fromCamera2Arrangement(
            camera2Arrangement
        ) != null

    /**
     * True when frame processing keeps failing and no frame
     * has reached the file: abort and fall back. Once frames
     * are written, errors only drop frames; the partial file
     * is kept and this rule never fires.
     */
    fun shouldAbortBeforeFirstFrame(
        framesWritten: Long,
        consecutiveFrameErrors: Int,
        threshold: Int = FRAME_ERROR_THRESHOLD
    ): Boolean =
        framesWritten == 0L &&
            consecutiveFrameErrors >= threshold

    /**
     * True when the written-frame watchdog deadline passes
     * with nothing in the file, whatever was received.
     */
    fun writtenWatchdogExpired(
        framesWritten: Long,
        elapsedMs: Long,
        deadlineMs: Long
    ): Boolean =
        framesWritten == 0L && elapsedMs >= deadlineMs
}
