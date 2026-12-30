package com.typefree.ime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackspaceGesturesTest {
    @Test fun shortDriftKeepsTapButSidewaysEscapeCancels() {
        assertEquals(DeleteGesture.TAP, DeleteGesture.TAP.move(4f, 2f, 22f, false))
        val escaped = DeleteGesture.TAP.move(-44f, 3f, 22f, true)
        assertEquals(DeleteGesture.CANCELLED, escaped)
        assertEquals(escaped, escaped.move(0f, -60f, 22f, true))
    }

    @Test fun verticalSwipeCanBeWithdrawnWithoutDeletingOrRearming() {
        for (threshold in listOf(18f, 22f)) {
            for (direction in listOf(-1, 1)) {
                val armed = DeleteGesture.TAP.move(2f, direction * threshold, threshold, false)
                assertEquals(if (direction == -1) DeleteGesture.UP else DeleteGesture.DOWN, armed)
                assertEquals(armed, armed.move(2f, direction * 60f, threshold, true))
                val withdrawn = armed.move(1f, 0f, threshold, false)
                assertEquals(DeleteGesture.CANCELLED, withdrawn)
                assertEquals(withdrawn, withdrawn.move(0f, -90f, threshold, true))
            }
        }
    }

    @Test fun repeatCannotTurnIntoClearOrUndo() {
        val holding = DeleteGesture.REPEATING
        assertEquals(holding, holding.move(0f, -23f, 22f, false))
        assertEquals(DeleteGesture.CANCELLED, holding.move(0f, -40f, 22f, true))
    }

    @Test fun firstRepeatsAllowTimeToReleaseThenReturnToFullSpeed() {
        assertEquals(100L, repeatIntervalMs(1))
        assertEquals(72L, repeatIntervalMs(4))
        assertEquals(48L, repeatIntervalMs(9))
    }

    @Test fun spaceSlideRequiresHorizontalIntent() {
        assertFalse(shouldStartCursorSlide(9f, 0f, 10f))
        assertFalse(shouldStartCursorSlide(-11f, -11f, 10f))
        assertFalse(shouldStartCursorSlide(12f, -21f, 10f))
        assertTrue(shouldStartCursorSlide(-11f, -3f, 10f))
        assertTrue(shouldStartCursorSlide(12f, 3f, 10f))
    }
}
