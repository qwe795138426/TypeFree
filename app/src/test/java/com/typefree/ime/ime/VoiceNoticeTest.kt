package com.typefree.ime.ime

import android.os.Build
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.SurroundingText
import com.google.gson.Gson
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.network.asr.LiveTranscript
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.FullSimulatedImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Final ASR -> actual IME controller, text provider serializer/parser and InputConnection adapter.
 * No device or socket. The first sentence can also be a prior verified voice insertion. */
class VoiceNoticeTest {
    companion object {
        const val BODY = "然后为 ZH Viewer 设计更加现代的界面吧同时，可以考虑继续增强它的后端性能。"
        const val PUNCTUATE = "在界面和同时之间加个逗号。"
        const val MOVE = "把同时后面的逗号移到同时前面。"
        const val MOVE_BETWEEN = "把同时后面的逗号移到界面和同时之间。"
        val CORRECTED = BODY.replace("吧同时", "吧，同时")
        const val SOURCE = "下午 3 点到 4 点开会。"
        const val COMMAND = "把刚才那句话转成一个会议通知。"
        const val NOTICE = "会议通知：请大家于下午 3 点到 4 点参加会议。"
        const val COMMA_TEXT = "行，我知道了。"
        const val COMMA_COMMAND = "把逗号删掉"
    }

    private class Editor(text: String) : SimulatedEditorInputConnection(text) {
        var loseReadsOnSelect = false
        var commits = 0
        var ignoreCommit = false
        var windowOffset: Int? = null
        var mismatch = false
        var afterCommit: () -> Unit = {}
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) =
            super.getExtractedText(request, flags)?.also { e ->
                val offset = windowOffset ?: return@also
                e.text = currentText().drop(offset)
                e.startOffset = offset
                e.selectionStart -= offset
                e.selectionEnd -= offset
            }
        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
            val offset = windowOffset ?: return null
            return SurroundingText(currentText().drop(offset), cursorStart - offset, cursorEnd - offset,
                if (mismatch) offset + 1 else offset)
        }
        override fun setSelection(start: Int, end: Int): Boolean {
            val result = super.setSelection(start, end)
            if (loseReadsOnSelect && start != end) {
                unavailable = true
                selectionRead = { null }
            }
            return result
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            commits++
            return (ignoreCommit || super.commitText(text, newCursorPosition)).also { afterCommit() }
        }
    }

    private class Session(text: String = SOURCE) : AutoCloseable {
        val ic = Editor(text)
        val requests = mutableListOf<String>()
        var reply = NOTICE
        var duringRequest: () -> Unit = {}
        val host = FullSimulatedImeHost(aiEngine = AiPipelineEngine(httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "voice.invalid")
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                requests += body
                duringRequest()
                val answer = if (body.contains("语音输入意图分类器")) {
                    """[{"op":"draft","source":"$COMMAND","scope":"session"}]"""
                } else if (body.contains(PUNCTUATE)) {
                    if (body.contains(BODY)) BODY + PUNCTUATE else PUNCTUATE
                } else if (body.contains(BODY)) BODY else reply
                val json = Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to answer)))))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(json.toResponseBody()).build()
            }.build()), initialState = ImeUiState(inputSessionToken = 7, currentInputType = 1), mockConnection = ic)
        val voice = VoiceController(host, { error("no microphone") }, {}, {})
        init {
            host.repository.updateSettings { it.copy(pipelineMode = PipelineMode.DUAL_STAGE, useSurroundingContext = true,
                llmConfig = it.llmConfig.copy(enabled = true, apiKey = "synthetic", baseUrl = "https://voice.invalid/v1")) }
        }
        fun select(start: Int = 0, end: Int = ic.textBuffer.length) {
            ic.cursorStart = start
            ic.cursorEnd = end
            voice.onSelectionUpdated(end, end, start, end, -1, -1)
            host.stateFlow.value = host.stateFlow.value.copy(activeIntentMode = VoiceIntentMode.SPEAK_TO_EDIT,
                voiceSubPanel = VoiceSubPanel.SPEAK_TO_EDIT, rawSelectedText = host.readSelectedTextSafely(),
                textEditSelectedCharCount = kotlin.math.abs(end - start))
        }
        suspend fun say(raw: String = COMMAND, freeze: Boolean = false, liveWrite: Boolean = false,
                        streamedPrefix: String = "", beforeFinal: () -> Unit = {}) {
            val owner = voice.beginRecordingGeneration()
            voice.prepareSpeech(owner, host.readSelectedTextSafely())
            if (freeze || liveWrite) {
                val live = StreamingComposer(InputConnectionEditorBridge { host.currentInputConnection() })
                live.startSession(ic.cursorStart)
                VoiceController::class.java.getDeclaredField("activeComposer").apply { isAccessible = true }.set(voice, live)
                if (streamedPrefix.isNotEmpty()) live.onTranscriptUpdate(LiveTranscript(finalized = streamedPrefix), forceFlush = true)
                if (freeze) {
                    ic.cursorStart = 0
                    ic.cursorEnd = 0
                    voice.onSelectionUpdated(SOURCE.length, SOURCE.length, 0, 0, -1, -1)
                    assertTrue(live.wasFrozenDuringSession)
                }
            }
            beforeFinal()
            voice.executeVoicePipelineOnWav(owner, File("not-a-recording.wav"), 1000, preTranscribedText = raw)
        }
        val phase get() = host.stateFlow.value.voicePhase
        val fallback get() = (phase as VoicePhase.Error).recoveryText
        override fun close() = host.dispose()
    }

    @Test fun twoIndependentFinalsTreatTheSecondAsDeletionNotDictation() = runBlocking {
        for (live in listOf(false, true)) Session("").use { f ->
            f.reply = COMMA_TEXT
            f.say(COMMA_TEXT)
            assertEquals(COMMA_TEXT, f.ic.currentText())
            val before = f.requests.size
            f.reply = COMMA_COMMAND + "。"
            f.say(COMMA_COMMAND, liveWrite = live)
            assertEquals("second mic final (live=$live)", "行我知道了。", f.ic.currentText())
            assertEquals("deletion is local, not a prompt", before, f.requests.size)
            assertEquals("commitText('')", f.ic.actionsHistory.last())
            assertFalse(f.ic.actionsHistory.any { it.contains(COMMA_COMMAND) })
            f.say("撤销")
            assertEquals(COMMA_TEXT, f.ic.currentText())
        }
    }

    @Test fun mixedFinalKeepsItsOriginalSentenceBoundaryOrLackOfOne() = runBlocking {
        for ((separator, ending) in listOf("" to "", "" to "。", "。" to "。")) Session("").use { f ->
            val raw = "行，我知道了$separator$COMMA_COMMAND$ending"
            f.reply = raw
            f.say(raw)
            assertEquals("same final separator='$separator'", "行我知道了$separator", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
            f.say("撤销")
            assertEquals("行，我知道了$separator", f.ic.currentText())
        }
    }

    @Test fun unpunctuatedTailIsRemovedInLiveWriteToo() = runBlocking {
        Session("").use { f ->
            val raw = "收到,明天再聊吧把逗号去掉。"
            f.reply = raw
            f.say(raw, liveWrite = true, streamedPrefix = "收到,明天再聊吧")
            assertEquals("收到明天再聊吧", f.ic.currentText())
            assertFalse(f.ic.actionsHistory.any { it.contains("把逗号去掉") })
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun focusedExistingDocumentEditsOnlyTheCurrentSentenceMark() = runBlocking {
        val preceding = "说明，先看这里。🙂"
        Session(preceding + COMMA_TEXT).use { f ->
            f.reply = "删掉逗号"
            f.say("删掉逗号")
            assertEquals(preceding + "行我知道了。", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
        }
    }

    private suspend fun deleteCurrentComma(command: String) = Session(COMMA_TEXT).use { f ->
        f.reply = command
        f.say(command)
        assertEquals(command, "行我知道了。", f.ic.currentText())
        assertEquals(1, f.ic.commits)
        assertEquals("commitText('')", f.ic.actionsHistory.last())
        assertTrue(f.requests.isEmpty())
    }

    @Test fun commandSoftenerStillDeletesTheOnlyComma() = runBlocking {
        deleteCurrentComma("把逗号删掉吧。")
        deleteCurrentComma("删一下这个逗号吧。")
    }

    @Test fun recentDemonstrativeStillDeletesTheOnlyComma() = runBlocking {
        deleteCurrentComma("把刚才那个逗号删掉。")
        deleteCurrentComma("请帮我把刚刚的这个逗号去掉一下吧。")
        val draft = "好，我知道了，先休息。"
        Session(draft).use { f ->
            val command = "把刚才那个逗号删掉吧。"
            f.reply = command
            f.say(command)
            assertEquals(draft, f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
        }
    }

    @Test fun namedSentenceStopDoesNotMatchTheDecimalPoint() = runBlocking {
        Session("参数是3.5。").use { f ->
            f.reply = "把句号去掉"
            f.say("把句号去掉")
            assertEquals("参数是3.5", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun commaInSameSentenceHasToBeChosenWhenThereAreTwo() = runBlocking {
        Session("🙂好，我知道了,先休息。").use { f ->
            val original = f.ic.currentText()
            f.reply = COMMA_COMMAND
            f.say(COMMA_COMMAND)
            assertEquals(original, f.ic.currentText())
            assertEquals(0, f.ic.commits)
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            f.say("第二处")
            assertEquals("🙂好，我知道了先休息。", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun mixedAmbiguityWaitsBeforeWritingAndUndoRestoresOnlyTheDictation() = runBlocking {
        val text = "好，我听到了，也记住了"
        Session("").use { f ->
            f.reply = text + COMMA_COMMAND
            f.say(text + COMMA_COMMAND)
            assertTrue(f.ic.actionsHistory.isEmpty())
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            f.say("第二处")
            assertEquals("好，我听到了也记住了", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            f.say("撤销")
            assertEquals(text, f.ic.currentText())
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun noMatchingMarkOrAnEditedSnapshotNeverWritesTheInstruction() = runBlocking {
        Session("好、我知道了。🙂").use { f ->
            f.reply = COMMA_COMMAND
            f.say(COMMA_COMMAND)
            assertEquals("好、我知道了。🙂", f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
        }
        Session(COMMA_TEXT).use { f ->
            f.reply = COMMA_COMMAND
            f.say(COMMA_COMMAND, beforeFinal = { f.ic.textBuffer.setCharAt(0, '好') })
            assertEquals("好，我知道了。", f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
        }
    }

    @Test fun ordinaryDescriptionsAndAttributedOrExplicitlyLiteralCommandsStayText() = runBlocking {
        for (line in listOf("我是说，标点工具可以把逗号删掉。", "他想了想，最后决定了把逗号删掉。", "开完会，大家商量了把逗号删掉。",
            "“把逗号删掉。”", "他原话是：把逗号删掉。", "不要把逗号删掉。", "把逗号删掉以后再读一遍。",
            "‘把刚才那个逗号删掉吧。’", "先别把刚才那个逗号删掉吧。", "把刚才那个逗号删掉吗？",
            "说明，软件会把刚才那个逗号删掉吧。")) {
            Session(COMMA_TEXT).use { f ->
                f.reply = line
                f.say(line)
                assertEquals(line, COMMA_TEXT + line, f.ic.currentText())
            }
        }
        Session(COMMA_TEXT).use { f ->
            f.say("听写，$COMMA_COMMAND。")
            assertEquals(COMMA_TEXT + COMMA_COMMAND + "。", f.ic.currentText())
        }
    }

    @Test fun moveAcrossOneWordIsOneReversiblePatchNotAnExtraComma() = runBlocking {
        val body = BODY.replace(" ZH Viewer ", "ZH Viewer")
        val moved = body.replace("同时，", "，同时")
        for (command in listOf(MOVE, MOVE_BETWEEN)) Session(body).use { f ->
            f.reply = command
            f.say(command)
            assertEquals(command, moved, f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertEquals("commitText('，同时')", f.ic.actionsHistory.last())
            assertTrue(f.requests.isEmpty())
            f.say("撤销")
            assertEquals(body, f.ic.currentText())
        }
    }

    @Test fun oppositeDirectionPreservesTheActualMarkAndRechecksTheEditor() = runBlocking {
        val text = BODY.replace('，', ',')
        val command = "请将可以之前的逗号挪到可以之后。"
        Session(text).use { f ->
            f.reply = command
            f.say(command)
            assertEquals(text.replace(",可以", "可以,"), f.ic.currentText())
            assertTrue(f.requests.isEmpty())
        }
        Session(text).use { f ->
            f.reply = command
            f.say(command, beforeFinal = { f.ic.textBuffer.setCharAt(0, '新') })
            assertEquals("新" + text.drop(1), f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
        }
    }

    @Test fun mixedMoveKeepsTheParticleAndNeverFlushesTheCommandAsText() = runBlocking {
        for (live in listOf(false, true)) Session("").use { f ->
            f.say(BODY + MOVE_BETWEEN, liveWrite = live, streamedPrefix = if (live) BODY else "")
            assertEquals(BODY.replace("同时，", "，同时"), f.ic.currentText())
            assertFalse(f.ic.actionsHistory.any { it.contains(MOVE_BETWEEN) })
            assertTrue(f.requests.isEmpty())
            f.say("撤销")
            assertEquals(BODY, f.ic.currentText())
        }
    }

    @Test fun moveNeedsBothAnchorsAndNeverGuessesBetweenOccurrences() = runBlocking {
        for (text in listOf(CORRECTED, BODY.replace("同时，", "同时"), BODY.replace("界面", "正文"))) {
            Session(text).use { f ->
                f.say(MOVE_BETWEEN)
                assertTrue(f.phase is VoicePhase.Error)
                assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
                assertEquals(text, f.ic.currentText())
            }
        }
        Session(BODY + BODY).use { f ->
            f.reply = MOVE
            f.say(MOVE)
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.say("第二处")
            assertEquals(BODY + BODY.replace("同时，", "，同时"), f.ic.currentText())
        }
    }

    @Test fun onlyAnExplicitMoveCanReorderText() = runBlocking {
        for (line in listOf("别$MOVE", "他说：$MOVE", "“$MOVE”", "编辑器会$MOVE")) Session(BODY).use { f ->
            f.reply = line
            f.say(line)
            assertEquals(BODY + line, f.ic.currentText())
        }
    }

    @Test fun micMixedPunctuationKeepsParticleAndDiscardsCommand() = runBlocking {
        for (body in listOf(BODY, BODY.replace(" ZH Viewer ", "ZH Viewer"))) Session("").use { f ->
            f.say(body + PUNCTUATE)
            assertEquals(body.replace("吧同时", "吧，同时"), f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
            f.say("撤销")
            assertEquals(body, f.ic.currentText())
        }
    }

    @Test fun micNextTurnPunctuationOnlyInsertsAtBoundary() = runBlocking {
        Session("").use { f ->
            f.say(BODY)
            assertEquals(BODY, f.ic.currentText())
            f.say(PUNCTUATE)
            assertEquals(CORRECTED, f.ic.currentText())
            assertEquals("commitText('，')", f.ic.actionsHistory.last())
            f.say(PUNCTUATE)
            assertEquals(CORRECTED, f.ic.currentText())
            f.say("撤销")
            assertEquals(BODY, f.ic.currentText())
        }
    }

    @Test fun quotedCommandsAreLiteralAndMissingAnchorsNeverConsumeProse() = runBlocking {
        for (quote in listOf("他说，$PUNCTUATE", "“$PUNCTUATE”", "例句：「$PUNCTUATE」", "假如$PUNCTUATE")) {
            Session(BODY).use { f ->
                f.say(quote)
                assertEquals(BODY + quote, f.ic.currentText())
                assertTrue(f.requests.isEmpty())
            }
        }
        for (text in listOf("界面需要重做同时要提速。", "界面吧\n同时", "并非相关内容")) {
            Session(text).use { f ->
                f.say(PUNCTUATE)
                assertTrue(f.phase is VoicePhase.Error)
                assertEquals(text, f.ic.currentText())
                assertTrue(f.ic.actionsHistory.isEmpty())
            }
        }
    }

    @Test fun existingDocumentAndSpokenAmbiguityUseNumberedChoices() = runBlocking {
        val first = "标题🙂界面同时\n"
        for (mixed in listOf(false, true)) Session(if (mixed) "" else first + BODY).use { f ->
            f.say(if (mixed) first + BODY + PUNCTUATE else PUNCTUATE)
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.say("第二处")
            assertEquals(first + CORRECTED, f.ic.currentText())
            f.say("撤销")
            assertEquals(first + BODY, f.ic.currentText())
        }
        Session(first + BODY).use { f ->
            f.say(PUNCTUATE)
            f.ic.textBuffer[0] = '新'
            f.say("第一处")
            assertTrue(f.ic.actionsHistory.isEmpty())
        }
        Session(first + BODY).use { f ->
            f.select(first.length)
            f.say(PUNCTUATE)
            assertEquals(first + CORRECTED, f.ic.currentText())
            assertEquals(1, f.ic.commits)
        }
    }

    @Test fun reversedAndWindowRelativeUtf16SelectionsKeepBothNeighbours() = runBlocking {
        val prefix = "私有前缀🙂"
        val suffix = "私有后缀"
        for (reverse in listOf(false, true)) Session(prefix + SOURCE + suffix).use { f ->
            f.ic.windowOffset = prefix.length - 2
            f.ic.unavailable = Build.VERSION.SDK_INT >= 31
            if (!reverse) f.ic.selectionRead = { null }
            val a = prefix.length
            val b = a + SOURCE.length
            if (reverse) f.select(b, a) else f.select(a, b)
            f.say()
            assertEquals("${f.phase}", prefix + NOTICE + suffix, f.ic.currentText())
            assertFalse(f.requests.single().contains("私有"))
            assertTrue(f.requests.single().contains(SOURCE))
            f.say("撤销")
            assertEquals(prefix + SOURCE + suffix, f.ic.currentText())
        }
    }

    @Test fun selectedTextAloneUsesNoInventedOffsetOrUndo() = runBlocking {
        for (reject in listOf(false, true)) Session("前缀" + SOURCE + "后").use { f ->
            f.ic.unavailable = true
            f.ic.rejectWrite = reject
            f.select(2, 2 + SOURCE.length)
            f.say()
            assertEquals("前缀" + (if (reject) SOURCE else NOTICE) + "后", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.host.undoSnapshots.isEmpty())
            if (reject) {
                assertEquals(NOTICE, f.fallback)
                assertEquals(2 + SOURCE.length, f.ic.cursorStart)
                assertEquals(f.ic.cursorEnd, f.ic.cursorStart)
            } else assertTrue(f.phase is VoicePhase.SuccessToast)
        }
    }

    @Test fun unknownConflictingOrPrivateSelectionIsNotSentOrEdited() = runBlocking {
        val cases = mutableListOf("empty", "conflict", "callback", "disabled", "ignore")
        if (Build.VERSION.SDK_INT >= 31) cases.add("window")
        for (mode in cases) Session().use { f ->
            f.select()
            when (mode) {
                "empty" -> { f.ic.unavailable = true; f.ic.selectionRead = { null } }
                "conflict" -> f.ic.selectionRead = { "另一段" }
                "callback" -> f.voice.onSelectionUpdated(0, 0, 1, SOURCE.length + 1, -1, -1)
                "window" -> { f.ic.windowOffset = 0; f.ic.mismatch = true }
                "disabled" -> f.host.repository.updateSettings { it.copy(useSurroundingContext = false) }
                "ignore" -> f.host.stateFlow.value = f.host.stateFlow.value.copy(ignoreSelectionForThisTurn = true)
            }
            f.say()
            assertTrue(mode, f.requests.isEmpty())
            assertEquals(mode, 0, f.ic.commits)
            assertEquals(mode, SOURCE, f.ic.currentText())
            assertNotEquals(COMMAND, f.fallback)
        }
    }

    @Test fun lateReplyMustNotFollowFocusOrAnotherSelection() = runBlocking {
        for (mode in listOf("binding", "token", "text", "offset")) Session(SOURCE + SOURCE).use { f ->
            f.select(0, SOURCE.length)
            val other = Editor(SOURCE)
            f.duringRequest = {
                when (mode) {
                    "binding" -> f.host.mockConnection = other
                    "token" -> f.host.stateFlow.value = f.host.stateFlow.value.copy(inputSessionToken = 8)
                    "text" -> f.ic.textBuffer[0] = '上'
                    "offset" -> { f.ic.cursorStart = SOURCE.length; f.ic.cursorEnd = SOURCE.length * 2 }
                }
            }
            f.say()
            assertTrue(mode, f.ic.actionsHistory.isEmpty() && other.actionsHistory.isEmpty())
            assertEquals(mode, 0, f.ic.commits + other.commits)
            if (mode == "text" || mode == "offset") assertEquals(NOTICE, f.fallback)
            else assertNotEquals(NOTICE, (f.phase as? VoicePhase.Error)?.recoveryText)
        }
    }

    @Test fun lyingAcknowledgementOrLostPostReadNeverRetries() = runBlocking {
        for (noop in listOf(true, false)) Session().use { f ->
            f.select()
            f.ic.ignoreCommit = noop
            if (!noop) f.ic.afterCommit = { f.ic.unavailable = true; f.ic.selectionRead = { null } }
            f.say()
            assertEquals(1, f.ic.commits)
            assertEquals(if (noop) SOURCE else NOTICE, f.ic.currentText())
            assertEquals(NOTICE, f.fallback)
            assertTrue(f.host.undoSnapshots.isEmpty())
            assertEquals(f.ic.textBuffer.length, f.ic.cursorStart)
            assertEquals(f.ic.cursorEnd, f.ic.cursorStart)
        }
    }

    @Test fun precedingVerifiedSentenceOnlyAndNoGuessFromAnExistingDocument() = runBlocking {
        Session("私有前言").use { f ->
            f.say("听写，其他内容。")
            f.say("听写，$SOURCE")
            f.say()
            assertEquals("私有前言其他内容。$NOTICE", f.ic.currentText())
            assertFalse(f.requests.single().contains("其他内容"))
            assertFalse(f.requests.single().contains("私有前言"))
            f.say("撤销")
            assertEquals("私有前言其他内容。$SOURCE", f.ic.currentText())
        }
        Session().use { f ->
            f.say()
            assertTrue(f.requests.isEmpty())
            assertEquals(SOURCE, f.ic.currentText())
            assertEquals("", f.fallback)
        }
    }

    @Test fun echoAndChangedNumbersAreNotCommitted() = runBlocking {
        for (reply in listOf(COMMAND, COMMAND.dropLast(1), SOURCE, "通知：下午 4 点到 3 点开会。")) Session().use { f ->
            f.select()
            f.reply = reply
            f.say()
            assertEquals(0, f.ic.commits)
            assertEquals(if (reply.startsWith("通知")) reply else "", f.fallback)
        }
    }

    @Test fun cancelledSelectionBeatsStaleExtractionEvenWhenAllOtherReadsAreUnavailable() = runBlocking {
        Session().use { f ->
            f.ic.unavailable = false
            f.ic.selectionRead = { null }
            f.ic.cursorStart = 0 // extracted view is stale, no new selection on the UI
            f.voice.onSelectionUpdated(0, SOURCE.length, SOURCE.length, SOURCE.length, -1, -1)
            f.say()
            assertTrue(f.requests.isEmpty())
            assertEquals(0, f.ic.commits)
        }
    }

    @Test fun lastSentenceDoesNotIncludeEarlierTurnsWithoutChinesePunctuation() = runBlocking {
        for (prior in listOf("Private note.", "不该发送的上轮口述")) Session("").use { f ->
            f.say("听写，$prior")
            f.say("听写，$SOURCE")
            f.say()
            assertFalse(f.requests.single().contains(prior))
            assertEquals(prior + NOTICE, f.ic.currentText())
            f.say("撤销")
            assertEquals(prior + SOURCE, f.ic.currentText())
        }
    }

    @Test fun movedCaretAloneDoesNotForceGuessingButChangedTextInvalidatesSpeech() = runBlocking {
        for (changed in listOf(false, true)) Session("前言").use { f ->
            f.say("听写，$SOURCE")
            f.ic.cursorStart = 0
            f.ic.cursorEnd = 0
            f.voice.onSelectionUpdated(2 + SOURCE.length, 2 + SOURCE.length, 0, 0, -1, -1)
            if (changed) f.ic.textBuffer[0] = '序'
            f.say()
            if (changed) {
                assertTrue(f.requests.isEmpty())
                assertEquals("序言$SOURCE", f.ic.currentText())
            } else {
                assertFalse(f.requests.single().contains("前言"))
                assertEquals("前言$NOTICE", f.ic.currentText())
            }
        }
    }

    @Test fun explicitBriefIsNotAuthorityToSendSelectedMaterial() = runBlocking {
        Session("私有草稿").use { f ->
            f.select()
            f.reply = "会议取消通知：本次会议已取消。"
            f.say("帮我写一个通知，刚才的会议取消了。")
            assertFalse(f.requests.single().contains("私有草稿"))
            assertEquals(f.reply, f.fallback)
            assertEquals(0, f.ic.commits)
        }
    }

    @Test fun explicitSourceAfterWritingRequestRequiresVerifiedSpeech() = runBlocking {
        for (reference in listOf("刚才那段口述", "刚才说的一句话", "上面的一段文字", "刚刚的口述")) {
            val command = "帮我写一个通知，内容用$reference。"
            Session("").use { f ->
                f.say("听写，私有上轮")
                val prefix = if (reference.contains('句')) "同轮上句。" else ""
                f.say("听写，$prefix$SOURCE")
                f.say(command)
                assertTrue(reference, f.requests.single().contains(SOURCE))
                assertFalse(reference, f.requests.single().contains("私有上轮"))
                assertFalse(reference, f.requests.single().contains("同轮上句"))
                assertEquals("私有上轮" + prefix + NOTICE, f.ic.currentText())
            }
            Session(SOURCE).use { f ->
                f.say(command)
                assertTrue(f.requests.isEmpty())
                assertEquals(0, f.ic.commits)
            }
        }
    }

    @Test fun frozenLiveWritePreservesLongGeneratedDraftInsteadOfCommand() = runBlocking {
        Session("").use { f ->
            f.say("听写，$SOURCE")
            f.reply = NOTICE + "请准时参会。".repeat(90)
            f.say(freeze = true)
            assertEquals(f.reply, f.fallback)
            assertEquals(SOURCE, f.ic.currentText())
            assertEquals(1, f.ic.commits)
        }
    }

    @Test fun longValidNoticeIsAvailableForManualReplacement() = runBlocking {
        Session().use { f ->
            f.select()
            f.reply = NOTICE + "请准时参会。".repeat(90)
            f.say()
            assertEquals(f.reply, f.fallback)
            assertEquals(0, f.ic.commits)
        }
    }

    @Test fun selectedSentenceIsTheOnlyMaterial() = runBlocking {
        Session().use { f ->
            f.select()
            f.say()
            assertEquals("${f.phase}", NOTICE, f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.single().contains(SOURCE))
            assertTrue(f.requests.single().contains(COMMAND))
            assertTrue(f.phase is VoicePhase.SuccessToast)
        }
    }

    @Test fun priorSpeechSelectionBecomesUnreadableAfterSetSelection() = runBlocking {
        Session("").use { f ->
            f.say("听写，$SOURCE")
            assertEquals(SOURCE, f.ic.currentText())
            f.ic.loseReadsOnSelect = true
            f.say()
            assertEquals("${f.phase} ${f.ic.actionsHistory} cursor=${f.ic.cursorStart}..${f.ic.cursorEnd}", NOTICE, f.fallback)
            assertEquals(SOURCE, f.ic.currentText())
            assertEquals(SOURCE.length, f.ic.cursorStart)
            assertEquals(f.ic.cursorEnd, f.ic.cursorStart)
            assertEquals(1, f.ic.commits)
            f.ic.commitText("继续", 1)
            assertEquals(SOURCE + "继续", f.ic.currentText())
        }
    }

    @Test fun selectedRejectedWriteOffersNoticeNotInstruction() = runBlocking {
        Session().use { f ->
            f.select()
            f.ic.rejectWrite = true
            f.say()
            assertEquals("${f.phase}", NOTICE, f.fallback)
            assertEquals(SOURCE, f.ic.currentText())
            assertEquals(SOURCE.length, f.ic.cursorStart)
            assertEquals(f.ic.cursorEnd, f.ic.cursorStart)
        }
    }
}
