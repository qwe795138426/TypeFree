package com.typefree.ime.ime

import org.junit.Assert.*
import org.junit.Test

class ContinuousStartTest {
    // Invoke the same callback as Modifier.clickable. Fake only platform reads and capture.
    private class Host {
        var state = ImeUiState(inputSessionToken = 7, currentInputType = 1)
        var owner: Any? = Any()
        var sdk = 31
        var busy = false
        var composing = false
        var permission = true
        var reads = 0
        var snapshot: () -> CorrectionTarget? = { verifiedTarget(0, 0, 0, 0, "") }
        val turns = mutableListOf<DictationTurn>()
        val messages = mutableListOf<String>()
        val click = continuousStartClick(state.inputSessionToken) { action ->
            assertEquals(ContinuousControl.START, (action as ImeUiAction.Continuous).control)
            startContinuous(action, state, sdk, busy, composing, { permission }, { owner }, {
                assertSame(owner, it)
                reads++
                snapshot()
            }, { messages.add(it) }) { connection, current ->
                assertSame(owner, connection)
                turns.add(current)
            }
        }
    }

    @Test fun blankAndSelectedTextStartOnlyAfterTwoMatchingReads() {
        val h = Host()
        h.click()
        assertEquals(2, h.reads)
        assertEquals(CorrectionTarget(0, ""), h.turns.single().target)
        h.state = h.state.copy(rawSelectedText = "通知")
        h.snapshot = { verifiedTarget(0, 4, 0, 2, "通知") }
        h.click()
        assertEquals(CorrectionTarget(4, "通知", true), h.turns[1].target)
        assertTrue(h.messages.isEmpty())
    }

    @Test fun cleanupAndMissingConnectionExplainRetryWithoutStartingOrReading() {
        val h = Host()
        h.busy = true
        h.click()
        h.busy = false
        h.owner = null
        h.click()
        assertEquals(0, h.reads)
        assertTrue(h.turns.isEmpty())
        assertTrue(h.messages[0].contains("稍后重试"))
        assertTrue(h.messages[1].contains("文本框"))
        h.owner = Any()
        h.click()
        assertEquals(1, h.turns.size)
    }

    @Test fun staleClickBusyOrProtectedFieldNeverReadsEditor() {
        fun blocked(setup: Host.() -> Unit) {
            val h = Host().apply(setup)
            h.click()
            assertTrue(h.messages.single().isNotBlank())
            assertEquals(0, h.reads)
            assertTrue(h.turns.isEmpty())
        }
        blocked { sdk = 30 }
        blocked { permission = false }
        blocked { composing = true }
        blocked { state = state.copy(inputSessionToken = 8) }
        blocked { state = state.copy(isIncognitoMode = true) }
        blocked { state = state.copy(currentInputType = android.text.InputType.TYPE_CLASS_NUMBER) }
        blocked { state = state.copy(currentImeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) }
        blocked { state = state.copy(currentInputType = 0x81) }
        blocked { state = state.copy(tabMode = KeyboardTabMode.QWERTY) }
        blocked { state = state.copy(voicePhase = VoicePhase.Recording(false)) }
        blocked { state = state.copy(voicePhase = VoicePhase.Processing("处理中")) }
        blocked { state = state.copy(continuous = ContinuousUi("已暂停", paused = true)) }
        blocked { state = state.copy(textEditSelectedCharCount = 513) }
    }

    @Test fun unsupportedOrChangedSnapshotNeverStartsAndAlwaysExplains() {
        fun rejected(read: Host.() -> CorrectionTarget?) {
            val h = Host()
            h.snapshot = { h.read() }
            h.click()
            assertTrue(h.messages.single().isNotBlank())
            assertTrue(h.turns.isEmpty())
        }
        rejected { null }
        rejected { error("editor unavailable") }
        rejected { verifiedTarget(0, -1, 0, 0, "") }
        rejected { verifiedTarget(0, 0, 1, 1, "甲") }
        rejected { verifiedTarget(0, 0, 0, 1, "甲") }
        rejected { if (reads == 1) CorrectionTarget(0, "") else null }
        rejected { CorrectionTarget(reads, "") }
        rejected { owner = Any(); CorrectionTarget(0, "") }
        rejected { if (reads == 2) owner = null; CorrectionTarget(0, "") }
    }
}
