package com.leunami.aetherlens

import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow

/**
 * Direct Log colour pipeline choices, clean-room.
 *
 * Every transfer curve and gamut below uses its published
 * definition (vendor white paper, ITU/SMPTE/Academy spec, or
 * the OpenColorIO / Colour Science reference definition of
 * that published formula). Sources per choice are recorded
 * in docs/LOG_AUDIT.md; no vendor or third-party code was
 * copied, only published constants and equations.
 *
 * [LogGamut.exact] / [LogTransferCurve.exact] mean the
 * *definition* is the published one. End-to-end device
 * colorimetry is approximate: since the 1.3.12 revert
 * to the exact 1.3.7 pipeline, WB gains are applied and
 * sensor RGB is treated as BT.709 before
 * [ColorPipeline.gamutMatrix]; no HAL colour correction
 * matrix is composed (see docs/LOG_AUDIT.md).
 *
 * Scene-linear convention: 0.18 is 18% grey, 0.9 a 90%
 * white card, 1.0 nominal saturation / diffuse white.
 * Log curves keep their published grey anchors on that
 * scale. HLG and PQ are display-referred in the container,
 * so they additionally carry the BT.2408 reference scaling
 * documented at each curve.
 */
enum class LogGamut(val label: String, val exact: Boolean) {
    // Resolves to Rec.2020; not a vendor definition.
    AUTO("Auto", false),
    SRGB("sRGB", true),
    BT709("BT.709", true),
    REC2020("Rec.2020", true),
    // Panasonic V-Gamut (V-Log/V-Gamut Reference Manual).
    PANASONIC_WIDE("Panasonic Wide Gamut", true),
    // ARRI Wide Gamut 3 (ALEXA Log C Curve document).
    ARRI_WG3("ARRI Wide Gamut 3", true),
    // Blackmagic DaVinci Wide Gamut, spec v1.1.
    DAVINCI_WIDE("Davinci Wide Gamut", true),
    // ACES AP1, ACES white point (not D65).
    ACES_AP1("ACES AP1", true),
    // Canon Cinema Gamut (Canon Log Gamma Curves paper).
    CANON_CINEMA("Canon Cinema", true),
    // Sony S-Gamut3.Cine (Sony technical summary, 2014).
    SONY_SGAMUT3("Sony S-Gamut3 (Cinema)", true),
    // Identity: sensor primaries are not published, so this
    // is honestly not an exact colour space.
    CAMERA_NATIVE("Camera Native", false),
    // Apple Wide Gamut (Apple Log 2 white paper). The
    // Apple Log 2 *curve* is the Apple Log curve; only the
    // gamut differs from Apple Log (Rec.2020).
    APPLE_LOG2("Apple Log 2", true),
    DISPLAY_P3("Display P3", true)
}

enum class LogTransferCurve(val label: String, val exact: Boolean) {
    CINEON("Cineon Log", true),
    HLG("REC.2020 HLG HDR", true),
    PQ("ST2084 PQ HDR", true),
    BT709("BT.709", true),
    SRGB("sRGB", true),
    VLOG("Panasonic VLOG", true),
    DAVINCI_INTERMEDIATE("Davinci Intermediate", true),
    ACES_CCT("ACES CCT", true),
    CANON_LOG3("Canon Log 3", true),
    SLOG3("Sony S-Log3", true),
    APPLE_LOG("Apple Log", true),
    // EI 800 parameter set, stated in the UI label.
    ARRI_LOGC3("ARRI LogC3 (EI 800)", true),
    SAMSUNG_LOG("Samsung Log", true),
    // Fujifilm F-Log data sheet v1.1 (published formula).
    FLOG("F-Log", true),
    LINEAR("Linear", true)
}

/**
 * PRESET choices (1.3.15): the preset picks a log curve
 * with its native gamut, never a codec. The codec is
 * always HEVC 10-bit (the pipeline proven on device);
 * ProRes was removed in 1.3.15 because it never ran on
 * the test device. Every curve/gamut pair below is the
 * published definition audited in docs/LOG_AUDIT.md:
 * S-Log3/S-Gamut3.Cine (Sony), Apple Log/Rec.2020 and
 * Apple Log 2/Apple Wide Gamut (Apple white papers),
 * V-Log/V-Gamut (Panasonic), Canon Log 3/Cinema Gamut
 * (Canon), LogC3 EI 800/Wide Gamut 3 (ARRI),
 * F-Log/Rec.2020 (Fujifilm data sheet; F-Log is defined
 * on BT.2020 primaries), Samsung Log/Rec.2020 (Samsung
 * white paper), DaVinci Intermediate/Wide Gamut
 * (Blackmagic spec v1.1), ACEScct/AP1 (Academy
 * S-2016-001), Cineon/Rec.2020 (Kodak printing density;
 * no Cineon gamut is claimed, Rec.2020 is stated in
 * the row label). Absolute colour stays approximate:
 * sensor RGB is treated as BT.709 before the gamut
 * matrix, exactly as in the proven 1.3.7 pipeline.
 */
enum class LogPreset(
    val label: String,
    val curve: LogTransferCurve,
    val gamut: LogGamut
) {
    S_LOG3("S-Log", LogTransferCurve.SLOG3,
        LogGamut.SONY_SGAMUT3),
    APPLE_LOG("Apple Log", LogTransferCurve.APPLE_LOG,
        LogGamut.REC2020),
    APPLE_LOG_2("Apple Log 2", LogTransferCurve.APPLE_LOG,
        LogGamut.APPLE_LOG2),
    V_LOG("V-Log", LogTransferCurve.VLOG,
        LogGamut.PANASONIC_WIDE),
    CANON_LOG3("Canon Log 3", LogTransferCurve.CANON_LOG3,
        LogGamut.CANON_CINEMA),
    ARRI_LOGC3("ARRI LogC3", LogTransferCurve.ARRI_LOGC3,
        LogGamut.ARRI_WG3),
    F_LOG("F-Log", LogTransferCurve.FLOG,
        LogGamut.REC2020),
    SAMSUNG_LOG("Samsung Log", LogTransferCurve.SAMSUNG_LOG,
        LogGamut.REC2020),
    DAVINCI_INTERMEDIATE("DaVinci Intermediate",
        LogTransferCurve.DAVINCI_INTERMEDIATE,
        LogGamut.DAVINCI_WIDE),
    ACES_CCT("ACEScct", LogTransferCurve.ACES_CCT,
        LogGamut.ACES_AP1),
    CINEON("Cineon Log", LogTransferCurve.CINEON,
        LogGamut.REC2020);

    /** Row label: preset, curve and gamut, no codec. */
    val rowLabel: String
        get() = "$label \u00b7 ${curve.label} / ${gamut.label}"

    companion object {
        /** Preset matching a stored curve+gamut pair. */
        fun matching(
            curve: LogTransferCurve, gamut: LogGamut
        ): LogPreset? = values().firstOrNull {
            it.curve == curve && it.gamut == gamut
        }
    }
}

/**
 * Idle (not recording) HAL tonemap preview curve (1.3.16).
 * Audit finding: idle preview always used the S-Log3-like
 * tonemap whatever preset was selected, so switching log
 * looked like nothing changed; the Bayer recording path
 * already applied the selected curve/gamut to preview and
 * file. The idle tonemap now encodes with the selected
 * preset curve. Gamut still applies only in the Bayer
 * recording pipeline (the HAL preview runs AWB auto and
 * ignores a colour matrix), so idle preview follows the
 * curve, not the full file colour. S-Log keeps the exact
 * legacy values (target 0.398, highlight limit 0.585).
 */
object IdlePreviewCurve {
    /** Encoded idle-preview signal for scene-linear [x]. */
    fun encode(curve: LogTransferCurve, x: Double): Double =
        ColorPipeline.transfer(curve, x.coerceIn(0.0, 1.0))

    /** Scene-linear value behind an idle-preview signal. */
    fun decode(curve: LogTransferCurve, y: Double): Double =
        ColorPipeline.inverseTransfer(curve, y)

    /** Auto-ISO metering target signal: the same scene
     *  level the legacy S-Log target 0.398 represented. */
    fun meteringTarget(curve: LogTransferCurve): Double =
        if (curve == LogTransferCurve.SLOG3) 0.398
        else encode(
            curve,
            decode(LogTransferCurve.SLOG3, 0.398)
        )

    /** p98 highlight-guard limit: just below the signal
     *  diffuse white (linear 1.0) encodes to. */
    fun highlightP98Limit(curve: LogTransferCurve): Float =
        if (curve == LogTransferCurve.SLOG3) 0.585f
        else (encode(curve, 1.0) - 0.011).toFloat()
}

object ColorPipeline {
    // Primaries (x,y) R,G,B, published values. White point
    // is D65 (0.3127, 0.3290) except ACES AP1.
    private fun primaries(gamut: LogGamut): DoubleArray =
        when (gamut) {
            // sRGB and BT.709 share primaries and white;
            // they differ only in transfer function.
            LogGamut.SRGB, LogGamut.BT709 -> doubleArrayOf(
                0.640, 0.330, 0.300, 0.600, 0.150, 0.060)
            LogGamut.REC2020, LogGamut.AUTO -> doubleArrayOf(
                0.708, 0.292, 0.170, 0.797, 0.131, 0.046)
            LogGamut.DISPLAY_P3 -> doubleArrayOf(
                0.680, 0.320, 0.265, 0.690, 0.150, 0.060)
            LogGamut.ACES_AP1 -> doubleArrayOf(
                0.713, 0.293, 0.165, 0.830, 0.128, 0.044)
            LogGamut.PANASONIC_WIDE -> doubleArrayOf(
                0.730, 0.280, 0.165, 0.840, 0.100, -0.030)
            LogGamut.ARRI_WG3 -> doubleArrayOf(
                0.684, 0.313, 0.221, 0.848, 0.0861, -0.102)
            LogGamut.DAVINCI_WIDE -> doubleArrayOf(
                0.800, 0.313, 0.1682, 0.9877, 0.079, -0.1155)
            // Cinema Gamut green/blue are imaginary
            // primaries far outside the spectral locus.
            LogGamut.CANON_CINEMA -> doubleArrayOf(
                0.740, 0.270, 0.170, 1.140, 0.080, -0.100)
            // S-Gamut3.Cine, not S-Gamut3
            // (0.730/0.280, 0.140/0.855, 0.100/-0.050).
            LogGamut.SONY_SGAMUT3 -> doubleArrayOf(
                0.766, 0.275, 0.225, 0.800, 0.089, -0.087)
            // Apple Wide Gamut.
            LogGamut.APPLE_LOG2 -> doubleArrayOf(
                0.725, 0.301, 0.221, 0.814, 0.068, -0.076)
            // Placeholder only; gamutMatrix() returns
            // identity for Camera Native and never uses
            // these primaries.
            LogGamut.CAMERA_NATIVE -> doubleArrayOf(
                0.640, 0.330, 0.300, 0.600, 0.150, 0.060)
        }

    /** White point (x,y) of a gamut. */
    fun whitePoint(gamut: LogGamut): DoubleArray =
        if (gamut == LogGamut.ACES_AP1) {
            // ACES white, approx D60.
            doubleArrayOf(0.32168, 0.33767)
        } else {
            doubleArrayOf(0.3127, 0.3290) // D65
        }

    /** RGB (gamut) -> XYZ matrix at the gamut white. Row-major 3x3. */
    fun rgbToXyz(gamut: LogGamut): DoubleArray {
        val p = primaries(gamut)
        val w = whitePoint(gamut)
        fun xyz(x: Double, y: Double) =
            doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val r = xyz(p[0], p[1]); val g = xyz(p[2], p[3])
        val b = xyz(p[4], p[5]); val white = xyz(w[0], w[1])
        // Solve M * S = W for scale factors S.
        val m = arrayOf(
            doubleArrayOf(r[0], g[0], b[0]),
            doubleArrayOf(r[1], g[1], b[1]),
            doubleArrayOf(r[2], g[2], b[2])
        )
        val inv = invert3(m)
        val s = DoubleArray(3) { i ->
            inv[i][0] * white[0] + inv[i][1] * white[1] +
                inv[i][2] * white[2]
        }
        return doubleArrayOf(
            r[0] * s[0], g[0] * s[1], b[0] * s[2],
            r[1] * s[0], g[1] * s[1], b[1] * s[2],
            r[2] * s[0], g[2] * s[1], b[2] * s[2]
        )
    }

    fun xyzToRgb(gamut: LogGamut): DoubleArray =
        invertFlat(rgbToXyz(gamut))

    /**
     * Matrix converting linear RGB assumed to be in
     * BT.709 primaries into the chosen gamut, row-major.
     * Camera Native is identity (no conversion claimed).
     * Auto resolves to Rec.2020.
     *
     * When the target white differs from D65 (ACES AP1),
     * a Bradford chromatic adaptation D65 -> target white
     * is included, as in ACES/OCIO practice, so a neutral
     * stays neutral (every row sums to 1).
     *
     * Input is white-balanced sensor RGB treated as
     * BT.709 (exact 1.3.7 behaviour, restored in
     * 1.3.12); absolute colour is therefore approximate
     * and exact colour is not claimed.
     */
    fun gamutMatrix(gamut: LogGamut): FloatArray {
        if (gamut == LogGamut.CAMERA_NATIVE) {
            return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        val target = if (gamut == LogGamut.AUTO) {
            LogGamut.REC2020
        } else {
            gamut
        }
        val toXyz = rgbToXyz(LogGamut.BT709)
        val adapt = bradfordAdaptation(
            whitePoint(LogGamut.BT709), whitePoint(target)
        )
        val fromXyz = xyzToRgb(target)
        val combined = multiply3(fromXyz, multiply3(adapt, toXyz))
        return FloatArray(9) { combined[it].toFloat() }
    }

    // Bradford CAT matrix (standard published constants).
    private val BRADFORD = doubleArrayOf(
        0.8951, 0.2664, -0.1614,
        -0.7502, 1.7135, 0.0367,
        0.0389, -0.0685, 1.0296
    )

    private fun bradfordAdaptation(
        srcWhite: DoubleArray, dstWhite: DoubleArray
    ): DoubleArray {
        if (srcWhite.contentEquals(dstWhite)) {
            return doubleArrayOf(
                1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0
            )
        }
        fun xyz(w: DoubleArray) = doubleArrayOf(
            w[0] / w[1], 1.0, (1 - w[0] - w[1]) / w[1]
        )
        val src = apply3(BRADFORD, xyz(srcWhite))
        val dst = apply3(BRADFORD, xyz(dstWhite))
        val scale = doubleArrayOf(
            dst[0] / src[0], 0.0, 0.0,
            0.0, dst[1] / src[1], 0.0,
            0.0, 0.0, dst[2] / src[2]
        )
        return multiply3(
            invertFlat(BRADFORD), multiply3(scale, BRADFORD)
        )
    }

    private fun apply3(m: DoubleArray, v: DoubleArray) =
        DoubleArray(3) { row ->
            m[row * 3] * v[0] + m[row * 3 + 1] * v[1] +
                m[row * 3 + 2] * v[2]
        }

    private fun multiply3(
        a: DoubleArray, b: DoubleArray
    ): DoubleArray {
        val out = DoubleArray(9)
        for (row in 0..2) for (col in 0..2) {
            var sum = 0.0
            for (k in 0..2) sum += a[row * 3 + k] * b[k * 3 + col]
            out[row * 3 + col] = sum
        }
        return out
    }

    private fun invertFlat(m: DoubleArray): DoubleArray {
        val inv = invert3(arrayOf(
            doubleArrayOf(m[0], m[1], m[2]),
            doubleArrayOf(m[3], m[4], m[5]),
            doubleArrayOf(m[6], m[7], m[8])
        ))
        return doubleArrayOf(
            inv[0][0], inv[0][1], inv[0][2],
            inv[1][0], inv[1][1], inv[1][2],
            inv[2][0], inv[2][1], inv[2][2]
        )
    }

    private fun invert3(m: Array<DoubleArray>): Array<DoubleArray> {
        val a = m[0][0]; val b = m[0][1]; val c = m[0][2]
        val d = m[1][0]; val e = m[1][1]; val f = m[1][2]
        val g = m[2][0]; val h = m[2][1]; val i = m[2][2]
        val det = a * (e * i - f * h) - b * (d * i - f * g) +
            c * (d * h - e * g)
        val s = 1.0 / det
        return arrayOf(
            doubleArrayOf((e * i - f * h) * s, (c * h - b * i) * s, (b * f - c * e) * s),
            doubleArrayOf((f * g - d * i) * s, (a * i - c * g) * s, (c * d - a * f) * s),
            doubleArrayOf((d * h - e * g) * s, (b * g - a * h) * s, (a * e - b * d) * s)
        )
    }

    /**
     * Transfer curve: scene-linear value -> encoded signal.
     * Result is clamped to 0..1 for the 10-bit limited-range
     * file (and the 8-bit preview surface); the published
     * curves themselves extend past both ends. Negative
     * linear values (wide-gamut matrix output) follow each
     * curve's published toe where one exists instead of
     * being clipped to black first. NaN encodes as 0.
     *
     * The GLSL mirror of this function lives in
     * BayerGpuProcessor (transferOne); keep constants in
     * step so preview and file use the same curve.
     */
    fun transfer(curve: LogTransferCurve, xIn: Double): Double {
        if (xIn.isNaN()) return 0.0
        val x = xIn
        val y = when (curve) {
            LogTransferCurve.BT709 -> {
                // ITU-R BT.709 OETF.
                val v = x.coerceAtLeast(0.0)
                if (v < 0.018) 4.5 * v
                else 1.099 * v.pow(0.45) - 0.099
            }
            LogTransferCurve.SRGB -> {
                // IEC 61966-2-1 sRGB OETF.
                val v = x.coerceAtLeast(0.0)
                if (v <= 0.0031308) 12.92 * v
                else 1.055 * v.pow(1.0 / 2.4) - 0.055
            }
            LogTransferCurve.HLG -> {
                // ITU-R BT.2100 / ARIB STD-B67 HLG OETF.
                // BT.2408 reference scaling: diffuse white
                // (x = 1) at signal 0.75, 18% grey at
                // about 0.378, peak signal 1.0 at x = 3.77.
                val e = (x * HLG_SCALE).coerceAtLeast(0.0)
                val a = 0.17883277; val b = 0.28466892
                val c = 0.55991073
                if (e <= 1.0 / 12.0) (3.0 * e).pow(0.5)
                else a * ln(12.0 * e - b) + c
            }
            LogTransferCurve.PQ -> {
                // SMPTE ST 2084 inverse EOTF. PQ is
                // absolute: x = 1 is mapped to the BT.2408
                // SDR reference white of 203 cd/m2, so
                // 18% grey is 36.5 cd/m2 (signal 0.411)
                // and signal 1.0 is 10000 cd/m2 at x = 49.3.
                pqEncode(x.coerceAtLeast(0.0) * PQ_REFERENCE_NITS)
            }
            LogTransferCurve.SLOG3 -> {
                // Sony S-Log3 (technical summary, 2014):
                // 0% -> 95/1023, 18% -> 420/1023,
                // 90% -> 598/1023. Input is reflectance
                // directly; no 0.9 scaling (that belongs
                // to S-Log1/2 and Canon, not S-Log3).
                if (x >= 0.01125) {
                    (420.0 + 261.5 * log10((x + 0.01) / 0.19)) / 1023.0
                } else {
                    (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0
                }
            }
            LogTransferCurve.VLOG -> {
                // Panasonic V-Log (reference manual, 2014):
                // 0% -> 0.125, 18% -> 0.423, 90% -> 0.588.
                if (x < 0.01) 5.6 * x + 0.125
                else 0.241514 * log10(x + 0.00873) + 0.598206
            }
            LogTransferCurve.ARRI_LOGC3 -> {
                // ARRI LogC3, EI 800 constants:
                // 0% -> 0.0928, 18% -> 0.391, 90% -> 0.559.
                val cut = 0.010591; val a = 5.555556
                val b = 0.052272; val c = 0.247190
                val d = 0.385537; val e = 5.367655; val f = 0.092809
                if (x > cut) c * log10(a * x + b) + d
                else e * x + f
            }
            LogTransferCurve.CINEON -> {
                // Kodak Cineon printing density as defined
                // in the OpenColorIO / Colour Science
                // reference: black offset
                // 10^((95-685)/300), reference white
                // (x = 1) at 685/1023, 18% at 0.457.
                val blackOffset = CINEON_BLACK_OFFSET
                val arg = x * (1.0 - blackOffset) + blackOffset
                if (arg <= 0.0) 0.0
                else (685.0 + 300.0 * log10(arg)) / 1023.0
            }
            LogTransferCurve.ACES_CCT -> {
                // Academy ACEScct (S-2016-001):
                // 18% -> 0.414, signal 1.0 at x = 222.
                if (x <= 0.0078125) {
                    10.5402377416545 * x + 0.0729055341958355
                } else {
                    (log2(x) + 9.72) / 17.52
                }
            }
            LogTransferCurve.DAVINCI_INTERMEDIATE -> {
                // Blackmagic DaVinci Intermediate, spec
                // v1.1: 0% -> 0, 18% -> 0.336, 100 at 1.0.
                if (x <= 0.00262409) 10.44426855 * x
                else (log2(x + 0.0075) + 7.0) * 0.07329248
            }
            LogTransferCurve.CANON_LOG3 -> {
                // Canon Log 3 (Canon Log Gamma Curves,
                // 2018). Canon's equation coordinate is
                // reflectance / 0.9, so an 18% grey card
                // enters as 0.20 and lands at 0.343
                // (code 351); 0% -> 0.125, 90% -> 0.564.
                val v = x / 0.9
                when {
                    v < -0.014 ->
                        -0.36726845 * log10(1.0 - 14.98325 * v) +
                            0.12783901
                    v <= 0.014 -> 1.9754798 * v + 0.12512219
                    else ->
                        0.36726845 * log10(1.0 + 14.98325 * v) +
                            0.12240537
                }
            }
            LogTransferCurve.APPLE_LOG -> {
                // Apple Log (Apple Log Profile white
                // paper; same curve in Apple Log 2):
                // 0% -> 0.150, 18% -> 0.488 (code 500),
                // 90% -> 0.682. Quadratic toe below
                // Rt = 0.01 keeps negative values down
                // to R0, where the signal reaches 0.
                val r0 = -0.05641088
                when {
                    x <= r0 -> 0.0
                    x < 0.01 -> 47.28711236 * (x - r0) * (x - r0)
                    else -> 0.08550479 * log2(x + 0.00964052) +
                        0.69336945
                }
            }
            LogTransferCurve.SAMSUNG_LOG -> {
                // Samsung Log (Samsung Log white paper,
                // via Samsung Developer): two log
                // segments meeting at 1% reflection,
                // 0% -> code 128, 18% -> code 540,
                // 90% -> code 725, 1200% -> code 1023,
                // and -5% -> code 0. The lower segment
                // offset is the continuity value at the
                // 1% join (the printed rounded offset
                // differs by about 0.004 of a code).
                if (x < 0.01) {
                    -0.20942 * log10(0.016904 - x) -
                        0.245973605190997
                } else {
                    0.258984868 * log10(x + 0.0003645) +
                        0.720504856
                }
            }
            LogTransferCurve.FLOG -> {
                // Fujifilm F-Log data sheet: 0% -> 95/1023,
                // 18% -> 470/1023, 90% -> 705/1023.
                if (x >= 0.00089) {
                    0.344676 * log10(0.555556 * x + 0.009468) +
                        0.790453
                } else {
                    8.735631 * x + 0.092864
                }
            }
            LogTransferCurve.LINEAR -> x
        }
        return y.coerceIn(0.0, 1.0)
    }

    /**
     * Inverse of [transfer] on the unclamped signal range:
     * encoded 0..1 back to scene-linear. Values that
     * [transfer] clamped (signal exactly 0 or 1 from
     * out-of-range linear) invert to the clamp boundary,
     * not the original value.
     */
    fun inverseTransfer(
        curve: LogTransferCurve, yIn: Double
    ): Double {
        if (yIn.isNaN()) return 0.0
        val y = yIn.coerceIn(0.0, 1.0)
        return when (curve) {
            LogTransferCurve.BT709 ->
                if (y < 4.5 * 0.018) y / 4.5
                else ((y + 0.099) / 1.099).pow(1.0 / 0.45)
            LogTransferCurve.SRGB ->
                if (y <= 12.92 * 0.0031308) y / 12.92
                else ((y + 0.055) / 1.055).pow(2.4)
            LogTransferCurve.HLG -> {
                val a = 0.17883277; val b = 0.28466892
                val c = 0.55991073
                val e = if (y <= 0.5) y * y / 3.0
                else (kotlin.math.exp((y - c) / a) + b) / 12.0
                e / HLG_SCALE
            }
            LogTransferCurve.PQ -> pqDecodeNits(y) / PQ_REFERENCE_NITS
            LogTransferCurve.SLOG3 ->
                if (y >= 171.2102946929 / 1023.0) {
                    10.0.pow((1023.0 * y - 420.0) / 261.5) * 0.19 - 0.01
                } else {
                    (1023.0 * y - 95.0) * 0.01125 /
                        (171.2102946929 - 95.0)
                }
            LogTransferCurve.VLOG ->
                if (y < 0.181) (y - 0.125) / 5.6
                else 10.0.pow((y - 0.598206) / 0.241514) - 0.00873
            LogTransferCurve.ARRI_LOGC3 -> {
                val cut = 0.010591; val a = 5.555556
                val b = 0.052272; val c = 0.247190
                val d = 0.385537; val e = 5.367655; val f = 0.092809
                if (y <= e * cut + f) (y - f) / e
                else (10.0.pow((y - d) / c) - b) / a
            }
            LogTransferCurve.CINEON -> {
                val blackOffset = CINEON_BLACK_OFFSET
                (10.0.pow((1023.0 * y - 685.0) / 300.0) -
                    blackOffset) / (1.0 - blackOffset)
            }
            LogTransferCurve.ACES_CCT ->
                if (y <= 0.155251141552511) {
                    (y - 0.0729055341958355) / 10.5402377416545
                } else {
                    2.0.pow(y * 17.52 - 9.72)
                }
            LogTransferCurve.DAVINCI_INTERMEDIATE ->
                if (y <= 10.44426855 * 0.00262409) y / 10.44426855
                else 2.0.pow(y / 0.07329248 - 7.0) - 0.0075
            LogTransferCurve.CANON_LOG3 -> {
                val v = when {
                    y < 0.097465473 ->
                        -(10.0.pow((0.12783901 - y) / 0.36726845) -
                            1.0) / 14.98325
                    y <= 0.15277891 -> (y - 0.12512219) / 1.9754798
                    else ->
                        (10.0.pow((y - 0.12240537) / 0.36726845) -
                            1.0) / 14.98325
                }
                v * 0.9
            }
            LogTransferCurve.APPLE_LOG ->
                if (y < 0.20855531595464208) {
                    kotlin.math.sqrt(y / 47.28711236) - 0.05641088
                } else {
                    2.0.pow((y - 0.69336945) / 0.08550479) - 0.00964052
                }
            LogTransferCurve.SAMSUNG_LOG ->
                if (y < 0.20656190889447099) {
                    0.016904 -
                        10.0.pow(-(y + 0.245973605190997) / 0.20942)
                } else {
                    10.0.pow((y - 0.720504856) / 0.258984868) -
                        0.0003645
                }
            LogTransferCurve.FLOG ->
                if (y >= 0.100537775223865) {
                    (10.0.pow((y - 0.790453) / 0.344676) -
                        0.009468) / 0.555556
                } else {
                    (y - 0.092864) / 8.735631
                }
            LogTransferCurve.LINEAR -> y
        }
    }

    // HLG scene scale: x = 1 (diffuse white) maps to the
    // BT.2100 OETF input E = 0.26496..., signal 0.75.
    private const val HLG_SCALE = 0.26496255978640015

    // PQ reference: x = 1 is 203 cd/m2 (BT.2408 SDR
    // reference white).
    private const val PQ_REFERENCE_NITS = 203.0

    private val CINEON_BLACK_OFFSET =
        10.0.pow((95.0 - 685.0) / 300.0)

    private fun pqEncode(nits: Double): Double {
        val m1 = 2610.0 / 16384.0
        val m2 = 2523.0 / 4096.0 * 128.0
        val c1 = 3424.0 / 4096.0
        val c2 = 2413.0 / 4096.0 * 32.0
        val c3 = 2392.0 / 4096.0 * 32.0
        val xp = (nits / 10000.0).coerceIn(0.0, 1.0).pow(m1)
        return ((c1 + c2 * xp) / (1.0 + c3 * xp)).pow(m2)
    }

    private fun pqDecodeNits(y: Double): Double {
        val m1 = 2610.0 / 16384.0
        val m2 = 2523.0 / 4096.0 * 128.0
        val c1 = 3424.0 / 4096.0
        val c2 = 2413.0 / 4096.0 * 32.0
        val c3 = 2392.0 / 4096.0 * 32.0
        val yp = y.pow(1.0 / m2)
        val num = (yp - c1).coerceAtLeast(0.0)
        val den = c2 - c3 * yp
        if (den <= 0.0) return 10000.0
        return 10000.0 * (num / den).pow(1.0 / m1)
    }

    /**
     * BT.2020 YCbCr coefficients (non-constant luminance),
     * signal-range values with neutral chroma at 0.5.
     * This matrix is always BT.2020 regardless of the
     * chosen gamut, matching the container tagging in the
     * recorder; a non-BT.2020 gamut therefore has to be
     * reinterpreted by the grading tool, it is not
     * signalled in the file. See docs/LOG_AUDIT.md.
     */
    fun rgbToYcbcr2020(r: Double, g: Double, b: Double): DoubleArray {
        val y = 0.2627 * r + 0.6780 * g + 0.0593 * b
        val cb = (b - y) / (2.0 * (1.0 - 0.0593)) + 0.5
        val cr = (r - y) / (2.0 * (1.0 - 0.2627)) + 0.5
        return doubleArrayOf(y, cb, cr)
    }
}
