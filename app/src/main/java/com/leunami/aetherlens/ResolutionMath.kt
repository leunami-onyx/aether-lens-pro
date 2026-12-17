package com.leunami.aetherlens

import kotlin.math.roundToInt

/** Resolusi record minimal 1080p: sisi pendek minimal 1080. */
object ResolutionMath {
    const val MIN_SHORT_SIDE = 1080

    fun isAtLeast1080(width: Int, height: Int): Boolean =
        minOf(width, height) >= MIN_SHORT_SIDE

    /** Setting lama di bawah 1080p dinaikkan proporsional, aspek sama, genap. */
    fun migrate(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1920 to 1080
        if (isAtLeast1080(width, height)) return width to height
        val scale = MIN_SHORT_SIDE.toDouble() / minOf(width, height)
        fun even(v: Double) = (v.roundToInt() / 2 * 2).coerceAtLeast(2)
        var w = even(width * scale)
        var h = even(height * scale)
        if (w < MIN_SHORT_SIDE && width <= height) w = MIN_SHORT_SIDE
        if (h < MIN_SHORT_SIDE && height < width) h = MIN_SHORT_SIDE
        return w to h
    }
}
