package com.leunami.aetherlens

/**
 * Pure decisions for the two Pro pipelines that separate Lens Pro
 * from the regular Lens: RAW video (RAW_SENSOR stream written as
 * a DNG sequence) and 10-bit LOG (HLG10 dynamic-range profile
 * from the HAL into an HEVC Main10 encoder). No Android types
 * here so every rule is unit-testable on the JVM.
 */
object RawVideoMath {
    /**
     * RAW video size choice. A DNG sequence is written frame by
     * frame, so the sustainable size wins over the largest size:
     * prefer the largest exposed RAW size whose long side is at
     * most 2560 (about 5 MP, writable at video rates on fast
     * storage); when the HAL only exposes full-sensor RAW, take
     * the smallest exposed size and let the writer drop frames
     * honestly instead of pretending at a frame rate. Null when
     * no valid RAW size exists at all.
     */
    fun chooseRawVideoSize(
        sizes: List<Pair<Int, Int>>
    ): Pair<Int, Int>? {
        val valid = sizes.filter { it.first > 0 && it.second > 0 }
        if (valid.isEmpty()) return null
        val sustainable = valid.filter {
            maxOf(it.first, it.second) <= 2560
        }
        return if (sustainable.isNotEmpty()) {
            sustainable.maxByOrNull { it.first.toLong() * it.second }
        } else {
            valid.minByOrNull { it.first.toLong() * it.second }
        }
    }

    /** Packed 10-bit Bayer bytes for one frame, row padding aside. */
    fun rawFrameBytes(width: Int, height: Int): Long =
        width.toLong() * height.toLong() * 10L / 8L

    /** Megabytes per second a DNG sequence needs at [fps]. */
    fun rawMegabytesPerSecond(
        width: Int, height: Int, fps: Double
    ): Double = rawFrameBytes(width, height) * fps / 1_000_000.0

    /**
     * Writer queue verdict, mirrored in Rust
     * (nativeRawQueueVerdict) and cross-checked by tests:
     * 0 = accept the frame, 1 = drop it. A frame is dropped
     * when the bounded writer queue is full or free storage is
     * under the safety floor; dropping is counted and reported,
     * never hidden.
     */
    fun queueVerdict(
        queueDepth: Int,
        maxQueue: Int,
        freeStorageMb: Long
    ): Int = when {
        freeStorageMb < 512L -> 1
        queueDepth >= maxQueue -> 1
        else -> 0
    }

    /** DNG sequence file name, frame_000001.dng style. */
    fun frameFileName(index: Int): String =
        "frame_%06d.dng".format(index.coerceAtLeast(1))
}

/**
 * The HLG10 fallback 10-bit LOG chain, link by link. This
 * is only the fallback when the RAW Bayer Direct Log
 * pipeline cannot run; the Bayer pipeline needs RAW_SENSOR
 * plus an HEVC Main10 P010 encoder and does not need the
 * HAL HLG10 profile, so this chain being unready must not
 * be read as "10-bit Direct Log unavailable" in general.
 * Every link must be proven on the device before the UI
 * may say 10-bit for the fallback: the HAL must expose
 * the HLG10 dynamic-range profile (API 33+), an HEVC
 * Main10 encoder must exist, and that encoder must accept
 * the P010 color format. One missing link, with the Bayer
 * pipeline also unavailable, means the honest 8-bit
 * Direct Log pipeline runs and is labelled 8-bit.
 */
data class TenBitChain(
    val sdkInt: Int,
    val hlg10Profile: Boolean,
    val hevcMain10Encoder: Boolean,
    val p010ColorFormat: Boolean
) {
    val ready: Boolean
        get() = sdkInt >= 33 && hlg10Profile &&
            hevcMain10Encoder && p010ColorFormat

    /** Human-readable missing links, empty when ready. */
    fun missingLinks(): List<String> = buildList {
        if (sdkInt < 33) add("Android 13+ dynamic range profiles")
        if (!hlg10Profile) add("HAL HLG10 dynamic range profile")
        if (!hevcMain10Encoder) add("HEVC Main10 encoder")
        if (!p010ColorFormat) add("P010 encoder input format")
    }

    fun summary(): String =
        if (ready) {
            "LOG 10-bit HLG10 fallback chain ready: " +
                "HLG10 profile, HEVC Main10, P010"
        } else {
            "HLG10 10-bit fallback unavailable, missing: " +
                missingLinks().joinToString(", ") +
                ". Bayer Direct Log may still run; " +
                "otherwise Direct Log stays 8-bit"
        }
}

object P010Math {
    /**
     * Quantize a normalized LOG value 0..1 to a 10-bit limited
     * range code (64..940), mirrored in Rust
     * (nativeP010Code) and cross-checked by tests.
     */
    fun code(normalized: Double): Int {
        val v = normalized.coerceIn(0.0, 1.0)
        return (64.0 + v * (940.0 - 64.0)).toInt()
            .coerceIn(64, 940)
    }
}

/**
 * Codec/depth selection rules for Direct Log. The 10-bit
 * Bayer/HLG10 pipelines are HEVC Main10 by construction, so
 * they may only run when the user actually selected HEVC
 * 10-bit. A stored H264 or 8-bit selection must record
 * exactly that, never HEVC silently.
 */
object DirectLogCodecLogic {
    /** True only for the explicit HEVC 10-bit selection. */
    fun tenBitPipelineSelected(
        codec: VideoCodecChoice,
        log10Bit: Boolean
    ): Boolean =
        codec == VideoCodecChoice.HEVC && log10Bit

    /**
     * Resolve a stored pair to what its label always said:
     * 10-bit exists only with HEVC; H264 is 8-bit.
     */
    fun normalizedLog10Bit(
        codec: VideoCodecChoice,
        log10Bit: Boolean
    ): Boolean = tenBitPipelineSelected(codec, log10Bit)
}
