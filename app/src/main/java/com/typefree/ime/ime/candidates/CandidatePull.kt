package com.typefree.ime.ime.candidates

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Lock once. A horizontal fling or a scrolling grid must never turn into a sheet gesture. */
internal class CandidatePull(private val expanded: Boolean, private val slop: Float) {
    var claimed = false
        private set
    var rejected = false
        private set
    fun update(dx: Float, dy: Float) {
        if (claimed || rejected || maxOf(abs(dx), abs(dy)) < slop) return
        val toward = if (expanded) dy else -dy
        claimed = toward > abs(dx) * 1.35f
        rejected = !claimed
    }
    fun finish(dx: Float, dy: Float, distance: Float): Boolean = claimed &&
        (if (expanded) dy else -dy) >= maxOf(distance, abs(dx))
}

@Composable
internal fun Modifier.candidatePull(
    code: String, expanded: Boolean, enabled: Boolean = true,
    canStart: () -> Boolean = { true }, onToggle: () -> Unit
): Modifier {
    val allowed by rememberUpdatedState(canStart)
    val toggle by rememberUpdatedState(onToggle)
    if (!enabled) return this
    return pointerInput(code, expanded) {
        val distance = (if (expanded) 32.dp else 24.dp).toPx()
        awaitEachGesture {
            val start = awaitFirstDown(pass = PointerEventPass.Initial)
            if (!allowed()) return@awaitEachGesture
            val pull = CandidatePull(expanded, viewConfiguration.touchSlop)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val p = event.changes.singleOrNull() ?: break
                if (p.id != start.id || p.isConsumed || p.uptimeMillis - start.uptimeMillis >= viewConfiguration.longPressTimeoutMillis && !pull.claimed) break
                val delta = p.position - start.position
                pull.update(delta.x, delta.y)
                if (pull.rejected) break
                if (pull.claimed) p.consume()
                if (!p.pressed) {
                    if (pull.finish(delta.x, delta.y, distance)) toggle()
                    break
                }
            }
        }
    }
}
