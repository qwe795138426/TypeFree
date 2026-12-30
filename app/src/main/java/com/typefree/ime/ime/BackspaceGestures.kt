package com.typefree.ime.ime

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class DeleteGesture {
    IDLE, TAP, REPEATING, UP, DOWN, CANCELLED;

    fun move(dx: Float, dy: Float, threshold: Float, outside: Boolean): DeleteGesture {
        if (this == IDLE || this == CANCELLED) return this
        if (this == REPEATING) return if (outside) CANCELLED else REPEATING
        // A sideways escape cancels even if the finger subsequently turns upward.
        if (outside && kotlin.math.abs(dx) >= kotlin.math.abs(dy)) return CANCELLED
        val swipe = ImeLogic.classifyBackspaceVerticalSwipe(dx, dy, threshold)
        return when (this) {
            UP -> if (swipe == BackspaceVerticalSwipe.SWIPE_UP) UP else CANCELLED
            DOWN -> if (swipe == BackspaceVerticalSwipe.SWIPE_DOWN) DOWN else CANCELLED
            else -> when (swipe) {
                BackspaceVerticalSwipe.SWIPE_UP -> UP
                BackspaceVerticalSwipe.SWIPE_DOWN -> DOWN
                BackspaceVerticalSwipe.NONE -> if (outside) CANCELLED else TAP
            }
        }
    }
}

internal fun repeatIntervalMs(tick: Int): Long = when {
    tick <= 3 -> 100L
    tick <= 8 -> 72L
    else -> 48L
}

internal fun shouldStartCursorSlide(dx: Float, dy: Float, threshold: Float): Boolean =
    kotlin.math.abs(dx) >= threshold && kotlin.math.abs(dx) > kotlin.math.abs(dy)

/** Shared by QWERTY and T9. A cancelled pointer must never synthesize a delete on release. */
@Composable
internal fun Modifier.backspaceGestures(
    swipeDistance: Dp,
    onState: (DeleteGesture) -> Unit,
    onTap: () -> Unit,
    onRepeat: (Int) -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit
): Modifier {
    val feedback = LocalKeyFeedbackTrigger.current
    val view = LocalView.current
    val stateChanged by rememberUpdatedState(onState)
    val tap by rememberUpdatedState(onTap)
    val repeat by rememberUpdatedState(onRepeat)
    val up by rememberUpdatedState(onUp)
    val downAction by rememberUpdatedState(onDown)
    return pointerInput(swipeDistance, feedback, view) {
        val threshold = swipeDistance.toPx()
        val slop = viewConfiguration.touchSlop
        coroutineScope {
            val scope = this
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                var state = DeleteGesture.TAP
                stateChanged(state)
                feedback.onTouchFeedback(HapticTier.FUNCTION_KEY, view, KeySoundType.DELETE, true)
                val timer = scope.launch {
                    delay(360L)
                    if (state != DeleteGesture.TAP) return@launch
                    state = DeleteGesture.REPEATING
                    stateChanged(state)
                    var tick = 0
                    while (isActive && state == DeleteGesture.REPEATING) {
                        feedback.onTouchFeedback(HapticTier.CURSOR_TICK, view, KeySoundType.DELETE, true)
                        repeat(++tick)
                        delay(repeatIntervalMs(tick))
                    }
                }
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            ?: return@awaitEachGesture
                        if (change.isConsumed) return@awaitEachGesture
                        val pos = change.position
                        val verticalSlop = if (state == DeleteGesture.REPEATING) slop else threshold
                        val outside = pos.x < -slop || pos.x > size.width + slop ||
                            pos.y < -verticalSlop || pos.y > size.height + verticalSlop
                        val delta = pos - down.position
                        val next = state.move(delta.x, delta.y, threshold, outside)
                        change.consume()
                        if (next == DeleteGesture.CANCELLED) return@awaitEachGesture
                        if (next != state) {
                            state = next
                            timer.cancel()
                            stateChanged(state)
                            feedback.onTouchFeedback(HapticTier.GESTURE_CONFIRM, view, KeySoundType.NONE, false)
                        }
                        if (!change.pressed) break
                    }
                } finally {
                    timer.cancel()
                    stateChanged(DeleteGesture.IDLE)
                }
                when (state) {
                    DeleteGesture.TAP -> tap()
                    DeleteGesture.UP -> up()
                    DeleteGesture.DOWN -> downAction()
                    else -> Unit
                }
            }
        }
    }
}
