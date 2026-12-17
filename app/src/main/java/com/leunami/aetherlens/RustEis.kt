package com.leunami.aetherlens

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** Pure Rust-EIS math, mirrored in rust/aether-core. */
object RustEisMath {
    // Hysteresis still detection: handheld tremor after stopping
    // commonly exceeds the old 0.05 rad/s instantaneous threshold,
    // which kept the crop window creeping ("zoom panning dikit
    // dikit" at strength 100). Enter still below 0.12 rad/s
    // smoothed, leave only above 0.26 rad/s.
    const val STILL_ENTER_RAD_PER_SEC = 0.12f
    const val STILL_EXIT_RAD_PER_SEC = 0.26f
    const val STILL_ENTER_SECONDS = 0.08f
    const val SLEW_FRACTION_PER_SEC = 0.025f
    const val CAP_MARGIN_FRACTION = 0.55f
    const val DEADBAND_RAD = 0.008f
    const val GAIN = 0.22f
    /** Correction is exposed only in whole quanta, so subpixel
     *  gyro noise can never move the crop origin. */
    const val CORRECTION_QUANTUM = 0.0015f

    fun cropScale(strength: Int): Float =
        1f - strength.coerceIn(0, 100) / 100f * 0.18f

    fun marginFraction(strength: Int): Float =
        (1f - cropScale(strength)) / 2f

    fun fixedSize(base: Int, strength: Int): Int =
        ((base * cropScale(strength)).toInt() / 2 * 2).coerceAtLeast(2)

    fun clampedOrigin(centerOrigin: Int, shiftPx: Int, active: Int, size: Int): Int =
        (centerOrigin + shiftPx).coerceIn(0, (active - size).coerceAtLeast(0))

    fun quantizeCorrection(value: Float): Float =
        (value / CORRECTION_QUANTUM).roundToInt() * CORRECTION_QUANTUM

    /** Origin shift in whole 4px steps: no 1-2px creep. */
    fun quantizedShiftPx(correction: Float, size: Int): Int =
        ((correction * size) / 4f).roundToInt() * 4
}

/**
 * Gyro correction state. While walking the intended motion
 * follows and shake is countered. Once smoothed angular speed
 * stays below the still threshold the correction is frozen
 * EXACTLY (quantized value identical every frame): no decay,
 * no panning, no slow zoom, even at strength 100. It only
 * wakes on a clearly deliberate move above the exit threshold.
 */
class RustEisController {
    private var rawX = 0f
    private var rawY = 0f
    val correctionX: Float get() = RustEisMath.quantizeCorrection(rawX)
    val correctionY: Float get() = RustEisMath.quantizeCorrection(rawY)
    private var angleX = 0f
    private var angleY = 0f
    private var intendedX = 0f
    private var intendedY = 0f
    private var lastNs = 0L
    private var speedEma = 0f
    private var stillSeconds = 0f
    private var still = true

    fun reset() {
        rawX = 0f; rawY = 0f
        angleX = 0f; angleY = 0f
        intendedX = 0f; intendedY = 0f
        lastNs = 0L; speedEma = 0f; stillSeconds = 0f; still = true
    }

    /** Returns true when the quantized correction changed. */
    fun onGyro(
        wx: Float, wy: Float, timestampNs: Long,
        strength: Int, frozen: Boolean
    ): Boolean {
        if (lastNs == 0L) { lastNs = timestampNs; return false }
        val dt = ((timestampNs - lastNs) / 1e9f).coerceIn(0f, 0.05f)
        lastNs = timestampNs
        if (frozen || dt <= 0f) return false
        val speed = maxOf(abs(wx), abs(wy))
        val emaK = 1f - exp(-dt / 0.06f)
        speedEma += (speed - speedEma) * emaK
        angleY += wx * dt
        angleX += wy * dt
        if (still) {
            // Track intended = actual so waking up never jumps,
            // but never touch the correction while still.
            intendedX = angleX; intendedY = angleY
            if (speedEma > RustEisMath.STILL_EXIT_RAD_PER_SEC) {
                still = false; stillSeconds = 0f
            }
            return false
        }
        if (speedEma < RustEisMath.STILL_ENTER_RAD_PER_SEC) {
            stillSeconds += dt
            if (stillSeconds >= RustEisMath.STILL_ENTER_SECONDS) {
                still = true
                intendedX = angleX; intendedY = angleY
                return false
            }
        } else stillSeconds = 0f
        val follow = 1f - exp(-dt / 0.35f)
        intendedX += (angleX - intendedX) * follow
        intendedY += (angleY - intendedY) * follow
        val cap = RustEisMath.marginFraction(strength) *
            RustEisMath.CAP_MARGIN_FRACTION
        fun target(shake: Float): Float {
            val dead = if (abs(shake) < RustEisMath.DEADBAND_RAD) 0f
                else shake - RustEisMath.DEADBAND_RAD *
                    if (shake > 0) 1f else -1f
            return (-dead * RustEisMath.GAIN).coerceIn(-cap, cap)
        }
        val maxStep = RustEisMath.SLEW_FRACTION_PER_SEC * dt
        fun slew(current: Float, goal: Float): Float =
            current + (goal - current).coerceIn(-maxStep, maxStep)
        val beforeX = correctionX; val beforeY = correctionY
        rawX = slew(rawX, target(angleX - intendedX))
        rawY = slew(rawY, target(angleY - intendedY))
        return correctionX != beforeX || correctionY != beforeY
    }
}
