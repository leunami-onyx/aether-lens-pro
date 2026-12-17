package com.leunami.aetherlens

import kotlin.math.abs

/**
 * Robust still-phone gyroscope bias estimation.
 *
 * A phone lying still on a table still reports gyro noise, and a single
 * spike is common. Movement is therefore judged from sustained deviation
 * (window medians and the share of large deviations), never from one
 * sample, and the bias is a trimmed mean around the per-axis median.
 */
object GyroCalibration {

    sealed class Result {
        data class Ok(val bias: FloatArray) : Result()
        object Moved : Result()
        object TooFewSamples : Result()
    }

    // A sample counts as a large deviation only well above table noise.
    private const val LARGE_DEV = 0.10f
    // Sustained shift of a half-second window median means real movement.
    private const val WINDOW_SHIFT = 0.04f
    // 95th percentile deviation ceiling for a still phone.
    private const val P95_DEV = 0.06f
    private const val MAX_LARGE_FRACTION = 0.02f
    private const val WINDOWS = 6

    fun evaluate(samples: List<FloatArray>): Result {
        if (samples.size < 30) return Result.TooFewSamples

        val median = FloatArray(3) { axis -> medianOf(samples.map { it[axis] }) }
        val deviations = samples.map { s ->
            (0..2).maxOf { axis -> abs(s[axis] - median[axis]) }
        }

        val sortedDev = deviations.sorted()
        val p95 = sortedDev[((sortedDev.size - 1) * 0.95f).toInt()]
        val largeFraction =
            deviations.count { it > LARGE_DEV }.toFloat() / deviations.size

        // Window medians: sustained movement shifts whole windows, noise
        // and single spikes do not.
        val windowSize = samples.size / WINDOWS
        var maxWindowShift = 0f
        for (w in 0 until WINDOWS) {
            val from = w * windowSize
            val to = if (w == WINDOWS - 1) samples.size else from + windowSize
            val window = samples.subList(from, to)
            for (axis in 0..2) {
                val wm = medianOf(window.map { it[axis] })
                maxWindowShift = maxOf(maxWindowShift, abs(wm - median[axis]))
            }
        }

        if (maxWindowShift > WINDOW_SHIFT ||
            p95 > P95_DEV ||
            largeFraction > MAX_LARGE_FRACTION
        ) {
            return Result.Moved
        }

        // Trimmed mean around the median: outliers never enter the bias.
        val bias = FloatArray(3) { axis ->
            val kept = samples.filterIndexed { i, _ -> deviations[i] <= P95_DEV }
                .map { it[axis] }
            if (kept.isEmpty()) median[axis] else kept.average().toFloat()
        }
        return Result.Ok(bias)
    }

    private fun medianOf(values: List<Float>): Float {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid]
        else (sorted[mid - 1] + sorted[mid]) / 2f
    }
}
