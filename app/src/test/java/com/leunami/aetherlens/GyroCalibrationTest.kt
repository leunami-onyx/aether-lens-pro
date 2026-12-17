package com.leunami.aetherlens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.random.Random

class GyroCalibrationTest {

    private fun stillSamples(
        count: Int = 150,
        bias: FloatArray = floatArrayOf(0.012f, -0.008f, 0.005f),
        noise: Float = 0.015f,
        seed: Int = 7
    ): MutableList<FloatArray> {
        val random = Random(seed)
        return MutableList(count) {
            FloatArray(3) { axis ->
                bias[axis] + (random.nextFloat() * 2f - 1f) * noise
            }
        }
    }

    @Test
    fun tableNoisePassesAndBiasIsRecovered() {
        // Noise peaks reach 0.015 rad/s per axis around the bias, the
        // level a still phone on a table reports. The old single-sample
        // 0.02 threshold rejected this.
        val result = GyroCalibration.evaluate(stillSamples())
        assertTrue(result is GyroCalibration.Result.Ok)
        val bias = (result as GyroCalibration.Result.Ok).bias
        assertEquals(0.012f, bias[0], 0.004f)
        assertEquals(-0.008f, bias[1], 0.004f)
        assertEquals(0.005f, bias[2], 0.004f)
    }

    @Test
    fun singleSpikeStillPasses() {
        val samples = stillSamples()
        samples[75] = floatArrayOf(0.35f, -0.28f, 0.20f)
        val result = GyroCalibration.evaluate(samples)
        assertTrue(result is GyroCalibration.Result.Ok)
        val bias = (result as GyroCalibration.Result.Ok).bias
        assertEquals(0.012f, bias[0], 0.004f)
    }

    @Test
    fun sustainedMovementRejects() {
        val samples = stillSamples()
        // Phone picked up and rotated for the second half.
        for (i in 75 until samples.size) {
            samples[i] = floatArrayOf(
                0.25f + 0.05f * sin(i * 0.4f), 0.10f, -0.15f
            )
        }
        assertTrue(
            GyroCalibration.evaluate(samples) is GyroCalibration.Result.Moved
        )
    }

    @Test
    fun slowContinuousRotationRejects() {
        val samples = stillSamples()
        for (i in samples.indices) {
            samples[i][0] += 0.09f * sin(i * 0.08f)
        }
        assertTrue(
            GyroCalibration.evaluate(samples) is GyroCalibration.Result.Moved
        )
    }

    @Test
    fun tooFewSamplesFailsHonestly() {
        assertTrue(
            GyroCalibration.evaluate(stillSamples(count = 10))
                is GyroCalibration.Result.TooFewSamples
        )
    }
}
