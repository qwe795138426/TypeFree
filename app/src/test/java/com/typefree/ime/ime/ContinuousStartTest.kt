package com.typefree.ime.ime

import com.typefree.ime.data.PipelineMode
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.FullSimulatedImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real IME final pipeline, pre-transcribed synthetic words. No audio device, provider or key. */
class ContinuousStartTest {
    private class Fixture(initial: String) : AutoCloseable {
        val ic = SimulatedEditorInputConnection(initial)
        val host = FullSimulatedImeHost(aiEngine = AiPipelineEngine(httpClient = OkHttpClient.Builder()
            .addInterceptor { throw AssertionError("unexpected network") }.build()),
            initialState = ImeUiState(inputSessionToken = 7, currentInputType = 1), mockConnection = ic)
        val voice = VoiceController(host, { error("no microphone") }, {}, {})
        init {
            host.repository.updateSettings { it.copy(pipelineMode = PipelineMode.DUAL_STAGE,
                llmConfig = it.llmConfig.copy(enabled = false)) }
        }
        fun start() = voice.beginRecordingGeneration().also { voice.prepareSpeech(it, host.readSelectedTextSafely()) }
        suspend fun say(text: String, owner: VoiceController.RecordingOwner = start()) {
            voice.executeVoicePipelineOnWav(owner, File("not-a-recording.wav"), 1000, preTranscribedText = text)
        }
        override fun close() { host.dispose() }
    }

    @Test fun noSurroundingOrPartialExtractionDoesNotGateNormalInput() = runBlocking {
        for (partial in listOf(false, true)) Fixture("前").use { f ->
            f.ic.unavailable = !partial
            f.ic.partial = partial
            f.say("好好好")
            f.say("好好好")
            assertEquals("前好好好好好好", f.ic.currentText())
            f.say("把好改成对")
            assertEquals("把好改成对", (f.host.stateFlow.value.voicePhase as VoicePhase.Error).recoveryText)
            assertEquals("前好好好好好好", f.ic.currentText())
            f.say("继续口述")
            assertTrue(f.ic.currentText().endsWith("继续口述"))
        }
    }

    @Test fun endOfDocumentEditsOnlyMiddleAndUndoIsRangeChecked() = runBlocking {
        val text = "标题🙂\n明天下午三点开会。\n落款"
        Fixture(text).use { f ->
            f.say("我要改中间的三点改成四点")
            assertEquals(text.replace("三点", "四点"), f.ic.currentText())
            val at = text.indexOf("三点")
            assertEquals(listOf("setSelection($at, " + (at + 2) + ")", "commitText('四点')"), f.ic.actionsHistory)
            f.say("撤销")
            assertEquals(text, f.ic.currentText())
            f.say("把第二段改成明天休息")
            assertEquals("标题🙂\n明天休息\n落款", f.ic.currentText())
            f.voice.undoVerified(f.host.undoSnapshots.last())
            assertEquals(text, f.ic.currentText())
        }
    }

    @Test fun ambiguityThenOrdinalAndChangedDocumentNeverGuess() = runBlocking {
        Fixture("三点出发\n三点集合").use { f ->
            f.say("把三点改成四点")
            assertTrue(f.ic.actionsHistory.isEmpty())
            assertTrue((f.host.stateFlow.value.voicePhase as VoicePhase.Error).message.contains("2 处"))
            f.say("第二处")
            assertEquals("三点出发\n四点集合", f.ic.currentText())
            val owner = f.start()
            f.ic.textBuffer[0] = '五'
            f.say("把四点改成两点", owner)
            assertEquals("五点出发\n四点集合", f.ic.currentText())
            assertEquals("把四点改成两点", (f.host.stateFlow.value.voicePhase as VoicePhase.Error).recoveryText)
            f.say("撤销")
            assertEquals("五点出发\n四点集合", f.ic.currentText())
        }
    }

    @Test fun mixedSpeechAndGenerationIsolation() = runBlocking {
        Fixture("原文").use { f ->
            val old = f.start()
            val next = f.start()
            f.say("旧录音", old)
            f.say("明天下午三点开会，啊，把三点改成四点，然后记得带电脑", next)
            f.say("重复回调", next)
            assertEquals("原文明天下午四点开会，记得带电脑", f.ic.currentText())
            f.say("撤销")
            assertEquals("原文明天下午三点开会，记得带电脑", f.ic.currentText())
            val retired = f.start()
            f.host.mockConnection = SimulatedEditorInputConnection("新字段")
            f.say("错投", retired)
            assertEquals("新字段", f.host.mockConnection!!.currentText())
        }
    }

    @Test fun nullConnectionAndSensitiveEditorNeverPublish() = runBlocking {
        Fixture("密码").use { f ->
            f.host.stateFlow.value = f.host.stateFlow.value.copy(currentInputType = 0x81)
            f.say("不得处理")
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.host.mockConnection = null
            f.say("未聚焦")
            assertTrue(f.ic.actionsHistory.isEmpty())
        }
    }

    @Test fun unknownInitialCursorStillFindsSemanticAndLiteralAnchors() = runBlocking {
        val doc = VoiceDocument("标题\n集合时间：下午三点。\n联系人：小王。\n尾注")
        for (command in listOf("把集合时间改成四点", "三点改四点", "把第二段的三点改为四点")) {
            val p = (UnifiedSpeech().route(command, command, doc) as VoiceResult.Edit).patch
            assertEquals("三点", p.old)
            var live = doc
            val editor = VoiceEditor({ live }, { true }, { a,b -> live = live.copy(start=a,end=b); true },
                { value -> live = p.after; value == "四点" })
            assertTrue(editor.replace(p))
            assertEquals(doc.text.replace("三点", "四点"), live.text)
        }
    }

    @Test fun mutationAndFocusLossBetweenSelectionAndCommitAreRejected() {
        val doc = VoiceDocument("甲乙丙", start = 3)
        for (change in listOf("text", "focus", "ignored")) {
            var live = doc
            var bound = true
            var commits = 0
            val editor = VoiceEditor({ live }, { bound }, { a,b ->
                if (change == "text") live = doc.copy(text="丁乙丙",start=a,end=b)
                if (change == "focus") bound = false
                true
            }, { commits++; true })
            assertFalse(editor.replace(VoicePatch(doc, 1, "乙", "戊")))
            assertEquals(0, commits)
        }
    }

    @Test fun partialWindowRequiresVersionBoundConfirmation() = runBlocking {
        val doc = VoiceDocument("下午三点开会", 80, 6, 6, false)
        val s = UnifiedSpeech()
        assertTrue(s.route("把三点改成四点", "", doc) is VoiceResult.Hold)
        assertTrue(s.route("确认", "", doc.copy(offset = 90)) is VoiceResult.Hold)
        assertTrue(s.route("把三点改成四点", "", doc) is VoiceResult.Hold)
        assertTrue(s.route("确认", "", doc) is VoiceResult.Edit)
        assertTrue(s.route("把第二段改成散会", "", doc) is VoiceResult.Hold)
    }

    @Test fun priorSpeechOnlyForExplicitNoticeNoDocumentLeakage() = runBlocking {
        val s = UnifiedSpeech()
        val before = VoiceDocument("文档私有前言", start = 6)
        val first = VoicePatch(before, before.start, "", "周五开会。")
        s.recorded(first, true)
        val second = VoicePatch(first.after, first.after.start, "", "带好电脑。")
        s.recorded(second, true)
        var sent = ""
        val r = s.route("把刚才这些整理成通知", "", second.after) { sent = it; "通知：周五开会，请带电脑。" }
        assertTrue(sent.contains("周五开会。带好电脑。"))
        assertFalse(sent.contains(before.text))
        assertEquals("文档私有前言通知：周五开会，请带电脑。", (r as VoiceResult.Edit).patch.after.text)
    }

    @Test fun explicitSelectionFallbackUsesOnlyTheSelectedText() = runBlocking {
        Fixture("甲三点乙").use { f ->
            f.ic.unavailable = true
            f.ic.cursorStart = 1
            f.ic.cursorEnd = 3
            f.say("把三点改成四点")
            assertEquals("甲四点乙", f.ic.currentText())
            assertEquals(listOf("commitText('四点')"), f.ic.actionsHistory)
        }
        val doc = VoiceDocument("私有前言草稿私有结尾", start=4, end=6)
        val r = UnifiedSpeech().route("帮我润色", "", doc, rewrite = { input, _ ->
            assertEquals("草稿", input)
            "修订稿"
        }) as VoiceResult.Edit
        assertEquals("私有前言修订稿私有结尾", r.patch.after.text)
    }

    @Test fun literalRepetitionAndUnpromptedCorrectionStayFaithful() = runBlocking {
        val s = UnifiedSpeech()
        for (raw in listOf("好好好", "再说，再说", "他说：把三点改成四点")) {
            assertEquals(raw, (s.route(raw, "失真", null) as VoiceResult.Insert).text)
        }
        val r = s.route("明天三点开会，把三点改成四点", "", null) as VoiceResult.Insert
        assertEquals("明天四点开会", r.text)
        val doc = VoiceDocument("下午三点出发。会议时间另定。")
        assertTrue(s.route("把开会时间改到四点", "", doc) is VoiceResult.Hold)
    }

    @Test fun unavailableOrRefusedSelectionNeverFallsBackToBlindInsert() = runBlocking {
        Fixture("甲三点乙").use { f ->
            f.ic.rejectWrite = true
            f.say("把三点改成四点")
            assertEquals("甲三点乙", f.ic.currentText())
            assertEquals(4, f.ic.cursorStart)
            assertEquals(f.ic.cursorStart, f.ic.cursorEnd)
            assertTrue((f.host.stateFlow.value.voicePhase as VoicePhase.Error).recoveryText.contains("四点"))
        }
        val d = VoiceDocument("完整字段", start = 4)
        assertTrue(DocumentSpeech.resolve("把完整字段改成其他", d) is VoiceResult.Hold)
    }

    @Test fun activeCompositionAndNewSelectionCannotBeOverwrittenByLateCommand() = runBlocking {
        Fixture("甲三点乙").use { f ->
            f.voice.onSelectionUpdated(4, 4, 4, 4, 1, 3)
            f.say("把三点改成四点")
            assertTrue(f.ic.actionsHistory.isEmpty())
            f.voice.onSelectionUpdated(4, 4, 4, 4, -1, -1)
            val owner = f.start()
            f.ic.cursorStart = 0
            f.ic.cursorEnd = 1
            f.say("普通口述", owner)
            assertTrue(f.ic.actionsHistory.isEmpty())
            assertEquals("普通口述", (f.host.stateFlow.value.voicePhase as VoicePhase.Error).recoveryText)
        }
    }

    @Test fun pausedIndependentFinalsRetainRepetitionAndCancelNeverPublishesLate() = runBlocking {
        val frames = listOf(byteArrayOf(0, 100)) + List(4) { ByteArray(2) }
        val previews = mutableListOf<String>()
        val s = PauseStream(100.0, { "再说" }, previews::add)
        s.handsFree(this)
        frames.forEach(s::frame)
        s.frame(frames.first())
        assertEquals("再说，再说", s.finish())
        val late = CompletableDeferred<Unit>()
        val stale = PauseStream(100.0, { withContext(NonCancellable) { late.await() }; "过期" }, previews::add)
        stale.handsFree(this)
        frames.forEach(stale::frame)
        yield()
        stale.cancel()
        late.complete(Unit)
        yield()
        assertFalse(previews.any { it.contains("过期") })
    }
}
