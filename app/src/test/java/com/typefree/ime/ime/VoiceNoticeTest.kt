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
        const val MEETING = "下午3点到4点开会。"
        const val BULLETIN = "会议通知\n时间：下午3点到4点\n请大家准时参会。"
        const val COMMAND = "把刚才那句话转成一个会议通知。"
        const val NOTICE = "会议通知：请大家于下午 3 点到 4 点参加会议。"
        const val COMMA_TEXT = "行，我知道了。"
        const val COMMA_COMMAND = "把逗号删掉"
    }

    private class Editor(text: String) : SimulatedEditorInputConnection(text) {
        var loseReadsOnSelect = false
        // IMEs cannot assume composing text is private: it is visible in the host buffer.
        private var composingStart: Int? = null
        val composingWrites = mutableListOf<String>()
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val start = composingStart ?: cursorStart
            composingWrites += text.toString()
            textBuffer.replace(start, cursorEnd, text.toString())
            cursorEnd = start + text.toString().length
            cursorStart = cursorEnd
            composingStart = start
            return true
        }
        override fun finishComposingText(): Boolean {
            composingStart = null
            return true
        }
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

    private class Session(text: String = SOURCE, model: Boolean = true) : AutoCloseable {
        val ic = Editor(text)
        val requests = mutableListOf<String>()
        fun materialRequest(): String {
            assertEquals(2, requests.size)
            val input = com.google.gson.JsonParser.parseString(requests.first()).asJsonObject["messages"].asJsonArray[1].asJsonObject
            assertFalse(com.google.gson.JsonParser.parseString(input["content"].asString).asJsonObject.has("material"))
            return requests.last()
        }
        var dictate = false
        var compose = false
        var reply = NOTICE
        var duringRequest: () -> Unit = {}
        var unavailableModel = false
        val host = FullSimulatedImeHost(aiEngine = AiPipelineEngine(httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "voice.invalid")
                val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                requests += body
                duringRequest()
                if (unavailableModel) throw java.io.IOException("synthetic unavailable")
                val user = com.google.gson.JsonParser.parseString(body).asJsonObject["messages"].asJsonArray[1].asJsonObject
                val input = com.google.gson.JsonParser.parseString(user["content"].asString).asJsonObject
                val raw = input["speech"].asString
                fun result(op: String, scope: String = "turn", anchor: String = "", text: String = "", cue: String = raw) =
                    Gson().toJson(mapOf("op" to op, "scope" to scope, "anchor" to anchor, "text" to text, "instruction" to cue, "state" to "final"))
                val answer = when {
                    input.has("material") -> result("replace", input["scope"].asString, input["material"].asString, reply)
                    dictate || (raw == reply && raw != COMMAND) -> result("dictate", cue = "")
                    compose -> result("append", text = reply)
                    else -> result("need", if (input["available"].asJsonArray.any { it.asString == "selection" }) "selection" else "sentence")
                }
                val json = Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to answer), "finish_reason" to "stop"))))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(json.toResponseBody()).build()
            }.build()), initialState = ImeUiState(inputSessionToken = 7, currentInputType = 1), mockConnection = ic)
        val voice = VoiceController(host, { error("no microphone") }, {}, {})
        init {
            host.repository.updateSettings { it.copy(pipelineMode = PipelineMode.DUAL_STAGE, useSurroundingContext = true,
                llmConfig = it.llmConfig.copy(enabled = model, apiKey = "synthetic", baseUrl = "https://voice.invalid/v1")) }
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
                        streamedPrefix: String = "", frames: List<LiveTranscript> = emptyList(),
                        beforeFinal: () -> Unit = {}) {
            val owner = voice.beginRecordingGeneration()
            voice.prepareSpeech(owner, host.readSelectedTextSafely())
            if (freeze || liveWrite || frames.isNotEmpty()) {
                val live = StreamingComposer(InputConnectionEditorBridge { host.currentInputConnection() })
                live.startSession(ic.cursorStart)
                VoiceController::class.java.getDeclaredField("activeComposer").apply { isAccessible = true }.set(voice, live)
                if (streamedPrefix.isNotEmpty()) live.onTranscriptUpdate(LiveTranscript(finalized = streamedPrefix), forceFlush = true)
                for (frame in frames) live.onTranscriptUpdate(frame, forceFlush = true)
                if (freeze) {
                    ic.cursorStart = 0
                    ic.cursorEnd = 0
                    voice.onSelectionUpdated(SOURCE.length, SOURCE.length, 0, 0, -1, -1)
                    assertTrue(live.wasFrozenDuringSession)
                }
            }
            beforeFinal()
            withReviewDriver(host.stateFlow, { card ->
                val item = card.items.single()
                val selected = ic.currentText().substring(minOf(ic.cursorStart, ic.cursorEnd), maxOf(ic.cursorStart, ic.cursorEnd))
                if (selected.isNotEmpty()) assertEquals(selected, item.old)
                else assertTrue(item.old == SOURCE || item.old == MEETING)
                assertTrue(card.choose(0))
            }) {
                voice.executeVoicePipelineOnWav(owner, File("not-a-recording.wav"), 1000, preTranscribedText = raw)
            }
        }
        val phase get() = host.stateFlow.value.voicePhase
        val fallback get() = (phase as VoicePhase.Error).recoveryText
        override fun close() = host.dispose()
    }

    // The explicit no-model path must retain the pre-existing local, zero-egress grammar.
    private fun localSession(text: String) = Session(text, model = false)

    @Test fun twoIndependentFinalsTreatTheSecondAsDeletionNotDictation() = runBlocking {
        for (live in listOf(false, true)) localSession("").use { f ->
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
        for ((separator, ending) in listOf("" to "", "" to "。", "。" to "。")) localSession("").use { f ->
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
        localSession("").use { f ->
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
        localSession(preceding + COMMA_TEXT).use { f ->
            f.reply = "删掉逗号"
            f.say("删掉逗号")
            assertEquals(preceding + "行我知道了。", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
        }
    }

    private suspend fun deleteCurrentComma(command: String) = localSession(COMMA_TEXT).use { f ->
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
        localSession(draft).use { f ->
            val command = "把刚才那个逗号删掉吧。"
            f.reply = command
            f.say(command)
            assertEquals(draft, f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
        }
    }

    @Test fun namedSentenceStopDoesNotMatchTheDecimalPoint() = runBlocking {
        localSession("参数是3.5。").use { f ->
            f.reply = "把句号去掉"
            f.say("把句号去掉")
            assertEquals("参数是3.5", f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun commaInSameSentenceHasToBeChosenWhenThereAreTwo() = runBlocking {
        localSession("🙂好，我知道了,先休息。").use { f ->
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
        localSession("").use { f ->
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
        localSession("好、我知道了。🙂").use { f ->
            f.reply = COMMA_COMMAND
            f.say(COMMA_COMMAND)
            assertEquals("好、我知道了。🙂", f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
        }
        localSession(COMMA_TEXT).use { f ->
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
            localSession(COMMA_TEXT).use { f ->
                f.reply = line
                f.say(line)
                assertEquals(line, COMMA_TEXT + line, f.ic.currentText())
            }
        }
        localSession(COMMA_TEXT).use { f ->
            f.say("听写，$COMMA_COMMAND。")
            assertEquals(COMMA_TEXT + COMMA_COMMAND + "。", f.ic.currentText())
        }
    }

    @Test fun moveAcrossOneWordIsOneReversiblePatchNotAnExtraComma() = runBlocking {
        val body = BODY.replace(" ZH Viewer ", "ZH Viewer")
        val moved = body.replace("同时，", "，同时")
        for (command in listOf(MOVE, MOVE_BETWEEN)) localSession(body).use { f ->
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
        localSession(text).use { f ->
            f.reply = command
            f.say(command)
            assertEquals(text.replace(",可以", "可以,"), f.ic.currentText())
            assertTrue(f.requests.isEmpty())
        }
        localSession(text).use { f ->
            f.reply = command
            f.say(command, beforeFinal = { f.ic.textBuffer.setCharAt(0, '新') })
            assertEquals("新" + text.drop(1), f.ic.currentText())
            assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
        }
    }

    @Test fun mixedMoveKeepsTheParticleAndNeverFlushesTheCommandAsText() = runBlocking {
        for (live in listOf(false, true)) localSession("").use { f ->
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
            localSession(text).use { f ->
                f.say(MOVE_BETWEEN)
                assertTrue(f.phase is VoicePhase.Error)
                assertTrue(f.ic.actionsHistory.isEmpty() && f.requests.isEmpty())
                assertEquals(text, f.ic.currentText())
            }
        }
        localSession(BODY + BODY).use { f ->
            f.reply = MOVE
            f.say(MOVE)
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.say("第二处")
            assertEquals(BODY + BODY.replace("同时，", "，同时"), f.ic.currentText())
        }
    }

    @Test fun onlyAnExplicitMoveCanReorderText() = runBlocking {
        for (line in listOf("别$MOVE", "他说：$MOVE", "“$MOVE”", "编辑器会$MOVE")) localSession(BODY).use { f ->
            f.reply = line
            f.say(line)
            assertEquals(BODY + line, f.ic.currentText())
        }
    }

    @Test fun micMixedPunctuationKeepsParticleAndDiscardsCommand() = runBlocking {
        for (body in listOf(BODY, BODY.replace(" ZH Viewer ", "ZH Viewer"))) localSession("").use { f ->
            f.say(body + PUNCTUATE)
            assertEquals(body.replace("吧同时", "吧，同时"), f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.requests.isEmpty())
            f.say("撤销")
            assertEquals(body, f.ic.currentText())
        }
    }

    @Test fun micNextTurnPunctuationOnlyInsertsAtBoundary() = runBlocking {
        localSession("").use { f ->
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
            localSession(BODY).use { f ->
                f.say(quote)
                assertEquals(BODY + quote, f.ic.currentText())
                assertTrue(f.requests.isEmpty())
            }
        }
        for (text in listOf("界面需要重做同时要提速。", "界面吧\n同时", "并非相关内容")) {
            localSession(text).use { f ->
                f.say(PUNCTUATE)
                assertTrue(f.phase is VoicePhase.Error)
                assertEquals(text, f.ic.currentText())
                assertTrue(f.ic.actionsHistory.isEmpty())
            }
        }
    }

    @Test fun existingDocumentAndSpokenAmbiguityUseNumberedChoices() = runBlocking {
        val first = "标题🙂界面同时\n"
        for (mixed in listOf(false, true)) localSession(if (mixed) "" else first + BODY).use { f ->
            f.say(if (mixed) first + BODY + PUNCTUATE else PUNCTUATE)
            assertTrue((f.phase as VoicePhase.Error).message.contains("第几处"))
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.say("第二处")
            assertEquals(first + CORRECTED, f.ic.currentText())
            f.say("撤销")
            assertEquals(first + BODY, f.ic.currentText())
        }
        localSession(first + BODY).use { f ->
            f.say(PUNCTUATE)
            f.ic.textBuffer[0] = '新'
            f.say("第一处")
            assertTrue(f.ic.actionsHistory.isEmpty())
        }
        localSession(first + BODY).use { f ->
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
            assertFalse(f.materialRequest().contains("私有"))
            assertTrue(f.materialRequest().contains(SOURCE))
            f.say("撤销")
            assertEquals(prefix + SOURCE + suffix, f.ic.currentText())
        }
    }

    @Test fun selectedTextAloneCannotAuthorizeAnIrreversibleCommit() = runBlocking {
        for (reject in listOf(false, true)) Session("前缀" + SOURCE + "后").use { f ->
            f.ic.unavailable = true
            f.ic.rejectWrite = reject
            f.select(2, 2 + SOURCE.length)
            f.say()
            assertEquals("前缀" + SOURCE + "后", f.ic.currentText())
            assertEquals(0, f.ic.commits)
            assertTrue(f.host.undoSnapshots.isEmpty())
            assertFalse(f.requests.single().contains(SOURCE))
            assertTrue(f.phase is VoicePhase.Error)
            assertEquals(2, f.ic.cursorStart)
            assertEquals(2 + SOURCE.length, f.ic.cursorEnd)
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
            assertEquals(1, f.requests.size)
            assertFalse(f.requests.first().contains(SOURCE))
            assertNotEquals(NOTICE, (f.phase as? VoicePhase.Error)?.recoveryText)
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
            assertFalse(f.materialRequest().contains("其他内容"))
            assertFalse(f.materialRequest().contains("私有前言"))
            f.say("撤销")
            assertEquals("私有前言其他内容。$SOURCE", f.ic.currentText())
        }
        Session().use { f ->
            f.say()
            assertFalse(f.requests.single().contains(SOURCE))
            assertEquals(SOURCE, f.ic.currentText())
            assertEquals(0, f.ic.commits)
            assertEquals("会议通知\n时间：待确认\n内容：待补充", f.fallback)
            assertFalse(f.fallback.contains(SOURCE) || f.fallback.contains(COMMAND))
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
            assertFalse(f.materialRequest().contains(prior))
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
                assertFalse(f.requests.single().contains(SOURCE))
                assertEquals("序言$SOURCE", f.ic.currentText())
            } else {
                assertFalse(f.materialRequest().contains("前言"))
                assertEquals("前言$NOTICE", f.ic.currentText())
            }
        }
    }

    @Test fun explicitBriefIsNotAuthorityToSendSelectedMaterial() = runBlocking {
        Session("私有草稿").use { f ->
            f.select()
            f.compose = true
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
                assertTrue(reference, f.materialRequest().contains(SOURCE))
                assertFalse(reference, f.materialRequest().contains("私有上轮"))
                assertFalse(reference, f.materialRequest().contains("同轮上句"))
                assertEquals("私有上轮" + prefix + NOTICE, f.ic.currentText())
            }
            Session(SOURCE).use { f ->
                f.say(command)
                assertFalse(f.requests.single().contains(SOURCE))
                assertEquals(0, f.ic.commits)
            }
        }
    }

    @Test fun frozenCaretRejectsBeforeSendingMaterial() = runBlocking {
        Session("").use { f ->
            f.say("听写，$SOURCE")
            f.reply = NOTICE + "请准时参会。".repeat(90)
            f.say(freeze = true)
            assertTrue(f.requests.isEmpty())
            assertEquals("", f.fallback)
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

    @Test fun dictateModeRewritesOnlyTheSelectedMeetingAndUndoesIt() = runBlocking {
        val prefix = "前项🙂"
        val suffix = "后项"
        for (source in listOf(MEETING, MEETING.dropLast(1))) Session(prefix + source + suffix).use { f ->
            f.ic.cursorStart = prefix.length
            f.ic.cursorEnd = prefix.length + source.length
            f.voice.onSelectionUpdated(0, 0, f.ic.cursorStart, f.ic.cursorEnd, -1, -1)
            assertEquals(VoiceIntentMode.DICTATE, f.host.stateFlow.value.activeIntentMode)
            f.reply = BULLETIN
            f.say()
            assertEquals(prefix + BULLETIN + suffix, f.ic.currentText())
            assertTrue(f.phase is VoicePhase.SuccessToast)
            assertEquals(1, f.ic.commits)
            val request = f.materialRequest()
            assertTrue(request.contains(source) && request.contains(COMMAND))
            assertFalse(request.contains(prefix) || request.contains(suffix))
            f.say("撤销")
            assertEquals(prefix + source + suffix, f.ic.currentText())
        }
    }

    @Test fun continuousMeetingRequestNeverCommitsAnInstructionEvenTemporarily() = runBlocking {
        for (live in listOf(false, true)) Session("前项🙂").use { f ->
            f.reply = MEETING
            f.say(MEETING)
            assertEquals("前项🙂" + MEETING, f.ic.currentText())
            f.reply = BULLETIN
            val frames = if (!live) emptyList() else listOf(
                LiveTranscript(interim = "把刚才那句话"), LiveTranscript(finalized = COMMAND))
            f.say(liveWrite = live, frames = frames) {
                assertEquals("前项🙂" + MEETING, f.ic.currentText())
                assertTrue(f.ic.composingWrites.isEmpty())
                assertEquals(1, f.ic.commits)
            }
            assertEquals("前项🙂" + BULLETIN, f.ic.currentText())
            assertFalse(f.ic.actionsHistory.toString(), f.ic.actionsHistory.any { it.contains(COMMAND) })
            assertEquals(2, f.ic.commits)
            f.say("撤销")
            assertEquals("前项🙂" + MEETING, f.ic.currentText())
        }
    }

    @Test fun everyPartialTransformStaysOutOfBothEditorChannels() {
        for (raw in listOf(COMMAND, "将前一句整理成一份会议通知。", "请帮我把这段话转为一封邮件。",
                "上一段改写成正式的公告", "麻烦替我转换成一篇文章", "选中内容生成一个邀请函", "撤销", COMMA_COMMAND, MOVE)) {
            val editor = Editor(MEETING)
            val live = StreamingComposer(InputConnectionEditorBridge { editor })
            live.startSession(editor.cursorStart)
            for (end in 1..raw.length) {
                val split = end / 2
                live.onTranscriptUpdate(LiveTranscript(raw.take(split), raw.substring(split, end)), forceFlush = true)
                assertEquals("$raw at $end", MEETING, editor.currentText())
            }
            live.onTranscriptUpdate(LiveTranscript(finalized = raw), forceFlush = true)
            assertEquals(MEETING, editor.currentText())
            assertTrue(editor.composingWrites.isEmpty())
            assertEquals(0, editor.commits)
        }
    }

    @Test fun ordinaryFramesStayInPreviewUntilFinalAndCanRepeatOrDisambiguate() {
        val editor = Editor("")
        val live = StreamingComposer(InputConnectionEditorBridge { editor })
        for (raw in listOf("沿河走。", "沿河走。", "刚才那句话很有趣。", "在公园散步。",
                "把窗户打开。", "将来再谈。", "他说：“$COMMAND”", "不要$COMMAND")) {
            val before = editor.currentText()
            live.startSession(editor.cursorStart)
            if (raw.startsWith("刚才")) {
                live.onTranscriptUpdate(LiveTranscript(interim = "刚才那句话"))
                assertEquals(before, editor.currentText())
            }
            assertFalse(live.onTranscriptUpdate(LiveTranscript(interim = raw)))
            assertEquals(before, editor.currentText())
            live.onTranscriptUpdate(LiveTranscript(finalized = raw))
            assertEquals(before, editor.currentText())
            live.onRecordingFinished(raw, needsPolishing = false)
            assertEquals(before + raw, editor.currentText())
        }
    }

    @Test fun splitOrdinaryClauseAndMixedCommandWaitForSemanticBoundary() = runBlocking {
        val editor = Editor("")
        val live = StreamingComposer(InputConnectionEditorBridge { editor })
        live.startSession(0)
        assertFalse(live.onTranscriptUpdate(LiveTranscript(finalized = "在", interim = "公园散步。")))
        assertEquals("", editor.currentText())
        localSession("").use { f ->
            f.say(COMMA_TEXT + COMMA_COMMAND, frames = listOf(LiveTranscript(finalized = COMMA_TEXT),
                LiveTranscript(COMMA_TEXT, "把逗号"), LiveTranscript(finalized = COMMA_TEXT + COMMA_COMMAND))) {
                assertEquals("", f.ic.currentText())
                assertTrue(f.ic.composingWrites.isEmpty())
                assertEquals(0, f.ic.commits)
            }
            assertEquals("行我知道了。", f.ic.currentText())
            assertFalse(f.ic.actionsHistory.any { it.contains(COMMA_COMMAND) })
            f.say("撤销")
            assertEquals(COMMA_TEXT, f.ic.currentText())
        }
    }

    @Test fun commandFrameCannotEscapeThroughPendingFlushOrUnstableTail() {
        val editor = Editor(MEETING)
        val live = StreamingComposer(InputConnectionEditorBridge { editor })
        live.startSession(editor.cursorStart)
        live.onTranscriptUpdate(LiveTranscript(finalized = COMMAND, interim = "嗯"))
        live.onTranscriptUpdate(LiveTranscript(interim = COMMAND))
        live.onRecordingFinished(needsPolishing = true)
        assertEquals(MEETING, editor.currentText())
        live.startSession(editor.cursorStart)
        live.onTranscriptUpdate(LiveTranscript(finalized = COMMAND))
        live.onRecordingFinished("", needsPolishing = true)
        assertEquals(MEETING, editor.currentText())
        assertEquals(0, editor.commits)
        assertTrue(editor.composingWrites.isEmpty())
    }

    @Test fun streamedQuotationNegationAndPrefixThatBecomesDictationSurviveFinalAndUndo() = runBlocking {
        for (raw in listOf("他说：“$COMMAND”", "不要$COMMAND", "把窗户打开", "上一个路口见。")) {
            Session(MEETING).use { f ->
                f.reply = raw
                f.say(raw, frames = listOf(LiveTranscript(interim = raw.take(1)), LiveTranscript(finalized = raw)))
                assertEquals(MEETING + raw, f.ic.currentText())
                assertEquals(1, f.ic.commits)
                f.say("撤销")
                assertEquals(MEETING, f.ic.currentText())
            }
        }
    }

    @Test fun liveEditAndSpokenUndoNeverCommitTheirInstructions() = runBlocking {
        for ((original, command, expected) in listOf(Triple(COMMA_TEXT, COMMA_COMMAND, "行我知道了。"),
                Triple(BODY, PUNCTUATE, CORRECTED), Triple(BODY, MOVE, BODY.replace("吧同时，", "吧，同时")),
                Triple(MEETING, "4点改成5点。", "下午3点到5点开会。"))) {
            localSession(original).use { f ->
                f.say(command, frames = listOf(LiveTranscript(interim = command.dropLast(1)), LiveTranscript(finalized = command)))
                assertEquals(expected, f.ic.currentText())
                assertEquals(1, f.ic.commits)
                f.say("撤销", frames = listOf(LiveTranscript(interim = "撤"), LiveTranscript(finalized = "撤销")))
                assertEquals(original, f.ic.currentText())
                assertEquals(2, f.ic.commits)
                assertTrue(f.ic.composingWrites.isEmpty())
            }
        }
    }

    @Test fun ambiguousLiveRemovalHoldsWithoutWritingAndAcceptsSpokenChoice() = runBlocking {
        val original = "甲，乙，丙。"
        localSession(original).use { f ->
            f.say(COMMA_COMMAND, frames = listOf(LiveTranscript(finalized = COMMA_COMMAND)))
            assertTrue(f.phase is VoicePhase.Error)
            assertEquals(0, f.ic.commits)
            f.say("第二处", frames = listOf(LiveTranscript(finalized = "第二处")))
            assertEquals("甲，乙丙。", f.ic.currentText())
            assertEquals(1, f.ic.commits)
        }
    }

    @Test fun explicitPreviousSentenceOrTurnUsesOnlyVerifiedSpeech() = runBlocking {
        for (command in listOf("将前一句整理成一份会议通知。", "把上一段转为会议通知。")) Session("邻居").use { f ->
            f.say("听写，早先一轮。")
            f.say("听写，$MEETING")
            f.reply = BULLETIN
            f.say(command)
            assertEquals("邻居早先一轮。" + BULLETIN, f.ic.currentText())
            val request = f.materialRequest()
            assertTrue(request.contains(MEETING))
            assertFalse(request.contains("邻居") || request.contains("早先一轮"))
            f.say("撤销")
            assertEquals("邻居早先一轮。" + MEETING, f.ic.currentText())
        }
    }

    @Test fun lostMeetingSelectionCannotBeInventedOrSentAsMaterial() = runBlocking {
        Session(MEETING).use { f ->
            f.select()
            f.ic.unavailable = true
            f.ic.selectionRead = { null }
            f.say()
            assertEquals(MEETING, f.ic.currentText())
            assertTrue(f.requests.isEmpty() && f.ic.actionsHistory.isEmpty())
            assertTrue(f.fallback.contains("会议通知"))
            assertFalse(f.fallback.contains(MEETING) || f.fallback.contains(COMMAND))
        }
    }

    @Test fun failedMeetingGenerationOffersLocalPreviewWithoutChangingText() = runBlocking {
        for (selected in listOf(true, false)) Session(if (selected) MEETING else "").use { f ->
            if (selected) f.select() else f.say("听写，$MEETING")
            val writes = f.ic.commits
            f.unavailableModel = true
            f.say()
            assertEquals(MEETING, f.ic.currentText())
            assertEquals(writes, f.ic.commits)
            assertTrue(f.fallback.contains("会议通知") && f.fallback.contains(MEETING))
            assertFalse(f.fallback.contains(COMMAND))
        }
    }

    @Test fun meetingEchoInsideADraftCannotBecomeTheReplacement() = runBlocking {
        Session(MEETING).use { f ->
            f.select()
            f.reply = COMMAND + "\n" + BULLETIN
            f.say()
            assertEquals(MEETING, f.ic.currentText())
            assertEquals(0, f.ic.commits)
            assertFalse(f.fallback.contains(COMMAND))
        }
    }

    @Test fun discussingOrQuotingARequestDoesNotGenerateANotice() = runBlocking {
        for (line in listOf("“$COMMAND”", "他说：$COMMAND", "我考虑把刚才那句话整理成通知。",
            "不要把刚才那句话转成一个会议通知。", "我们在讨论怎么把刚才那句话转成一个会议通知。",
            "黑板上的例句是“把刚才那句话整理成通知。”")) Session("").use { f ->
            f.say("听写，$MEETING")
            f.dictate = true
            f.say(line)
            assertEquals(MEETING + line, f.ic.currentText())
            assertTrue(f.requests.none { it.contains(MEETING) })
        }
    }

    @Test fun staleSelectionCannotLeakIntoALocalMeetingPreview() = runBlocking {
        Session(MEETING).use { f ->
            f.select()
            f.unavailableModel = true
            f.duringRequest = { f.ic.cursorStart = f.ic.cursorEnd }
            f.say()
            assertEquals(MEETING, f.ic.currentText())
            assertEquals(0, f.ic.commits)
            assertFalse(f.fallback.contains(MEETING) || f.fallback.contains(COMMAND))
        }
    }

    @Test fun selectedSentenceIsTheOnlyMaterial() = runBlocking {
        Session().use { f ->
            f.select()
            f.say()
            assertEquals("${f.phase}", NOTICE, f.ic.currentText())
            assertEquals(1, f.ic.commits)
            assertTrue(f.materialRequest().contains(SOURCE))
            assertTrue(f.materialRequest().contains(COMMAND))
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
