package com.leunami.aetherlens

/**
 * Tap focus ISO rules:
 * - ISO Auto: a tap may move ISO toward the tapped area optimum,
 *   then lock there as before.
 * - ISO Lock: a tap must not change ISO at all. No unlock, no
 *   ISO re-metering, no AE region that lets the HAL move it.
 * - ISO manual: exact value, same protection as Lock.
 */
object TapIsoRules {

    fun tapMayMoveIso(isoAuto: Boolean, isoLocked: Boolean): Boolean =
        isoAuto && !isoLocked

    /** AE tap region/precapture may only run when ISO may move. */
    fun tapExposureAllowed(
        isoAuto: Boolean,
        isoLocked: Boolean,
        shutterAuto: Boolean,
        manualSensor: Boolean
    ): Boolean {
        if (!tapMayMoveIso(isoAuto, isoLocked)) return false
        // Both manual: AE has nothing to move.
        if (!isoAuto && !shutterAuto && manualSensor) return false
        return true
    }
}
