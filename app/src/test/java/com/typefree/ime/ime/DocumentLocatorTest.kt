package com.typefree.ime.ime

import android.view.inputmethod.ExtractedTextRequest
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.network.asr.LiveTranscript
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.FullSimulatedImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Synthetic pre-transcribed finals in the ordinary microphone controller, never an OS editor. */
class DocumentLocatorTest {
    private val notes = "播种：周二观察。\n收成：周二观察。"
    private val change = "把收成那段的周二改成周五。"
    private val choose = "选中收成那一段。"
    private val revised = "播种：周二观察。\n收成：周五观察。"

    private class Editor(text: String) : SimulatedEditorInputConnection(text) {
        var onSelect: () -> Unit = {}
        var offset = 0
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) =
            super.getExtractedText(request, flags)?.also {
                it.startOffset = offset
                it.selectionStart -= offset
                it.selectionEnd -= offset
                it.text = currentText().drop(offset)
            }
        override fun setSelection(start: Int, end: Int): Boolean {
            val result = super.setSelection(start, end)
            onSelect()
            return result
        }
    }
    private class Mic(text: String) : AutoCloseable {
        val ic = Editor(text)
        val host = FullSimulatedImeHost(aiEngine = AiPipelineEngine(httpClient = OkHttpClient.Builder()
            .addInterceptor { throw AssertionError("unexpected model request") }.build()),
            initialState = ImeUiState(inputSessionToken = 31, currentInputType = 1), mockConnection = ic)
        val voice = VoiceController(host, { error("no audio device") }, {}, {})
        init {
            host.repository.updateSettings { it.copy(pipelineMode = PipelineMode.DUAL_STAGE,
                llmConfig = it.llmConfig.copy(enabled = false)) }
        }
        fun start() = voice.beginRecordingGeneration().also { voice.prepareSpeech(it, host.readSelectedTextSafely()) }
        suspend fun say(raw: String, owner: VoiceController.RecordingOwner = start()) {
            voice.executeVoicePipelineOnWav(owner, File("unused.wav"), 1000, preTranscribedText = raw)
        }
        suspend fun live(raw: String) {
            val owner = start()
            val composer = StreamingComposer(InputConnectionEditorBridge { host.currentInputConnection() })
            composer.startSession(ic.cursorStart)
            VoiceController::class.java.getDeclaredField("activeComposer").apply { isAccessible = true }.set(voice, composer)
            composer.onTranscriptUpdate(LiveTranscript(raw, "", 1), true)
            say(raw, owner)
        }
        val phase get() = host.stateFlow.value.voicePhase
        val selected get() = ic.getSelectedText(0)?.toString()
        override fun close() = host.dispose()
    }

    @Test fun topicAtAnyCaretEditsOneWordAndUndoRestoresExactText() = runBlocking {
        for (cursor in listOf(0, 3, notes.length)) Mic(notes).use { m ->
            m.ic.cursorStart = cursor
            m.ic.cursorEnd = cursor
            m.say(change)
            assertEquals("${m.phase}", revised, m.ic.currentText())
            assertEquals("commitText('周五')", m.ic.actionsHistory.last())
            m.say("撤销")
            assertEquals(notes, m.ic.currentText())
        }
    }

    @Test fun selectParagraphDoesNotCommitTextAndNextEditStaysInsideIt() = runBlocking {
        Mic(notes).use { m ->
            m.say(choose)
            assertEquals("${m.phase}", notes, m.ic.currentText())
            assertEquals("收成：周二观察。", m.selected)
            assertEquals(1, m.ic.actionsHistory.size)
            assertTrue(m.host.undoSnapshots.isEmpty())
            m.say("把周二改成周五")
            assertEquals(revised, m.ic.currentText())
        }
    }

    @Test fun adjacentPhraseAndPreciseSelection() = runBlocking {
        val text = "播种：周二观察。收成：周二采摘。"
        Mic(text).use { m ->
            m.say("把收成后面的周二改成周五")
            assertEquals("播种：周二观察。收成：周五采摘。", m.ic.currentText())
            m.say("选中采摘前面的周五")
            assertEquals("周五", m.selected)
            assertEquals(1, m.ic.actionsHistory.count { it.startsWith("commitText") })
        }
    }

    @Test fun topicSelectionHonoursUtf16LineBreaksAndLiteralQuotes() = runBlocking {
        val prefix = "园艺🌱\r\n\r\n"
        val row = "收成：周二观察。"
        val text = prefix + row + "\r\n播种：周二观察。"
        for ((command, part) in listOf("请选中提到收成的那一段" to row, "选中第二段的周二" to "周二",
                "选中收成那段的周二观察" to "周二观察", "请把收成那段的周二选中" to "周二",
                "帮我选中“收成：周二”" to "收成：周二")) {
            Mic(text).use { m ->
                m.say(command)
                assertEquals(command, part, m.selected)
                assertEquals(text.indexOf(part), m.ic.cursorStart)
                assertEquals(text.indexOf(part) + part.length, m.ic.cursorEnd)
                assertEquals(text, m.ic.currentText())
                assertEquals(part, m.host.stateFlow.value.rawSelectedText)
            }
        }
    }

    @Test fun repeatedTopicsAndRepeatedWordsAskBeforeActing() = runBlocking {
        val same = "收成：周二观察。\n收成：周二记录。"
        Mic(same).use { m ->
            m.say(choose)
            assertTrue(m.ic.actionsHistory.isEmpty())
            assertTrue((m.phase as VoicePhase.Error).message.contains("第几处"))
            m.say("第二处")
            assertEquals("收成：周二记录。", m.selected)
            assertEquals(same, m.ic.currentText())
        }
        Mic(same).use { m ->
            m.say(change)
            assertTrue(m.ic.actionsHistory.isEmpty())
            m.say("第二段")
            assertEquals("收成：周二观察。\n收成：周五记录。", m.ic.currentText())
        }
        Mic("收成：周二观察，周二记录。").use { m ->
            m.say(change)
            assertTrue(m.ic.actionsHistory.isEmpty())
            m.say("第二处")
            assertEquals("收成：周二观察，周五记录。", m.ic.currentText())
        }
    }

    @Test fun occurrenceAnswerIsBoundToTheActualWindow() = runBlocking {
        for (mode in listOf("mutation", "selection", "focus", "cancel")) Mic(notes).use { m ->
            m.say("选中周二")
            assertTrue("${m.phase}", (m.phase as? VoicePhase.Error)?.message?.contains("2 处") == true)
            when (mode) {
                "mutation" -> m.ic.textBuffer[0] = '补'
                "selection" -> m.ic.cursorStart = 1
                "focus" -> m.host.mockConnection = Editor(notes)
            }
            m.say(if (mode == "cancel") "取消" else "第二处")
            assertTrue(mode, m.ic.actionsHistory.isEmpty())
            assertTrue(mode, m.host.mockConnection!!.actionsHistory.isEmpty())
        }
    }

    @Test fun quotedAndReportedSpeechRemainsOrdinaryDictation() = runBlocking {
        for (quote in listOf("他说：$change", "老师说，$choose", "“$choose”", "例如，$change", "如果要$choose", "怎么选中收成那一段？")) {
            Mic(notes).use { m ->
                m.say(quote)
                assertEquals(notes + quote, m.ic.currentText())
                assertEquals("", m.selected)
            }
        }
        Mic(notes).use { m ->
            m.say("听写，$choose")
            assertEquals(notes + choose, m.ic.currentText())
        }
    }

    @Test fun nearIsNotAcrossWordsOrLinesAndUnknownIsNotDictated() = runBlocking {
        for (text in listOf("收成需要等到周二。", "收成：\n周二", "收成：周五。\n播种：周二。")) Mic(text).use { m ->
            m.say("把收成后面的周二改成周五")
            assertTrue(m.phase is VoicePhase.Error)
            assertEquals(text, m.ic.currentText())
            assertTrue(m.ic.actionsHistory.isEmpty())
        }
        Mic(notes).use { m ->
            m.say("选中灌溉那一段")
            assertTrue(m.phase is VoicePhase.Error)
            assertTrue(m.ic.actionsHistory.isEmpty())
        }
    }

    @Test fun partialAndUnreadableEditorsDoNotPretendToKnowTheWholeDocument() = runBlocking {
        Mic("前缀🙂$notes").use { m ->
            m.ic.offset = "前缀🙂".length
            m.say(choose)
            assertTrue(m.ic.actionsHistory.isEmpty())
            m.say("选中收成后面的周二")
            assertTrue((m.phase as VoicePhase.Error).message.contains("确认"))
            assertTrue(m.ic.actionsHistory.isEmpty())
            m.say("确认")
            assertEquals("周二", m.selected)
            assertEquals(m.ic.currentText().lastIndexOf("周二"), m.ic.cursorStart)
        }
        Mic(notes).use { m ->
            m.ic.unavailable = true
            m.say(choose)
            m.say(change)
            assertTrue(m.ic.actionsHistory.isEmpty())
        }
    }

    @Test fun failedHighlightRestoresCaretWithoutWritingOrFollowingNewFocus() = runBlocking {
        for (mode in listOf("null", "mutation", "newField", "otherRange")) Mic(notes).use { m ->
            val other = Editor(notes)
            m.ic.onSelect = {
                m.ic.onSelect = {}
                when (mode) {
                    "null" -> { m.ic.unavailable = true; m.ic.selectionRead = { null } }
                    "newField" -> m.host.mockConnection = other
                    "mutation" -> m.ic.textBuffer[0] = '补'
                    "otherRange" -> { m.ic.cursorStart = 0; m.ic.cursorEnd = 2 }
                }
            }
            m.say(choose)
            assertFalse(mode, m.phase is VoicePhase.SuccessToast)
            assertTrue(other.actionsHistory.isEmpty())
            assertFalse(m.ic.actionsHistory.any { it.startsWith("commitText") })
            if (mode == "otherRange") assertEquals("播种", m.selected)
            if (mode == "null" || mode == "mutation") {
                assertEquals(notes.length, m.ic.cursorStart)
                assertEquals(m.ic.cursorStart, m.ic.cursorEnd)
            }
        }
    }

    @Test fun existingSelectionRestrictsLookupAndLateFinalNeverCrossesEditors() = runBlocking {
        Mic(notes).use { m ->
            m.ic.cursorStart = 0
            m.ic.cursorEnd = notes.indexOf('\n')
            m.say(change)
            assertTrue(m.ic.actionsHistory.isEmpty())
            val owner = m.start()
            val other = Editor(notes)
            m.host.mockConnection = other
            m.say(choose, owner)
            assertTrue(m.ic.actionsHistory.isEmpty() && other.actionsHistory.isEmpty())
        }
        Mic(notes).use { m ->
            val owner = m.start()
            m.ic.textBuffer[0] = '补'
            m.say(change, owner)
            assertTrue(m.ic.actionsHistory.isEmpty())
        }
    }

    @Test fun liveAndMixedExistingDocumentCommandsNeverReplaceInterveningText() = runBlocking {
        // ASR strips external whitespace. The insertion caret is on an existing empty line.
        val memo = "备注：带手套。"
        for (stream in listOf(false, true)) Mic(notes + "\n").use { m ->
            if (stream) m.live(memo + change) else m.say(memo + change)
            assertEquals(revised + "\n" + memo, m.ic.currentText())
            assertFalse(m.ic.actionsHistory.any { it.contains("commitText('播种") })
            m.say("撤销")
            assertEquals(notes + "\n" + memo, m.ic.currentText())
        }
        Mic(notes).use { m ->
            m.live(choose)
            assertEquals(notes, m.ic.currentText())
            assertEquals("收成：周二观察。", m.selected)
        }
    }

    @Test fun selectionDoesNotStealExistingWritingOrLiteralIntents() = runBlocking {
        val doc = VoiceDocument("收成：周二采摘。", start = 0, end = 8)
        for (raw in listOf("把刚才那段改成一个会议通知。", "选中正文转成一个会议通知。")) {
            var sent = ""
            val r = UnifiedSpeech().route(raw, raw, doc, rewrite = { text, _ ->
                sent = text
                "通知：周二采摘。"
            })
            assertEquals(raw, doc.text, sent)
            assertTrue(r is VoiceResult.Edit && r.generated)
        }
        Mic("说明：后端性能。时间：周二。").use { m ->
            m.say("选中后端性能")
            assertEquals("后端性能", m.selected)
        }
    }

    @Test fun compoundInstructionsNeverBecomePrefixTextOrAReplacement() = runBlocking {
        for (raw in listOf(change + "把播种那段的周二改成周四。", change + "继续浇水。", "选中收成那段，然后把周二改成周五。")) {
            Mic(notes).use { m ->
                m.say(raw)
                assertEquals(raw, notes, m.ic.currentText())
                assertTrue(raw, m.ic.actionsHistory.isEmpty())
            }
        }
    }

    @Test fun aSecondEditIsNeverReplacementTextOrAClarification() = runBlocking {
        val first = change.removeSuffix("。")
        for (suffix in listOf("，删除下一段", ", 删掉最后一句。", "，再删除第二段", "，请删除下一段",
                "，接着插入一行", "并删除下一段", "，把下一段删掉", "，改写下一段")) {
            val command = first + suffix
            Mic(notes).use { m ->
                m.say(command)
                assertEquals(command, notes, m.ic.currentText())
                assertTrue(m.ic.actionsHistory.isEmpty())
                assertTrue(command, (m.phase as? VoicePhase.Error)?.message?.contains("分开") == true)
            }
            val r = DocumentLocator.resolve(command, VoiceDocument("收成：周二或周二。", start = 0))
            assertTrue("$r", r is VoiceResult.Hold && r.choices.isEmpty())
        }
    }

    @Test fun projectedAmbiguityCannotBorrowTheSpokenTopic() = runBlocking {
        val doc = VoiceDocument("周二或周二。", start = 0)
        val raw = "收成，把收成那段的周二改成周五"
        val result = DocumentLocator.resolve(raw, doc) as VoiceResult.Prefaced
        assertEquals("收成周二或周二。", result.insertion.after.text)
        val held = result.action as VoiceResult.Hold
        assertTrue("invalid choices: ${held.choices.map { it.at }}", held.choices.isEmpty())
        for (next in listOf("第一处", "第二处", "确认", "第一段")) Mic(doc.text).use { m ->
            m.ic.cursorStart = 0
            m.ic.cursorEnd = 0
            m.say(raw)
            assertEquals(result.insertion.after.text, m.ic.currentText())
            assertFalse((m.phase as VoicePhase.Error).message.contains("第几处"))
            m.say(next)
            assertEquals(next, result.insertion.after.text, m.ic.currentText())
            assertEquals(listOf("commitText('收成')"), m.ic.actionsHistory)
        }
    }

    @Test fun confirmingAnInvalidProjectionCannotModifyTheOldDocument() = runBlocking {
        for ((old, spoken) in listOf("周二或周二。" to "收成", "收成：" to "周二或周二",
                "周二。\n收成：周二。" to "收成", "周二或周二。" to "收成：周二或")) {
            val at = if (old == "收成：") old.length else 0
            Mic(old).use { m ->
                m.ic.cursorStart = at
                m.ic.cursorEnd = at
                m.say("$spoken，$change")
                val body = old.replaceRange(at, at, spoken)
                assertEquals(body, m.ic.currentText())
                m.say("第二处")
                assertEquals(body, m.ic.currentText())
                assertEquals("", m.selected)
            }
        }
    }

    @Test fun streamingAndSelectionCannotKeepInvalidCandidatesOrSwallowANewNote() = runBlocking {
        val old = "周二或周二。"
        for (command in listOf(change, "选中收成那段的周二")) Mic(old).use { m ->
            m.ic.cursorStart = 0
            m.ic.cursorEnd = 0
            m.live("收成，$command")
            assertTrue(m.phase is VoicePhase.Error)
            m.say("第二处")
            assertEquals("收成$old", m.ic.currentText())
            assertEquals("", m.selected)
            m.say("补充一条。")
            assertEquals("收成补充一条。$old", m.ic.currentText())
        }
    }

    @Test fun independentlyGroundedAmbiguityStillAllowsOnePreciseEditAndUndo() = runBlocking {
        val row = "收成：周二或周二。"
        for ((old, prefix) in listOf(row to "备注。", "" to row, "播种。\n" to row)) {
            Mic(old).use { m ->
                m.say(prefix + change)
                assertEquals(old + prefix, m.ic.currentText())
                assertTrue((m.phase as VoicePhase.Error).message.contains("第几处"))
                m.say("第二处")
                assertEquals((old + prefix).replace("或周二", "或周五"), m.ic.currentText())
                m.say("撤销")
                assertEquals(old + prefix, m.ic.currentText())
            }
        }
    }

    @Test fun deletionWordsInDictationOrReportedCommandsAreLiteral() = runBlocking {
        val two = "把收成那段的周二改成周五，删除下一段"
        for (line in listOf("他说：$two", "“$two”", "收成那段注明了删除下一段的原因。", "周五，删除下一段是文档里的例句。")) {
            Mic(notes).use { m ->
                m.say(line)
                assertEquals(line, notes + line, m.ic.currentText())
            }
        }
        Mic(notes).use { m ->
            m.say("把收成那段的周二改成周五，上午九点")
            assertEquals(revised.replace("周五", "周五，上午九点"), m.ic.currentText())
        }
    }

    @Test fun cancellingOrUndoingASelectionNeverCommitsAndCannotFollowAChangedDocument() = runBlocking {
        for (answer in listOf("撤销", "取消选中")) Mic(notes).use { m ->
            m.ic.cursorStart = 1
            m.ic.cursorEnd = 1
            m.say(choose)
            assertEquals("收成：周二观察。", m.selected)
            m.say(answer)
            assertEquals(1, m.ic.cursorStart)
            assertEquals(1, m.ic.cursorEnd)
            assertEquals(notes, m.ic.currentText())
            assertFalse(m.ic.actionsHistory.any { it.startsWith("commitText") })
        }
        Mic(notes).use { m ->
            m.say(choose)
            m.ic.textBuffer[0] = '补'
            m.say("撤销")
            assertEquals(1, m.ic.actionsHistory.size)
        }
    }

    @Test fun dictatedTopicMustNotAccidentallyQualifyAPreexistingWord() = runBlocking {
        Mic("前言。\n周二播种。").use { m ->
            m.say("然后介绍收成。$change")
            assertEquals("前言。\n周二播种。然后介绍收成。", m.ic.currentText())
            assertTrue(m.phase is VoicePhase.Error)
        }
    }

    @Test fun mixedSpeechKeepsTheBodyOnlyAndUndoRevertsJustTheChange() = runBlocking {
        Mic("").use { m ->
            m.say(notes + change)
            assertEquals(revised, m.ic.currentText())
            m.say("撤销")
            assertEquals(notes, m.ic.currentText())
        }
    }
}
