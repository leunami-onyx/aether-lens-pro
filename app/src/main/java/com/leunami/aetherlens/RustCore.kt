package com.leunami.aetherlens

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Jembatan ke Rust core (rust/aether-core, library aether_core).
 *
 * Kotlin tetap memegang UI dan Camera2. Rust menghitung pemetaan
 * slider, matriks LOG flat, dan ringkasan
 * kemampuan. Bila .so belum di-build atau gagal dimuat di HP lain,
 * semua fungsi jatuh ke fallback Kotlin identik, tidak crash.
 * Cara build .so ada di README bagian Rust.
 */
object RustCore {

    /** True bila library native Rust berhasil dimuat. */
    @Volatile var nativeError: String? = null
    /** True bila library native Rust berhasil dimuat. */
    @Volatile var nativeLoaded: Boolean = try {
        System.loadLibrary("aether_core")
        true
    } catch (e: UnsatisfiedLinkError) {
        nativeError = e.message; false
    } catch (e: SecurityException) {
        nativeError = e.message; false
    }
    /** Proof the last focus settle verdict came from Rust. */
    @Volatile var lastFocusVerdictNative: Boolean? = null
    @Volatile var focusVerdictNativeCalls: Int = 0
    /**
     * Proof a Rust EIS entry point actually executed:
     * nativeEisReset, nativeEisOnGyro, or the native
     * calibration. Set true only after the native call
     * returns, never from the library merely loading.
     * eisNativeCalls counts gyro corrections only, so a
     * proven entry point with zero corrections (stabilizer
     * OFF) is distinguishable in diagnostics.
     */
    @Volatile var eisNative: Boolean = false
    @Volatile var eisNativeCalls: Int = 0
    private val eisFallback = RustEisController()
    @Volatile var eisCorrectionX: Float = 0f; private set
    @Volatile var eisCorrectionY: Float = 0f; private set

    private external fun nativeNearestFps(mask: Long, target: Int): Int
    private external fun nativeLogScale(progress: Int, min: Double, max: Double): Double
    private external fun nativeLogProgress(value: Double, min: Double, max: Double): Int
    private external fun nativeFocusDiopters(progress: Int, maxDiopters: Float): Float
    private external fun nativeWbKelvin(progress: Int): Int
    private external fun nativeFlatMatrixElement(saturation: Float, index: Int): Float
    private external fun nativeLogCurve(x: Double, strength: Double): Double
    private external fun nativeSlog3LikeCurve(x: Double): Double
    private external fun nativeDirectLogCurve(x: Double, stops: Double): Double
    private external fun nativeCapabilityTier(flags: Int): Int
    private external fun nativeRawQueueVerdict(
        queueDepth: Int, maxQueue: Int, freeMb: Long
    ): Int
    private external fun nativeP010Code(normalized: Double): Int
    private external fun nativeBayerFrameVerdict(
        queueDepth: Int, maxQueue: Int, frameBytes: Long,
        budgetBytes: Long, freeStorageMb: Long
    ): Int
    private external fun nativeBayerLogCode(normalized: Double): Int
    private external fun nativeBayerMetadataMatch(
        frameTs: Long, resultTs: Long, toleranceNs: Long
    ): Int
    @Volatile var bayerVerdictNativeCalls: Int = 0
    /** Proof RAW queue decisions came from Rust. */
    @Volatile var rawVerdictNativeCalls: Int = 0

    private external fun nativeFocusSnapInfinity(distance: Float): Float
    private external fun nativeFocusDrifted(locked: Float, result: Float): Boolean
    private external fun nativeFocusSettleVerdict(
        s0: Float, s1: Float, s2: Float, s3: Float,
        s4: Float, s5: Float, s6: Float, s7: Float,
        count: Int, focused: Boolean, timedOut: Boolean,
        prevDistance: Float
    ): Long

    fun nearestFps(supported: List<Int>, target: Int): Int {
        if (nativeLoaded) {
            var mask = 0L
            for (fps in supported) {
                if (fps in 1..63) mask = mask or (1L shl fps)
            }
            val native = try {
                nativeNearestFps(mask, target)
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
                null
            }
            // Mask hanya memuat 1..63. Hasil native di luar daftar
            // yang dibuka HAL tidak boleh diklaim didukung.
            if (native != null && native in supported) return native
        }
        return supported.minByOrNull { abs(it - target) } ?: target
    }

    private inline fun <T> nativeOrFallback(
        native: () -> T,
        fallback: () -> T
    ): T {
        if (!nativeLoaded) return fallback()
        return try {
            native()
        } catch (e: UnsatisfiedLinkError) {
            // .so basi tanpa simbol baru: fallback Kotlin, bukan crash.
            nativeLoaded = false; nativeError = e.message
            fallback()
        }
    }

    fun logScale(progress: Int, min: Double, max: Double): Double =
        nativeOrFallback({ nativeLogScale(progress, min, max) }) {
            val (lo, hi) = sanitize(min, max)
            exp(ln(lo) + (ln(hi) - ln(lo)) * progress.coerceIn(0, 1000) / 1000.0)
        }

    fun logProgress(value: Double, min: Double, max: Double): Int =
        nativeOrFallback({ nativeLogProgress(value, min, max) }) {
            val (lo, hi) = sanitize(min, max)
            ((ln(value.coerceIn(lo, hi)) - ln(lo)) / (ln(hi) - ln(lo)) * 1000).roundToInt()
        }

    fun focusDiopters(progress: Int, maxDiopters: Float): Float =
        nativeOrFallback({ nativeFocusDiopters(progress, maxDiopters) }) {
            val max = if (maxDiopters.isFinite() && maxDiopters > 0f) maxDiopters else 0f
            max * progress.coerceIn(0, 1000) / 1000f
        }

    fun wbKelvin(progress: Int): Int =
        nativeOrFallback({ nativeWbKelvin(progress) }) {
            2500 + 5500 * progress.coerceIn(0, 1000) / 1000
        }

    fun flatMatrixElement(saturation: Float, index: Int): Float =
        nativeOrFallback({ nativeFlatMatrixElement(saturation, index) }) {
            val s = saturation.coerceIn(0f, 1f)
            val inv = 1f - s
            val r = 0.2126f * inv
            val g = 0.7152f * inv
            val b = 0.0722f * inv
            floatArrayOf(r + s, g, b, r, g + s, b, r, g, b + s)[index.coerceIn(0, 8)]
        }

    fun logCurve(x: Double, strength: Double): Double =
        nativeOrFallback({ nativeLogCurve(x, strength) }) {
            val v = x.coerceIn(0.0, 1.0)
            val s = strength.coerceIn(0.0, 1.0)
            if (s == 0.0) v
            else {
                // Identik Rust: log murni, strength 0,65 berarti
                // ln(1 + 9x) / ln(10). Tanpa campuran identitas
                // yang membuat LOG terasa kontras ekstrem.
                val k = 1.0 + (9.0 / 0.65) * s
                ln(1.0 + (k - 1.0) * v) / ln(k)
            }
        }

    /**
     * Kurva mendekati S-Log3 dari formula publik Sony, fallback
     * identik Rust. Hanya transfer curve, bukan S-Log3 asli dan
     * bukan S-Gamut. Input reflektansi linear ternormalisasi.
     */
    fun slog3LikeCurve(x: Double): Double =
        nativeOrFallback({ nativeSlog3LikeCurve(x) }) {
            val v = x.coerceIn(0.0, 1.0)
            if (v < 0.01125) {
                (v * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0
            } else {
                (420.0 + log10((v + 0.01) / 0.19) * 261.5) / 1023.0
            }
        }

    /** bit0 sensor, bit1 fokus, bit2 WB, bit3 post, bit4 EIS. */
    fun capabilityTier(flags: Int): Int =
        nativeOrFallback({ nativeCapabilityTier(flags) }) {
            val manual = flags and 0b111
            when {
                manual == 0b111 && flags and 0b1000 != 0 -> 3
                manual != 0 -> 2
                flags != 0 -> 1
                else -> 0
            }
        }

    /**
     * Tap focus settle decision from the Rust core: verdict code
     * (0 wait, 1 lock success, 2 lock held after failure) and the
     * exact distance to lock, null when no sample exists. The
     * last eight samples are passed; identical Kotlin fallback.
     */
    fun focusSettleVerdict(
        samples: List<Float>,
        focused: Boolean,
        timedOut: Boolean,
        prevDistance: Float? = null
    ): Pair<Int, Float?> {
        if (nativeLoaded) {
            try {
                val tail = samples.takeLast(8)
                val padded = FloatArray(8) { tail.getOrElse(it) { 0f } }
                val packed = nativeFocusSettleVerdict(
                    padded[0], padded[1], padded[2], padded[3],
                    padded[4], padded[5], padded[6], padded[7],
                    tail.size, focused, timedOut,
                    prevDistance ?: -1f
                )
                val distance = Float.fromBits(packed.toInt())
                lastFocusVerdictNative = true
                focusVerdictNativeCalls++
                return (packed shr 32).toInt() to
                    distance.takeIf { it >= 0f }
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false
                nativeError = e.message
            }
        }
        // Honest fallback, never silent: diagnostics show
        // native=false and the load error.
        lastFocusVerdictNative = false
        return FocusSettleLogic.verdict(
            samples, focused, timedOut, prevDistance
        ) to FocusSettleLogic.finalDistance(samples, prevDistance)
    }

    private external fun nativeEisReset()
    private external fun nativeEisOnGyro(
        wx: Float, wy: Float, timestampNs: Long,
        strength: Int, frozen: Boolean
    ): Long
    private external fun nativeEisCalibReset()
    private external fun nativeEisCalibAdd(x: Float, y: Float, z: Float)
    private external fun nativeEisCalibEvaluate(): Int
    private external fun nativeEisCalibBias(axis: Int): Float

    fun eisReset() {
        eisCorrectionX = 0f; eisCorrectionY = 0f
        eisFallback.reset()
        if (nativeLoaded) {
            try { nativeEisReset(); eisNative = true; return }
            catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
            }
        }
        eisNative = false
    }

    /** Gyro sample in, correction out. Native Rust decides;
     *  Kotlin fallback only when the library cannot load, and
     *  eisNative says so honestly in diagnostics. */
    fun eisOnGyro(wx: Float, wy: Float, timestampNs: Long,
                  strength: Int, frozen: Boolean): Boolean {
        val beforeX = eisCorrectionX; val beforeY = eisCorrectionY
        if (nativeLoaded) {
            try {
                val packed = nativeEisOnGyro(wx, wy, timestampNs, strength, frozen)
                eisCorrectionX = Float.fromBits((packed shr 32).toInt())
                eisCorrectionY = Float.fromBits(packed.toInt())
                eisNative = true; eisNativeCalls++
                return eisCorrectionX != beforeX || eisCorrectionY != beforeY
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
            }
        }
        eisNative = false
        val changed = eisFallback.onGyro(wx, wy, timestampNs, strength, frozen)
        eisCorrectionX = eisFallback.correctionX
        eisCorrectionY = eisFallback.correctionY
        return changed
    }

    /** Robust calibration in Rust native; Kotlin fallback only
     *  when the library cannot load. */
    fun gyroCalibrate(samples: List<FloatArray>): GyroCalibration.Result {
        if (nativeLoaded) {
            try {
                nativeEisCalibReset()
                for (sample in samples) {
                    nativeEisCalibAdd(sample[0], sample[1], sample[2])
                }
                val code = nativeEisCalibEvaluate()
                eisNative = true
                return when (code) {
                    0 -> GyroCalibration.Result.Ok(
                        floatArrayOf(
                            nativeEisCalibBias(0),
                            nativeEisCalibBias(1),
                            nativeEisCalibBias(2)
                        )
                    )
                    1 -> GyroCalibration.Result.Moved
                    else -> GyroCalibration.Result.TooFewSamples
                }
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
            }
        }
        eisNative = false
        return GyroCalibration.evaluate(samples)
    }

    fun focusDrifted(locked: Float, result: Float): Boolean =
        nativeOrFallback({ nativeFocusDrifted(locked, result) }) {
            FocusSettleLogic.drifted(locked, result)
        }

    private fun sanitize(min: Double, max: Double): Pair<Double, Double> {
        val lo = if (min.isFinite() && min > 0) min else 1.0
        val hi = if (max.isFinite() && max > lo) max else lo * 2
        return lo to hi
    }

    /** RAW writer queue verdict from Rust, Kotlin mirror fallback. */
    fun rawQueueVerdict(
        queueDepth: Int, maxQueue: Int, freeMb: Long
    ): Int {
        if (nativeLoaded) {
            try {
                val v = nativeRawQueueVerdict(
                    queueDepth, maxQueue, freeMb
                )
                rawVerdictNativeCalls++
                return v
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
            }
        }
        return RawVideoMath.queueVerdict(queueDepth, maxQueue, freeMb)
    }

    /** P010 limited-range code from Rust, Kotlin mirror fallback. */
    fun p010Code(normalized: Double): Int =
        nativeOrFallback({ nativeP010Code(normalized) }) {
            P010Math.code(normalized)
        }

    /** Bayer frame verdict from Rust: 0 accept, else drop. */
    fun bayerFrameVerdict(
        queueDepth: Int, maxQueue: Int, frameBytes: Long,
        budgetBytes: Long, freeStorageMb: Long
    ): Int {
        if (nativeLoaded) {
            try {
                val v = nativeBayerFrameVerdict(
                    queueDepth, maxQueue, frameBytes,
                    budgetBytes, freeStorageMb
                )
                bayerVerdictNativeCalls++
                return v
            } catch (e: UnsatisfiedLinkError) {
                nativeLoaded = false; nativeError = e.message
            }
        }
        return when {
            frameBytes <= 0 -> 4
            freeStorageMb in 0 until 512 -> 3
            maxQueue > 0 && queueDepth >= maxQueue -> 1
            budgetBytes > 0 &&
                (queueDepth + 1L) * frameBytes > budgetBytes -> 2
            else -> 0
        }
    }

    fun bayerLogCode(normalized: Double): Int =
        nativeOrFallback({ nativeBayerLogCode(normalized) }) {
            P010Math.code(slog3LikeCurve(normalized))
        }

    /** 0 match, 1 result early, 2 result late, 3 invalid. */
    fun bayerMetadataMatch(
        frameTs: Long, resultTs: Long, toleranceNs: Long
    ): Int =
        nativeOrFallback({
            nativeBayerMetadataMatch(frameTs, resultTs, toleranceNs)
        }) {
            when {
                frameTs < 0 || resultTs < 0 || toleranceNs < 0 -> 3
                kotlin.math.abs(resultTs - frameTs) <= toleranceNs -> 0
                resultTs < frameTs -> 1
                else -> 2
            }
        }
}
