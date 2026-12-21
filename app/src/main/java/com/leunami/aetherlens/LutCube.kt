package com.leunami.aetherlens

import android.content.Context
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Bundled normalization LUTs (inverse log + gamut to
 * Rec.709), one per log preset. Used for the recording
 * preview only (never baked into the recorded LOG file)
 * and for the in-app Render menu. The same .cube files
 * also ship as the separate normalization pack.
 */
object LutCube {

    class Lut(val size: Int, val rgb: FloatArray)

    fun assetName(preset: LogPreset): String = when (preset) {
        LogPreset.S_LOG3 ->
            "luts/Aether-Lens-Pro-S-Log-Normalisasi.cube"
        LogPreset.APPLE_LOG ->
            "luts/Aether-Lens-Pro-Apple-Log-Normalisasi.cube"
        LogPreset.APPLE_LOG_2 ->
            "luts/Aether-Lens-Pro-Apple-Log-2-Normalisasi.cube"
        LogPreset.V_LOG ->
            "luts/Aether-Lens-Pro-V-Log-Normalisasi.cube"
        LogPreset.CANON_LOG3 ->
            "luts/Aether-Lens-Pro-Canon-Log-3-Normalisasi.cube"
        LogPreset.ARRI_LOGC3 ->
            "luts/Aether-Lens-Pro-ARRI-LogC3-Normalisasi.cube"
        LogPreset.F_LOG ->
            "luts/Aether-Lens-Pro-F-Log-Normalisasi.cube"
        LogPreset.SAMSUNG_LOG ->
            "luts/Aether-Lens-Pro-Samsung-Log-Normalisasi.cube"
        LogPreset.DAVINCI_INTERMEDIATE ->
            "luts/Aether-Lens-Pro-DaVinci-Intermediate-Normalisasi.cube"
        LogPreset.ACES_CCT ->
            "luts/Aether-Lens-Pro-ACEScct-Normalisasi.cube"
        LogPreset.CINEON ->
            "luts/Aether-Lens-Pro-Cineon-Log-Normalisasi.cube"
    }

    private val cache = HashMap<LogPreset, Lut>()

    @Synchronized
    fun load(context: Context, preset: LogPreset): Lut? {
        cache[preset]?.let { return it }
        val lut = try {
            context.assets.open(assetName(preset)).use { parse(it) }
        } catch (e: Exception) {
            null
        }
        if (lut != null) cache[preset] = lut
        return lut
    }

    /** Parse a .cube 3D LUT. Data order is R fastest. */
    fun parse(input: InputStream): Lut {
        var size = 0
        val values = ArrayList<Float>(33 * 33 * 33 * 3)
        BufferedReader(InputStreamReader(input)).forEachLine { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                line.startsWith("LUT_3D_SIZE") ->
                    size = line.split(Regex("\\s+"))[1].toInt()
                line.startsWith("TITLE") ||
                    line.startsWith("DOMAIN_") ||
                    line.startsWith("LUT_1D") -> Unit
                else -> {
                    val parts = line.split(Regex("\\s+"))
                    require(parts.size >= 3) { "bad LUT line: $line" }
                    values.add(parts[0].toFloat())
                    values.add(parts[1].toFloat())
                    values.add(parts[2].toFloat())
                }
            }
        }
        require(size >= 2) { "LUT_3D_SIZE missing" }
        require(values.size == size * size * size * 3) {
            "LUT data ${values.size} != ${size * size * size * 3}"
        }
        return Lut(size, values.toFloatArray())
    }

    /** Trilinear sample, CPU reference for tests. */
    fun sample(lut: Lut, r: Float, g: Float, b: Float): FloatArray {
        val n = lut.size
        fun axis(v: Float): Pair<Int, Float> {
            val x = v.coerceIn(0f, 1f) * (n - 1)
            val i = x.toInt().coerceAtMost(n - 2)
            return i to (x - i)
        }
        val (ri, rf) = axis(r)
        val (gi, gf) = axis(g)
        val (bi, bf) = axis(b)
        fun at(x: Int, y: Int, z: Int, c: Int): Float =
            lut.rgb[((z * n + y) * n + x) * 3 + c]
        val out = FloatArray(3)
        for (c in 0..2) {
            var v = 0f
            for (dz in 0..1) for (dy in 0..1) for (dx in 0..1) {
                val w = (if (dx == 1) rf else 1f - rf) *
                    (if (dy == 1) gf else 1f - gf) *
                    (if (dz == 1) bf else 1f - bf)
                v += w * at(ri + dx, gi + dy, bi + dz, c)
            }
            out[c] = v
        }
        return out
    }
}
