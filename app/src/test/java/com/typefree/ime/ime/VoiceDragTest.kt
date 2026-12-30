package com.typefree.ime.ime

import org.junit.Assert.*
import org.junit.Test

class VoiceDragTest {
    @Test fun upwardCancelAllowsRecoveryWithoutBoundaryFlicker() {
        val drag = VoiceDrag()
        assertFalse(drag.move(-4f, -18f))
        assertTrue(drag.move(-4f, -43f))
        assertTrue(drag.move(-4f, -31f))
        assertTrue(drag.shouldCancel(released = true))
        assertFalse(drag.move(0f, -14f))
        assertFalse(drag.shouldCancel(released = true))
    }
    @Test fun panelLeavesUpForTranslation() {
        val drag = VoiceDrag(allowUp = false)
        assertFalse(drag.move(-50f, -80f))
        assertTrue(drag.move(-50f, -12f))
        assertFalse(drag.move(-10f, -12f))
    }
    @Test fun diagonalUpLeftCancelsRatherThanSubmitting() {
        assertTrue(VoiceDrag().move(-55f, -55f))
        assertFalse(VoiceDrag(allowUp = false).move(-55f, -55f))
    }
    @Test fun interruptedPointerNeverSubmits() {
        assertTrue(VoiceDrag().shouldCancel(released = false))
        assertTrue(VoiceDrag(false).shouldCancel(released = false))
    }
}
