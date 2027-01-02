package com.typefree.ime.ime

import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Actual unified + model final, with a local interceptor and a synthetic InputConnection. */
class VoiceInsertTest {
    private val word = "蓝色积木。"
    private val other = "红色积木。"
    private class Host(initial: String = "") : SemanticVoiceTest.Editor(initial) {
        var batch = false
        var onBegin: () -> Unit = {}
        var onEnd: () -> Unit = {}
        var onCommit: () -> Boolean = { true }
        var echo: (ExtractedText?) -> ExtractedText? = { it }
        var inBatchEchoes = 0
        @Volatile var postReads = 0
        override fun beginBatchEdit(): Boolean {
            onBegin()
            batch = true
            return true
        }
        override fun endBatchEdit(): Boolean {
            batch = false
            onEnd()
            return false // outermost end: not a write acknowledgement
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            super.commitText(text, newCursorPosition)
            return onCommit()
        }
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
            val actual = super.getExtractedText(request, flags)
            if (writes.isEmpty()) return actual
            if (batch) inBatchEchoes++ else postReads++
            return echo(actual)
        }
    }
    private fun mic(host: Host) = SemanticVoiceTest.Mic(editor = host).apply {
        reply = { """{"op":"dictate","state":"final","scope":"turn","anchor":"","text":"","instruction":""}""" }
    }
    private suspend fun SemanticVoiceTest.Mic.expectUndo() {
        withTimeout(1500) { while (phase !is VoicePhase.SuccessToast) delay(10) }
        val marker = host.undoSnapshots.single()
        assertTrue(marker.verifiedVoiceOnly)
        voice.undoVerified(marker)
        voice.undoVerified(marker)
        assertEquals("", editor.currentText())
        assertEquals(listOf(word, ""), editor.writes)
        assertEquals(1, requests.size)
    }

    @Test fun endBatchIsTheFirstOpportunityToObserveTheWrite() = runBlocking {
        val ic = Host().apply {
            ignore = true
            onEnd = {
                ignore = false
                textBuffer.append(writes.single())
                cursorStart = textBuffer.length; cursorEnd = cursorStart
                onEnd = {}
            }
        }
        mic(ic).use { f ->
            f.say(word)
            assertEquals(word, ic.currentText())
            assertEquals(0, ic.inBatchEchoes)
            assertEquals(1, ic.postReads)
            assertTrue(f.phase is VoicePhase.SuccessToast)
            f.expectUndo()
        }
    }

    @Test fun oneBadEchoDoesNotLoseConfirmedUndoOrRepeatTheInsert() = runBlocking {
        for (fault in listOf("stale", "partial", "null")) {
            val ic = Host().apply {
                echo = { e ->
                    echo = { it }
                    when (fault) {
                        "stale" -> e?.apply { text = ""; selectionStart = 0; selectionEnd = 0 }
                        "partial" -> e?.apply { partialStartOffset = 0 }
                        else -> null
                    }
                }
            }
            mic(ic).use { f ->
                f.say(word)
                assertEquals(listOf(word), ic.writes)
                f.voice.onSelectionUpdated(0, 0, word.length, word.length, -1, -1)
                f.expectUndo()
            }
        }
    }

    @Test fun commitResponseAndExceptionsDoNotOverrideExactEcho() = runBlocking {
        for (fault in listOf("false", "commit", "end")) {
            val ic = Host().apply {
                onCommit = { if (fault == "commit") error("after apply"); false }
                onEnd = { if (fault == "end") error("after end") }
            }
            mic(ic).use { f ->
                f.say(word)
                assertEquals(word, ic.currentText())
                assertTrue(fault, f.phase is VoicePhase.SuccessToast)
                ic.onCommit = { true }; ic.onEnd = {}
                f.expectUndo()
            }
        }
    }

    @Test fun failedPreconditionMakesNoAttemptAndKeepsTheDraft() = runBlocking {
        for (fault in listOf("mismatch", "begin")) {
            val ic = Host().apply { onBegin = { if (fault == "begin") error("begin") else textBuffer.append('X') } }
            mic(ic).use { f ->
                f.say(word)
                assertTrue(ic.writes.isEmpty()); assertTrue(f.host.undoSnapshots.isEmpty())
                val error = f.phase as VoicePhase.Error
                assertEquals(word, error.recoveryText)
                assertTrue(error.message, error.message.contains("未自动写入"))
            }
        }
    }

    @Test fun acknowledgementOrRepeatedTailIsNotEvidenceAndReadbackExpires() = runBlocking {
        for (fault in listOf("no-op", "throw", "partial", "null", "offset")) {
            val ic = Host(word).apply {
                ignore = fault == "no-op" || fault == "throw"
                if (fault == "throw") onCommit = { error("unknown") }
                if (fault == "null") echo = { null }
                if (fault == "partial") echo = { it?.apply { partialStartOffset = 0 } }
                if (fault == "offset") echo = { it?.apply { startOffset++ } }
            }
            mic(ic).use { f ->
                f.say(word)
                delay(350)
                assertEquals(listOf(word), ic.writes); assertTrue(f.host.undoSnapshots.isEmpty())
                assertTrue(ic.postReads in 1..3)
                val error = f.phase as VoicePhase.Error
                assertEquals(word, error.recoveryText); assertTrue(error.message.contains("勿重复提交"))
                assertFalse(error.canRetryAudio)
            }
        }
    }

    @Test fun staleOwnerSessionOrMovedSelectionCannotReadOrPromoteALateEcho() = runBlocking {
        for (change in listOf("owner", "focus", "session", "settings", "composing", "manual", "selection")) {
            val ic = Host().apply { echo = { null } }
            mic(ic).use { f ->
                f.say(word)
                val reads = ic.postReads
                assertEquals(1, reads)
                ic.echo = { it }
                val other = Host().apply { writes += "sentinel" }
                when (change) {
                    "owner" -> f.voice.beginRecordingGeneration()
                    "focus" -> f.host.mockConnection = other
                    "settings" -> f.host.repository.updateSettings { it.copy(useSurroundingContext = false) }
                    "composing" -> f.voice.onSelectionUpdated(0, 0, 0, 0, 0, 1)
                    "manual" -> f.voice.retireVoiceInsert()
                    "session" -> f.host.stateFlow.value = f.host.stateFlow.value.copy(inputSessionToken = 82)
                    else -> {
                        f.voice.onSelectionUpdated(0, 0, 0, 1, -1, -1)
                        f.voice.onSelectionUpdated(0, 1, word.length, word.length, -1, -1)
                    }
                }
                delay(250)
                assertEquals(change, reads, ic.postReads); assertEquals(0, other.postReads)
                assertTrue(f.host.undoSnapshots.isEmpty()); assertEquals(listOf(word), ic.writes)
            }
        }
    }

    // When A is visible, sharing a two-character span asks for a literal review before B's batch.
    private val disjoint = "明天出发。"

    @Test fun unknownRetiresPreviousSpeechAndCannotUndoThroughItsMarker() = runBlocking {
        val ic = Host("X")
        mic(ic).use { f ->
            val manual = UndoSnapshot("", 1)
            f.host.pushUndoSnapshot(manual)
            f.say(word)
            val stale = checkNotNull(f.host.peekTopUndoSnapshot())
            assertTrue(stale.verifiedVoiceOnly && f.host.learning)
            var begins = 0
            ic.onBegin = { begins++ }
            ic.ignore = true
            f.say(disjoint) // accepted, no write; A.after still matches exactly
            ic.ignore = false
            ic.onBegin = {}
            assertEquals(2, f.requests.size)
            assertEquals(1, begins)
            assertEquals(listOf(word, disjoint), ic.writes)
            assertEquals("X" + word, ic.currentText())
            val warning = f.phase as VoicePhase.Error
            assertEquals(disjoint, warning.recoveryText)
            assertTrue(warning.message.contains("勿重复提交"))
            assertFalse(f.host.learning); assertEquals(1, f.host.learnStarts)
            assertSame(manual, f.host.undoSnapshots.single())
            assertNull(f.host.peekTopUndoSnapshot()); assertNull(f.host.stateFlow.value.undoSnapshot)
            f.say("撤销")
            assertTrue(f.phase is VoicePhase.Error)
            assertEquals("X" + word, ic.currentText()); assertEquals(listOf(word, disjoint), ic.writes)
            assertEquals(2, f.requests.size)
            val fresh = "新的拼图。"
            f.say(fresh)
            assertEquals(0, f.user(2).getAsJsonArray("available").size())
            assertTrue(f.phase is VoicePhase.SuccessToast); assertEquals(2, f.host.learnStarts)
            val current = checkNotNull(f.host.peekTopUndoSnapshot())
            f.voice.undoVerified(stale) // stale tap cannot consume the fresh inverse
            assertEquals("X" + word + fresh, ic.currentText())
            f.voice.undoVerified(current)
            assertEquals("X" + word, ic.currentText()); assertEquals(listOf(word, disjoint, fresh, ""), ic.writes)
        }
    }

    @Test fun noAttemptPreservesExplicitUndoOnlyForExactEarlierDocument() = runBlocking {
        for (changed in listOf(false, true)) {
            val ic = Host()
            mic(ic).use { f ->
                f.say(word)
                val marker = f.host.undoSnapshots.single()
                var begins = 0
                ic.onBegin = { begins++; error("begin failed before commit") }
                f.say(disjoint)
                assertEquals(2, f.requests.size)
                assertEquals(1, begins)
                assertEquals(listOf(word), ic.writes)
                assertEquals(word, ic.currentText())
                val warning = f.phase as VoicePhase.Error
                assertEquals(disjoint, warning.recoveryText)
                assertTrue(warning.message.contains("未自动写入"))
                assertSame(marker, f.host.peekTopUndoSnapshot()); assertSame(marker, f.host.stateFlow.value.undoSnapshot)
                ic.onBegin = {}
                if (changed) ic.textBuffer.setCharAt(0, '黄')
                f.voice.undoVerified(marker)
                assertEquals(if (changed) "黄色积木。" else "", ic.currentText())
                assertEquals(if (changed) listOf(word) else listOf(word, ""), ic.writes)
            }
        }
    }

    @Test fun lateIdenticalWriteIsNotProofOfTheSecondAttempt() = runBlocking {
        val ic = Host().apply { ignore = true }
        mic(ic).use { f ->
            f.say(word)
            assertTrue(f.phase is VoicePhase.Error)
            ic.onEnd = {
                // Only A settles. B is a no-op, but the complete post-batch echo equals B.after.
                ic.textBuffer.append(word); ic.cursorStart = word.length; ic.cursorEnd = word.length
                f.voice.onSelectionUpdated(0, 0, word.length, word.length, -1, -1)
            }
            f.say(word)
            ic.onEnd = {}; ic.ignore = false
            delay(250)
            assertTrue((f.phase as VoicePhase.Error).message.contains("勿重复提交"))
            assertEquals(word, ic.currentText()); assertEquals(listOf(word, word), ic.writes)
            assertTrue(f.host.undoSnapshots.isEmpty()); assertEquals(0, f.host.learnStarts)
            f.say("撤销")
            assertEquals(word, ic.currentText()); assertEquals(2, ic.writes.size)
        }
    }

    @Test fun lateDistinctEchoDuringSecondUnknownCannotFollowFocusToFreshField() = runBlocking {
        val ic = Host().apply { ignore = true }
        mic(ic).use { f ->
            f.say(word)
            assertTrue(f.phase is VoicePhase.Error)
            f.say(other)
            assertEquals(other, (f.phase as VoicePhase.Error).recoveryText)
            ic.textBuffer.append(word); ic.cursorStart = word.length; ic.cursorEnd = word.length
            f.voice.onSelectionUpdated(0, 0, word.length, word.length, -1, -1)
            // Same UTF-16 length, different text. Let B actually observe A's late echo.
            val before = ic.postReads
            withTimeout(1500) { while (ic.postReads == before) delay(10) }
            assertEquals(other, (f.phase as VoicePhase.Error).recoveryText)
            assertEquals(0, f.host.learnStarts); assertTrue(f.host.undoSnapshots.isEmpty())
            val reads = ic.postReads
            val fresh = Host()
            f.voice.onInputBindingChanged()
            f.editor = fresh; f.host.mockConnection = fresh
            f.host.stateFlow.value = f.host.stateFlow.value.copy(inputSessionToken = 82)
            f.say(word) // same preimage + output as A, different field
            delay(250)
            assertTrue(f.phase is VoicePhase.SuccessToast); assertEquals(1, f.host.learnStarts)
            assertEquals(reads, ic.postReads); assertEquals(listOf(word, other), ic.writes)
            assertEquals(listOf(word), fresh.writes); assertEquals(1, fresh.postReads)
            f.voice.undoVerified(f.host.undoSnapshots.single())
            assertEquals("", fresh.currentText()); assertEquals(word, ic.currentText())
        }
    }

    @Test fun unknownDoesNotOccupyTheWavOrOverwriteTheNextTurn() = runBlocking {
        val ic = Host().apply { echo = { null } }
        mic(ic).use { f ->
            f.say(word, handsFree = true)
            assertTrue(f.phase is VoicePhase.Error); assertTrue(f.voice.wavOwner?.isCompleted == true)
            assertFalse(f.voice.hasRetryAudio()); assertTrue(f.host.undoSnapshots.isEmpty())
            ic.echo = { it }
            f.say("另一块。", handsFree = true)
            delay(250)
            assertTrue(f.phase is VoicePhase.SuccessToast)
            assertEquals(listOf(word, "另一块。"), ic.writes)
            f.voice.undoVerified(f.host.undoSnapshots.single())
            assertEquals(word, ic.currentText()); assertEquals(3, ic.writes.size)
        }
    }
}
