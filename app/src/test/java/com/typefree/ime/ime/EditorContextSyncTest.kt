package com.typefree.ime.ime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EditorContextSyncTest {
    @Test fun restartKeepsContextOnlyForKnownSameTarget() {
        val first = EditorTarget("example", 42, privateMode = false, password = false)
        assertTrue(first.continues(first, restarting = true))
        assertFalse(first.continues(first, restarting = false))
        assertFalse(first.copy(field = 43).continues(first, restarting = true))
        assertFalse(first.copy(pkg = "other").continues(first, restarting = true))
        assertFalse(first.copy(password = true).continues(first, restarting = true))
        assertFalse(first.copy(privateMode = true).continues(first, restarting = true))
        val unknown = first.copy(pkg = "")
        assertFalse(unknown.continues(unknown, restarting = true))
    }

    @Test fun newInputAndViewAdvanceOnceAndRestartPreservesComposition() {
        val settings = com.typefree.ime.data.AppSettings()
        val target = EditorTarget("example", 42, privateMode = false, password = false)
        val session = EditorSession(target, "Lab", 1, 0, "", true, false)
        val previous = ImeUiState(inputSessionToken = 12, flypyComposingCode = "nihc", currentEditorText = "old")
        val opened = session.applyTo(previous, settings, restarting = false, openingInput = true)
        val shown = session.applyTo(opened, settings, restarting = false, openingInput = false)
        assertEquals(13, shown.inputSessionToken)
        assertEquals("", shown.flypyComposingCode)
        assertEquals("", shown.currentEditorText)
        val restarted = session.applyTo(previous, settings, restarting = true, openingInput = true)
        assertEquals(12, restarted.inputSessionToken)
        assertEquals("nihc", restarted.flypyComposingCode)
        val password = EditorSession(target.copy(privateMode = true, password = true), "Lab", 129, 0, "secret", true, true)
        val privateState = password.applyTo(previous, settings, restarting = false, openingInput = true)
        assertTrue(privateState.isIncognitoMode)
        assertFalse(privateState.hasCachedAudioForRetry)
        assertEquals("", privateState.rawSelectedText)
    }

    @Test fun burstReadsOnceImmediatelyAndOnceAtTheEnd() {
        var reads = 0
        runBlocking {
            val sync = EditorContextSync(this, { 1L }) { reads++ }
            repeat(1000) { sync.request() }
            assertEquals(1, reads)
        }
        assertEquals(2, reads)
    }

    @Test fun editorChangeCancelsTrailingRead() {
        var reads = 0
        runBlocking {
            val sync = EditorContextSync(this, { 1L }) { reads++ }
            sync.immediate()
            sync.request()
            sync.cancel()
            sync.request()
            assertEquals(2, reads)
        }
        assertEquals(2, reads)
    }
}
