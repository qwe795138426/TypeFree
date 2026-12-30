package com.typefree.ime.ime

import org.junit.Assert.*
import org.junit.Test

class LetterCaseTest {
    @Test fun automaticCapitalStillAllowsTwoPhysicalTaps() {
        for (auto in listOf(false, true)) {
            val first = LetterCase().auto(auto).tap(100)
            assertEquals(if (auto) "a" else "A", first.text("a"))
            val locked = first.auto(false).tap(230)
            assertEquals(ShiftKeyState.CAPS_LOCK, locked.mode)
            var state = locked
            val typed = buildString {
                for (letter in "abc def") {
                    if (letter == ' ') { state = state.interrupt(); append(letter); continue }
                    append(state.text(letter.toString()))
                    state = state.afterLetter().auto(letter == 'c')
                }
            }
            assertEquals("ABC DEF", typed)
            assertEquals("g", state.tap(260).text("g"))
        }
    }

    @Test fun slowTapInterruptionAndConsumedLetterNeverLock() {
        val first = LetterCase().tap(100)
        assertEquals(ShiftKeyState.CAPS_LOCK, first.tap(460).mode)
        assertEquals(ShiftKeyState.OFF, first.tap(461).mode)
        assertEquals(ShiftKeyState.OFF, first.interrupt().tap(120).mode)
        assertEquals(ShiftKeyState.ONCE, first.afterLetter().tap(120).mode)
        assertEquals("b", first.afterLetter().text("b"))
        assertEquals(ShiftKeyState.OFF, first.tap(99).mode)
    }

    @Test fun longPressUnlockIsNotTheFirstTapOfAnotherPair() {
        val unlocked = LetterCase().hold().auto(true).tap(1)
        assertEquals(ShiftKeyState.ONCE, unlocked.tap(30).mode)
        assertEquals(ShiftKeyState.OFF, LetterCase().hold().hold().mode)
        assertEquals(ShiftKeyState.OFF, LetterCase().auto(true).auto(false).mode)
    }
}
