package com.typefree.ime.ime

import kotlin.math.abs

/** One pointer owns the original key until release. A revoked flick never falls back to a tap. */
internal class KeyFlick(
    keyHeight: Float,
    private val density: Float,
    private val up: Boolean,
    private val down: Boolean
) {
    // Anchor a tap to the original key, including its padding. Allow more drift for
    // fast taps, but never let a drag deep into a neighbouring key type the old one.
    fun acceptsTap(x: Float, y: Float, width: Int, height: Int, elapsedMs: Long): Boolean {
        val allowance = if (elapsedMs <= 130) 12f else 8f
        val side = minOf(width * .32f, allowance * density)
        val vertical = minOf(height * .28f, (allowance + 3f) * density)
        return x in -side..(width + side) && y in -vertical..(height + vertical)
    }

    enum class Phase { TAP, UP, DOWN, CANCELLED }
    var phase = Phase.TAP
        private set
    private val travel = (keyHeight * .29f).coerceIn(13f * density, 18f * density)
    var suppressHold = false
        private set

    fun move(dx: Float, dy: Float, elapsedMs: Long): Phase {
        val x = abs(dx)
        val y = abs(dy)
        if (phase == Phase.CANCELLED) return phase
        if (phase != Phase.TAP) {
            val forward = if (phase == Phase.UP) -dy else dy
            if (forward <= travel * .4f || x > maxOf(travel * 1.6f, y * 1.65f)) phase = Phase.CANCELLED
            return phase
        }
        if (x > 28f * density && x > y * 1.4f) {
            phase = Phase.CANCELLED
            return phase
        }
        if (!(if (dy < 0) up else down)) return phase
        if (y > 6f * density && y > x) suppressHold = true
        // A short, straight flick can finish between two touch samples. Slow drags need more travel.
        val fast = elapsedMs in 1..95 && y >= elapsedMs * density * .19f && y > x * 1.55f
        val threshold = if (fast) 11f * density else travel
        if (y >= threshold && y > x * 1.12f) phase = if (dy < 0) Phase.UP else Phase.DOWN
        return phase
    }
}
