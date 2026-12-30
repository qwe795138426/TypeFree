package com.typefree.ime.ime

import kotlin.math.abs

/** Distances are in dp from the original contact, not the moving button bounds. */
internal class VoiceDrag(private val allowUp: Boolean = true) {
    var cancelling = false
        private set

    fun move(dx: Float, dy: Float): Boolean {
        cancelling = if (cancelling) {
            dx < -28f || (allowUp && dy < -24f)
        } else {
            (dx <= -48f && -dx > abs(dy)) || (allowUp && dy <= -40f && -dy >= abs(dx))
        }
        return cancelling
    }

    fun shouldCancel(released: Boolean) = !released || cancelling
}
