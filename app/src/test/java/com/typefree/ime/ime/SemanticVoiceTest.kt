package com.typefree.ime.ime

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.network.asr.LiveTranscript
import com.typefree.ime.network.asr.StreamingAsrSession
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.FullSimulatedImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Drive the very same ephemeral state and one-shot methods used by VoiceReviewPanel.
internal suspend fun withReviewDriver(state: MutableStateFlow<ImeUiState>, decide: (VoiceReview) -> Unit,
                                     run: suspend () -> Unit) = coroutineScope {
    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
        state.map { (it.voicePhase as? VoicePhase.Processing)?.review }.distinctUntilChanged().collect {
            if (it != null) decide(it)
        }
    }
    try { withTimeout(12_000L) { run() } } finally { observer.cancelAndJoin() }
}

class SemanticVoiceTest {
    private val source = "下午3点到4点开会。"
    private val request = "嗯，请帮我把刚才那句话转成一个会议通知。"
    private val notice = "会议通知\n时间：下午3点到4点\n请准时参会。"
    private fun plan(op: String, scope: String = "turn", anchor: String = "", text: String = "", instruction: String = "", state: String = "final") =
        Gson().toJson(mapOf("op" to op, "scope" to scope, "anchor" to anchor, "text" to text, "instruction" to instruction, "state" to state))
    internal open class Editor(initial: String) : SimulatedEditorInputConnection(initial) {
        val drafts = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val events = mutableListOf<List<Any>>()
        var ignore = false
        var windowStart = 0
        override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int): android.view.inputmethod.ExtractedText? =
            super.getExtractedText(request, flags)?.apply {
                if (windowStart > minOf(cursorStart, cursorEnd)) return null
                val full = text ?: return null
                text = full.subSequence(windowStart, full.length)
                startOffset = windowStart
                selectionStart -= windowStart
                selectionEnd -= windowStart
            }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            drafts += text.toString()
            return true
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            events += listOf(System.nanoTime(), cursorStart, cursorEnd, text.toString())
            writes += text.toString()
            return ignore || super.commitText(text, newCursorPosition)
        }
    }
    internal class Mic(initial: String = "", var editor: Editor = Editor(initial)) : AutoCloseable {
        val requests = mutableListOf<String>()
        var reply: (Int) -> String = { error("unexpected call") }
        var stopped = 0L
        var finalized = 0L
        var finish = "stop"
        var code = 200
        val host = FullSimulatedImeHost(initialState = ImeUiState(inputSessionToken = 81, currentInputType = 1),
            mockConnection = editor, aiEngine = AiPipelineEngine(httpClient = OkHttpClient.Builder()
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<java.net.InetAddress> = throw AssertionError("test transport must not use DNS")
                }).addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "synthetic.invalid")
                val payload = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                requests += payload
                val answer = reply(requests.size)
                val result = if (request.url.encodedPath.endsWith(":generateContent")) {
                    val parts = listOf(mapOf("thought" to true, "text" to "not output"), mapOf("text" to answer))
                    Gson().toJson(mapOf("candidates" to listOf(mapOf("content" to mapOf("parts" to parts), "finishReason" to finish))))
                } else Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to answer), "finish_reason" to finish))))
                Response.Builder().request(request).code(code).protocol(Protocol.HTTP_1_1).message("synthetic").body(result.toResponseBody()).build()
            }.build()))
        private val file = File.createTempFile("semantic-fixture-", ".wav")
        val rec = WavAudioRecorder.createForTesting(file)
        val voice = VoiceController(host, { rec }, {}, {})
        val phase get() = host.stateFlow.value.voicePhase
        init {
            host.repository.updateSettings { it.copy(pipelineMode = PipelineMode.DUAL_STAGE, useSurroundingContext = true,
                llmConfig = it.llmConfig.copy(enabled = true, apiKey = "fake", baseUrl = "https://synthetic.invalid/v1")) }
        }
        fun user(at: Int): JsonObject {
            val body = JsonParser.parseString(requests[at]).asJsonObject
            assertFalse(body["stream"].asBoolean)
            val messages = body["messages"].asJsonArray
            assertEquals(2, messages.size())
            return JsonParser.parseString(messages[1].asJsonObject["content"].asString).asJsonObject
        }
        fun select(start: Int, end: Int) { editor.setSelection(start, end) }
        val reviews = mutableListOf<VoiceReview>()
        var decision: (VoiceReview) -> Unit = { it.dismiss() }
        fun approve(vararg permitted: String) {
            decision = { card ->
                assertTrue(card.items.single().old in permitted)
                assertTrue(card.choose(0)); assertFalse(card.choose(0))
            }
        }
        suspend fun say(raw: String, frames: List<LiveTranscript> = emptyList(), handsFree: Boolean = false) =
            withReviewDriver(host.stateFlow, { card -> reviews += card; decision(card) }) { deliver(raw, frames, handsFree) }
        private suspend fun deliver(raw: String, frames: List<LiveTranscript>, handsFree: Boolean) {
            val before = editor.currentText()
            val count = requests.size
            val n = editor.writes.size
            voice.onSelectionUpdated(-1, -1, editor.cursorStart, editor.cursorEnd, -1, -1)
            val owner = voice.beginRecordingGeneration()
            voice.prepareSpeech(owner, host.readSelectedTextSafely())
            fun bind(name: String, value: Any) = VoiceController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(voice, value)
            val composer = StreamingComposer(InputConnectionEditorBridge { host.currentInputConnection() })
            if (frames.isNotEmpty()) {
                composer.startSession(editor.cursorStart)
                bind("activeComposer", composer)
            }
            fun feed() = frames.forEach { frame ->
                composer.onTranscriptUpdate(frame)
                assertEquals(before, editor.currentText()); assertEquals(n, editor.writes.size)
                assertTrue(editor.drafts.isEmpty()); assertEquals(count, requests.size)
            }
            if (handsFree) {
                host.stateFlow.value = host.stateFlow.value.copy(voicePhase = VoicePhase.Recording(isHandsFree = true))
                var calls = 0
                bind("activeStreamingSession", object : StreamingAsrSession {
                    override val partialText = MutableStateFlow("")
                    override fun sendPcmFrame(pcm16Le: ByteArray) {}
                    override suspend fun finishAndAwaitFinal(timeoutMs: Long): Result<String> { calls++; finalized = System.nanoTime(); return Result.success(raw) }
                    override fun cancel() {}
                })
                val ready = CountDownLatch(1); var left = 12
                rec.startSimulatedRecordingForTesting(host.scope, readFrame = { pcm ->
                    if (left-- > 0) { pcm.fill(16000); pcm.size } else { ready.countDown(); 0 }
                }).getOrThrow()
                try {
                    check(ready.await(5, TimeUnit.SECONDS)); feed()
                    stopped = System.nanoTime()
                    voice.finishHandsFreeRecording(); voice.finishHandsFreeRecording()
                    withTimeout(8000) { checkNotNull(voice.wavOwner).join() }
                    assertEquals(1, calls)
                } finally { rec.cancelRecording() }
            } else {
                feed()
                voice.executeVoicePipelineOnWav(owner, file, 900, preTranscribedText = raw)
            }
            voice.executeVoicePipelineOnWav(owner, file, 900, preTranscribedText = raw)
            assertTrue(editor.writes.size - n <= 1)
            assertTrue(editor.drafts.isEmpty())
        }
        override fun close() { voice.finishEditorSession(); host.dispose(); file.delete() }
    }

    @Test fun chatMixedFinalPunctuationUsesOnlyLocallyProvedSpokenChange() = runBlocking {
        val raw = "行，我知道了把逗号删掉。"
        Mic("未口述的邻文🙂").use { f ->
            f.reply = { plan("replace", "punctuation", "，", "", raw) }
            f.say(raw, listOf(LiveTranscript(finalized = "行，我知道了"), LiveTranscript(interim = "把逗号删"),
                LiveTranscript(finalized = raw)), handsFree = true)
            assertEquals(1, f.requests.size); assertTrue(f.reviews.isEmpty())
            assertFalse(f.requests.single().contains("未口述的邻文"))
            assertEquals(listOf("行我知道了"), f.editor.writes); assertTrue(f.phase is VoicePhase.SuccessToast)
            f.say("撤销"); assertEquals("未口述的邻文🙂行，我知道了", f.editor.currentText())
        }
        for ((old, replacement) in listOf("，" to "，删掉", "。" to "", "，" to "。")) Mic("邻文🙂").use { f ->
            f.reply = { plan("replace", "punctuation", old, replacement, raw) }
            f.say(raw); assertEquals(1, f.requests.size); assertTrue(f.editor.writes.isEmpty() && f.reviews.isEmpty())
            assertEquals("邻文🙂", f.editor.currentText()); assertTrue(f.phase is VoicePhase.Error)
        }
    }

    @Test fun chatBoundedPriorCanBeRewrittenOnlyAfterExplicitSourceAndApplyApproval() = runBlocking {
        val outside = "窗外🙂"
        val visible = "未授权邻句。"
        val command = "把刚才那句话转成一个会议通知。"
        for (stale in listOf(false, true)) Mic(outside + visible).use { f ->
            f.editor.windowStart = outside.length
            f.reply = { n -> when(n) {
                1 -> plan("dictate")
                2 -> plan("need", "previous", instruction = command)
                3 -> plan("replace", "previous", source, notice, command)
                else -> error("unexpected extra round")
            } }
            f.say(source)
            assertEquals(listOf(source), f.editor.writes)
            if (stale) f.editor.textBuffer.setCharAt(outside.length, '异')
            f.decision = { card ->
                assertEquals(listOf(source), f.editor.writes)
                assertFalse(f.requests.any { it.contains(visible) || it.contains(outside) })
                assertEquals(if (card.phase == VoiceReview.Phase.SEND) source else notice, card.items.single().let {
                    if (card.phase == VoiceReview.Phase.SEND) it.old else it.draft
                }); assertTrue(card.choose(0))
            }
            f.say(command)
            if (stale) {
                assertEquals(2, f.requests.size); assertTrue(f.reviews.isEmpty()); assertEquals(listOf(source), f.editor.writes)
                assertEquals(0, f.user(1).getAsJsonArray("available").size()); assertFalse(f.user(1).has("material"))
            } else {
                assertTrue(f.user(1).getAsJsonArray("available").any { it.asString == "previous" })
                assertFalse(f.user(1).has("material")); assertEquals(source, f.user(2)["material"].asString)
                assertEquals(listOf(VoiceReview.Phase.SEND, VoiceReview.Phase.APPLY), f.reviews.map { it.phase })
                assertEquals(listOf(source, notice), f.editor.writes)
                f.say("撤销"); assertEquals(outside + visible + source, f.editor.currentText())
                assertEquals(3, f.requests.size)
            }
        }
    }

    @Test fun chatSingleVisiblePunctuationMatchStillRequiresConfirmationInBoundedEditor() = runBlocking {
        val raw = "在界面和同时之间加个逗号"
        val outside = "隐藏窗口🙂"
        for (approve in listOf(false, true)) Mic(outside + "界面同时可以").use { f ->
            f.editor.windowStart = outside.length
            f.reply = { plan("replace", "punctuation", "", "，", raw) }
            f.decision = { card ->
                assertTrue(f.editor.writes.isEmpty())
                assertEquals(VoiceReview.Phase.APPLY, card.phase)
                if (approve) assertTrue(card.choose(0)) else card.dismiss()
            }
            f.say(raw); assertEquals(1, f.requests.size); assertEquals(1, f.reviews.size)
            assertFalse(f.requests.single().contains(outside))
            assertEquals(if (approve) outside + "界面，同时可以" else outside + "界面同时可以", f.editor.currentText())
            assertEquals(if (approve) listOf("，") else emptyList<String>(), f.editor.writes)
        }
    }

    @Test fun chatUnreadableEditorKeepsLocalSpeechAndDoesNotCallModel() = runBlocking {
        val raw = "普通聊天口述。"
        Mic("现有聊天草稿").use { f ->
            f.editor.unavailable = true
            f.say(raw)
            assertTrue(f.requests.isEmpty() && f.editor.writes.isEmpty())
            val error = f.phase as VoicePhase.Error
            assertEquals(raw, error.recoveryText)
            assertEquals("输入框未提供可核对的位置，本次未写入。请重新放置光标；口述已保留", error.message)
        }
    }

    @Test fun chatResponseFailureAndUnverifiedCommitAreDifferentAndNeverRetry() = runBlocking {
        for (echo in listOf(false, true)) Mic("聊天草稿🙂").use { f ->
            val raw = "我晚一点到。"
            f.reply = { if (echo) plan("dictate") else "not-json" }
            f.editor.ignore = echo
            f.say(raw)
            val error = f.phase as VoicePhase.Error
            assertEquals(raw, error.recoveryText); assertEquals(1, f.requests.size)
            assertEquals(if (echo) listOf(raw) else emptyList<String>(), f.editor.writes)
            assertEquals("聊天草稿🙂", f.editor.currentText())
            assertTrue(error.message, error.message.contains(if (echo) "勿重复提交" else "未取得可核对的结果"))
        }
        Mic("聊天草稿🙂").use { f ->
            f.reply = { plan("dictate") }
            f.say("我晚一点到。")
            assertEquals("聊天草稿🙂我晚一点到。", f.editor.currentText()); assertTrue(f.phase is VoicePhase.SuccessToast)
            f.say("撤销"); assertEquals("聊天草稿🙂", f.editor.currentText()); assertEquals(1, f.requests.size)
        }
    }

    @Test fun actualHandsFreeFramesOneSemanticCallOneWriteAndUndo() = runBlocking {
        val body = "行，我知道了"
        val cue = "把逗号删掉"
        Mic("前言🙂").use { f ->
            f.reply = { plan("append", "turn", body, "行我知道了", cue) }
            f.say(body + cue, listOf(LiveTranscript(finalized = body), LiveTranscript(body, "把逗号"),
                LiveTranscript(body, "把逗号删"), LiveTranscript(finalized = body + cue)), true)
            assertEquals(listOf("行我知道了"), f.editor.writes)
            assertEquals(1, f.requests.size); assertEquals(body + cue, f.user(0)["speech"].asString)
            assertFalse(f.requests.single().contains("前言"))
            f.say("撤销"); assertEquals("前言🙂" + body, f.editor.currentText()); assertEquals(1, f.requests.size)
        }
    }
    private fun Mic.verdict(op: String = "accept") = Gson().toJson(mapOf("op" to op, "scope" to "none",
        "anchor" to user(1)["id"].asString, "text" to "", "instruction" to ""))

    @Test fun fusedTimeWordingLayoutAndCompositionGetOnlyOneAudit() = runBlocking {
        val body = "周五3点讨论接口，大家带电脑"
        val cue = "哦，推迟到4点，接口叫契约，写成两行群公告"
        val text = "周五4点讨论契约\n请大家带电脑。"
        Mic().use { f ->
            f.reply = { if (it == 1) plan("append", "turn", body, text, cue) else f.verdict() }
            f.say(body + cue)
            assertEquals(listOf(text), f.editor.writes); assertEquals(2, f.requests.size)
            assertEquals(body, f.user(1)["original"].asString); assertEquals(text, f.user(1)["candidate"].asString)
            assertEquals(body + cue, f.user(0)["speech"].asString)
            f.say("撤销"); assertEquals(body, f.editor.currentText())
        }
    }
    @Test fun verifiedPriorOnlyOnDemandAndFollowUpEditsNewDraft() = runBlocking {
        Mic("不外发🙂").use { f ->
            f.approve(source, notice)
            val next = "请改写上一轮全部内容，结束时间延到5点，其他照旧"
            f.reply = { when (it) {
                1 -> plan("dictate")
                2 -> plan("need", "sentence", instruction = request)
                3 -> plan("replace", "sentence", source, notice, request)
                4 -> plan("need", "previous", instruction = next)
                else -> plan("replace", "previous", notice, notice.replace("4点", "5点"), next)
            } }
            f.say(source)
            f.say(request, listOf(LiveTranscript(interim = "嗯，请帮我把"), LiveTranscript(finalized = request)), true)
            assertEquals(listOf(source, notice), f.editor.writes)
            assertEquals(3, f.requests.size); assertFalse(f.user(1).has("material")); assertEquals(source, f.user(2)["material"].asString)
            f.say(next); assertEquals("不外发🙂" + notice.replace("4点", "5点"), f.editor.currentText())
            assertEquals(5, f.requests.size); assertTrue(f.requests.none { it.contains("不外发") })
            f.say("撤销"); assertEquals("不外发🙂" + notice, f.editor.currentText())
        }
    }
    private val paragraph = "请保留这句。今天开会。"
    private val last = "今天开会。"
    private val improved = "今日召开会议。"
    private val lastOnly = "只润色刚才最后一句"

    // Echo the exact material the controller sent, even when that would be a destructive
    // replacement. This reproduces why matching the model's own anchor isn't sufficient.
    private suspend fun sourceReplay(command: String, expectedScope: String, material: String,
                                     replacement: String, selected: Boolean = false,
                                     requested: String = expectedScope, evidence: String = "",
                                     original: String = paragraph, auditSetup: Boolean = false) {
        Mic(left + right).use { f ->
            f.select(left.length, left.length)
            f.approve(material)
            val start = if (auditSetup) 2 else 1
            f.reply = { n -> when (n) {
                1 -> plan("dictate")
                start + 1 -> plan("need", requested, anchor = evidence, instruction = command)
                2 -> { assertEquals("literal", f.user(1)["review"].asString); f.verdict() }
                else -> {
                    val sent = f.user(start + 1)
                    plan("replace", sent["scope"].asString, sent["material"].asString, replacement, command)
                }
            } }
            f.say(original, revisions(original), handsFree = true)
            if (selected) f.select(left.length + original.indexOf(material), left.length + original.indexOf(material) + material.length)
            f.say(command, revisions(command), handsFree = true)
            val offered = f.user(start)["available"].asJsonArray.map { it.asString }
            println("SCOPE cmd=$command offered=$offered sent=" + (if (f.requests.size == start + 2) f.user(start + 1) else "none") +
                " host=" + f.editor.currentText().replace('\n','|') + " writes=" + f.editor.writes)
            assertFalse(f.user(start).has("material")); assertEquals(start + 2, f.requests.size)
            assertEquals(material, f.user(start + 1)["material"].asString)
            assertEquals(expectedScope, f.user(start + 1)["scope"].asString)
            assertTrue(expectedScope == "quote" || expectedScope.substringBefore(':') in offered)
            assertTrue(f.requests.none { it.contains("无关的第一段") || it.contains("无关的末段") })
            assertEquals(left + original.replaceFirst(material, replacement) + right, f.editor.currentText())
            assertEquals(listOf(original, replacement), f.editor.writes)
            assertTrue(f.phase is VoicePhase.SuccessToast)
            f.say("撤销"); assertEquals(left + original + right, f.editor.currentText())
            assertEquals(listOf(original, replacement, material), f.editor.writes); assertEquals(start + 2, f.requests.size)
        }
    }

    private val scopeOutside = "窗口外🙂"
    private val scopeNeighbour = "可见邻文。"
    private val scopeEarlier = "早先草稿。"
    private val scopeLatest = "留存甲项。\n\n今天开会。明早发货。"

    @Test fun scopeMultiSentenceTurnRejectsWiderModelProposalBeforeAnySendCard() = runBlocking {
        val denied = mutableListOf<Boolean>()
        for (command in listOf("把刚才那句话转成一个会议通知。", "只润色最后一句"))
            for (bounded in listOf(true, false)) for (wider in listOf("previous", "paragraph:last", "line:last"))
            Mic(scopeOutside + scopeNeighbour).use { f ->
                if (bounded) f.editor.windowStart = scopeOutside.length
                f.reply = { n -> if (n <= 2) plan("dictate") else plan("need", wider, instruction = command) }
                f.say(scopeEarlier); f.say(scopeLatest); f.say(command, revisions(command), true)
                val scopes = f.user(2)["available"].asJsonArray.map { it.asString }
                println("SCOPE_BOUND bounded=$bounded requested=$wider requests=${f.requests.size} cards=${f.reviews.map { it.phase }} available=$scopes")
                assertEquals(3, f.requests.size); assertEquals(listOf(scopeEarlier, scopeLatest), f.editor.writes)
                assertEquals(scopeOutside + scopeNeighbour + scopeEarlier + scopeLatest, f.editor.currentText())
                assertFalse(f.user(2).has("material"))
                denied += f.reviews.isEmpty() && scopes == listOf("sentence") && f.phase is VoicePhase.Error
            }
        assertEquals(12, denied.size)
        assertTrue("a wider scope is ineligible for any SEND/APPLY card in either window", denied.all { it })
    }

    private val conversions = listOf("把最后一句整理成通知", "把刚才最后一句改成通知",
        "麻烦将刚刚说的最后一句话，帮我写成一封邮件。", "上一轮的最后一句，改写成简短的公告",
        "请把最后一句转换为群消息", "帮我写一份通知，内容用刚才说的那句话")

    @Test fun scopeUnverifiedBreadthIsNeverOfferedEvenInFullWindows() = runBlocking {
        val unknown = listOf("润色一下", "只取最后一句的后半部分", "把上一轮全部内容中的第二句改成通知",
            "例句是‘请润色上一轮全部内容’", "请不要润色上一轮全部内容", "请润色上一轮全部内容，算了，只改最后一句",
            "请改写上一轮全部内容的开头", "把上一轮改成通知，只用末句", "请把上一轮全部内容改成最后一句")
        val failures = mutableListOf<String>()
        for (bounded in listOf(false, true)) for (command in conversions + unknown) {
            val expected = if (command in conversions) listOf("sentence") else emptyList()
            for (id in listOf("previous", "paragraph:last", "line:1")) Mic(scopeOutside + scopeNeighbour).use { f ->
                if (bounded) f.editor.windowStart = scopeOutside.length
                f.reply = { if (it == 1) plan("dictate") else plan("need", id, instruction = command) }
                f.say(scopeLatest); f.say(command)
                val offered = f.user(1)["available"].asJsonArray.map { it.asString }
                val trace = "bounded=$bounded cmd=$command id=$id offered=$offered cards=${f.reviews.map { it.phase }} calls=${f.requests.size}"
                println("SPAN_BOUND $trace")
                if (offered != expected || f.reviews.isNotEmpty() || f.phase !is VoicePhase.Error) failures += trace
                assertEquals(2, f.requests.size); assertFalse(f.user(1).has("material"))
                assertEquals(listOf(scopeLatest), f.editor.writes)
                assertEquals(scopeOutside + scopeNeighbour + scopeLatest, f.editor.currentText())
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun scopeReportedCommandsAndMixedFinalStayInTheirOwnTurns() = runBlocking {
        val report = "他说：‘请润色上一轮全部内容’"
        val mixed = "行，我知道了把逗号删掉。"
        for (bounded in listOf(false, true)) Mic(scopeOutside + scopeNeighbour).use { f ->
            if (bounded) f.editor.windowStart = scopeOutside.length
            f.reply = { n -> when (n) {
                1 -> plan("dictate")
                2 -> plan("replace", "punctuation", "，", "", mixed)
                else -> error("extra request")
            } }
            f.say(scopeEarlier); f.say(report, revisions(report), true)
            assertEquals(1, f.requests.size); assertEquals(listOf(scopeEarlier, report), f.editor.writes)
            f.say(mixed, revisions(mixed), true)
            assertEquals(listOf(scopeEarlier, report, "行我知道了"), f.editor.writes)
            f.say("撤销")
            assertEquals(scopeOutside + scopeNeighbour + scopeEarlier + report + "行，我知道了", f.editor.currentText())
            assertEquals(2, f.requests.size); assertTrue(f.reviews.isEmpty())
            assertTrue(f.requests.none { it.contains(report) || it.contains(scopeNeighbour) })
        }
    }

    @Test fun scopeParagraphCannotSwallowANarrowerOrWithdrawnRequest() = runBlocking {
        for (bounded in listOf(false, true)) for (command in listOf("把最后一段改成通知只用最后一句", "把最后一段改成通知算了别改"))
            Mic(scopeOutside + scopeNeighbour).use { f ->
                if (bounded) f.editor.windowStart = scopeOutside.length
                f.reply = { if (it == 1) plan("dictate") else plan("need", "previous", instruction = command) }
                f.say(paragraph); f.say(command)
                assertTrue(f.reviews.isEmpty()); assertEquals(2, f.requests.size)
                assertTrue(f.user(1)["available"].asJsonArray.isEmpty); assertEquals(listOf(paragraph), f.editor.writes)
            }
    }

    @Test fun scopeNarrowConversionCannotReplaceAnOperandInTheNeighbour() = runBlocking {
        val command = "把最后一句改成通知"
        for (original in listOf("保留最后一句。明早发货。", "明早发货。这是最后一句。")) Mic().use { f ->
            f.reply = { if (it == 1) plan("dictate") else plan("replace", "document", "最后一句", "通知", command) }
            f.say(original); f.say(command)
            assertEquals(2, f.requests.size); assertTrue(f.reviews.isEmpty())
            assertEquals(listOf(original), f.editor.writes); assertEquals(original, f.editor.currentText())
        }
    }

    @Test fun scopeContinuousDictationGrantsOnlyNamedSentenceParagraphOrVerifiedTurn() = runBlocking {
        data class Case(val command: String, val scope: String, val material: String, val changed: String, val phases: List<VoiceReview.Phase>)
        val narrow = listOf(VoiceReview.Phase.SEND_AND_EDIT)
        val full = listOf(VoiceReview.Phase.SEND, VoiceReview.Phase.APPLY)
        val cases = conversions.map { Case(it, "sentence", "明早发货。", "明晨发货。", narrow) } + listOf(
            Case("把刚才最后一段整理成通知", "paragraph:last", "今天开会。明早发货。", "今天开会。明晨发货。", narrow),
            Case("把上一轮全部内容改成一份通知", "previous", scopeLatest, scopeLatest.replace("明早", "明晨"), full),
            Case("只润色刚才最后一句", "sentence", "明早发货。", "明晨发货。", narrow),
            Case("请润色刚才最后一段", "paragraph:last", "今天开会。明早发货。", "今天开会。明晨发货。", narrow),
            Case("请把刚才整段一起润色", "previous", scopeLatest, scopeLatest.replace("明早", "明晨"), full),
            Case("请润色上一轮全部内容", "previous", scopeLatest, scopeLatest.replace("明早", "明晨"), full)
        )
        for (bounded in listOf(false, true)) for (c in cases) Mic(scopeOutside + scopeNeighbour).use { f ->
            if (bounded) f.editor.windowStart = scopeOutside.length
            f.reply = { n -> when (n) {
                1, 2 -> plan("dictate")
                3 -> plan("need", c.scope, instruction = c.command)
                4 -> plan("replace", c.scope, c.material, c.changed, c.command)
                else -> error("unexpected semantic/material follow-up")
            } }
            f.say(scopeEarlier); f.say(scopeLatest)
            f.decision = { card ->
                assertEquals(listOf(scopeEarlier, scopeLatest), f.editor.writes)
                assertEquals(c.material, card.items.single().old)
                assertTrue(card.choose(0)); assertFalse(card.choose(0))
            }
            f.say(c.command, revisions(c.command), true)
            assertEquals(c.command, c.phases, f.reviews.map { it.phase }); assertEquals(4, f.requests.size)
            assertEquals(listOf(scopeEarlier, scopeLatest, c.changed), f.editor.writes)
            println("SPAN_OK bounded=$bounded cmd=${c.command} scope=${c.scope} phases=${c.phases}")
            assertFalse(f.user(2).has("material")); assertEquals(c.material, f.user(3)["material"].asString)
            assertTrue(f.requests.drop(2).none { it.contains(scopeOutside) || it.contains(scopeNeighbour) || it.contains(scopeEarlier) })
            assertEquals(scopeOutside + scopeNeighbour + scopeEarlier + scopeLatest.replace(c.material, c.changed), f.editor.currentText())
            f.say("撤销"); assertEquals(scopeOutside + scopeNeighbour + scopeEarlier + scopeLatest, f.editor.currentText()); assertEquals(4, f.requests.size)
        }
    }

    @Test fun scopeUnresolvedOrStalePartialPriorDoesNotGrantMaterialOrWrite() = runBlocking {
        for ((command, stale) in listOf("上一段和上一轮全部内容" to false, "只润色刚才最后一句" to true))
            Mic(scopeOutside + scopeNeighbour).use { f ->
                f.editor.windowStart = scopeOutside.length
                f.reply = { n ->
                    if (n == 1) plan("dictate") else {
                        if (stale) f.editor.textBuffer.setCharAt(scopeOutside.length, '异')
                        plan("need", if (stale) "sentence" else "previous", instruction = command)
                    }
                }
                f.say(scopeLatest); f.say(command)
                assertEquals(2, f.requests.size); assertEquals(listOf(scopeLatest), f.editor.writes)
                assertTrue(f.reviews.isEmpty()); assertFalse(f.user(1).has("material"))
                if (!stale) assertTrue(f.user(1)["available"].asJsonArray.isEmpty)
                assertTrue(f.phase is VoicePhase.Error)
            }
    }

    @Test fun wrongPreviousCannotExpandLastSentence() = runBlocking {
        Mic().use { f ->
            f.reply = { if (it == 1) plan("dictate") else plan("need", "previous", instruction = lastOnly) }
            f.say(paragraph); f.say(lastOnly, revisions(lastOnly), true)
            assertTrue("the model's wider scope is not eligible for a SEND card", f.reviews.isEmpty())
            assertEquals(2, f.requests.size); assertEquals(listOf(paragraph), f.editor.writes)
            assertFalse(f.user(1).has("material"))
        }
        sourceReplay(lastOnly, "sentence", last, improved)
    }
    @Test fun sentenceGrantExcludesAdjacentLineBreaksSpacesAndEarlierSentences() = runBlocking {
        for (gap in listOf("。  ", ". ", "\r", "\r\n", "\u2029")) {
            sourceReplay(lastOnly, "sentence", last, improved, original = "前文🙂" + gap + last)
        }
    }
    @Test fun lastSentenceSelectionIsAlreadyAnExactGrant() = runBlocking {
        sourceReplay(lastOnly, "selection", last, improved, selected = true, requested = "selection")
    }
    @Test fun explicitWholeTurnCanStillRewriteBothSentences() = runBlocking {
        sourceReplay("请把刚才整段一起润色", "previous", paragraph, "请保留此句。今日召开会议。")
    }
    @Test fun quotedTextIsAnExactLocalTargetNotTheWholeTurn() = runBlocking {
        sourceReplay("只润色“今天开会。”", "quote", last, improved, requested = "quote", evidence = last)
        sourceReplay("只润色“今天开会。”", "quote", last, improved, evidence = last,
            original = "第一段。今天开会。下一段。", auditSetup = true) // overlap with left neighbor
    }
    @Test fun paragraphIsNotAnEntireMultiParagraphRecording() = runBlocking {
        sourceReplay("请把刚才整段一起润色", "line:last", paragraph, "保留此句。今日召开会议。",
            original = "不外发的开头。\n" + paragraph)
        sourceReplay("请润色上一轮全部内容", "previous", paragraph + "\n落款。", "保留此句。今日召开会议。\n署名。",
            original = paragraph + "\n落款。")
    }
    @Test fun implicitFollowUpCannotFetchEveryLineOfGeneratedNotice() = runBlocking {
        Mic().use { f ->
            val next = "等等，结束时间延到5点，其他照旧"
            f.reply = { when (it) {
                1 -> plan("dictate")
                2 -> plan("need", "sentence", instruction = request)
                3 -> plan("replace", "sentence", source, notice, request)
                else -> plan("need", "previous", instruction = next)
            } }
            f.approve(source); f.say(source); f.say(request); f.decision = { it.dismiss() }; f.say(next, revisions(next), true)
            assertEquals(4, f.requests.size); assertFalse(f.user(3).has("material"))
            assertEquals(listOf(source, notice), f.editor.writes); assertTrue(f.phase is VoicePhase.Error)
            assertEquals(2, f.reviews.size); assertTrue(f.user(3)["available"].asJsonArray.isEmpty)
            f.say("撤销"); assertEquals(source, f.editor.currentText())
        }
    }
    @Test fun noGrantOrNonUniqueQuoteNeverSendsMaterial() = runBlocking {
        for ((cmd, old) in listOf("润色一下" to paragraph, "只润色“今天开会。”" to last.repeat(2),
            "只润色“明天开会。”" to paragraph, "别修改整段" to paragraph,
            "只改第一句，不要改整段" to paragraph, "只润色上一段的第二句" to paragraph,
            "请不要润色刚才最后一句" to paragraph, "只润色刚才最后一句的后半部分" to paragraph,
            "上一段和上一轮全部内容" to paragraph,
            "只润色刚才最后一句" to "今天开会。".repeat(2) + "长".repeat(520))) Mic().use { f ->
            f.reply = { if (it == 1) plan("dictate") else plan("need", "previous", instruction = cmd) }
            f.say(old); f.say(cmd, revisions(cmd), true)
            assertEquals(cmd, 2, f.requests.size); assertEquals(setOf("speech", "available"), f.user(1).keySet())
            assertEquals(listOf(old), f.editor.writes)
            assertTrue(cmd, f.reviews.isEmpty()); assertTrue(f.phase is VoicePhase.Error)
        }
    }
    @Test fun aModelCannotInventAQuoteOrSwapTheCandidateId() = runBlocking {
        for (mode in listOf("missing", "fabricated", "swap", "wrong-quote", "disabled")) Mic(paragraph).use { f ->
            if (mode == "disabled") f.host.repository.updateSettings { it.copy(useSurroundingContext = false) }
            val cmd = "只润色“今天开会。”"
            // Exercise the second-response rejection after granting only the exact source.
            if (mode == "swap" || mode == "wrong-quote") f.approve(last)
            f.reply = { n ->
                if (n == 1) plan("need", "quote", when(mode) {
                    "missing" -> ""; "fabricated" -> "请保留这句。"; else -> last
                }, instruction = cmd)
                else plan("replace", if (mode == "swap") "previous" else "quote",
                    if (mode == "wrong-quote") paragraph else last, improved, cmd)
            }
            f.say(cmd, revisions(cmd), true)
            assertEquals(mode, if (mode in listOf("swap", "wrong-quote")) 2 else 1, f.requests.size)
            assertTrue(f.requests.none { it.contains("请保留这句") })
            assertTrue(f.editor.writes.isEmpty()); assertEquals(paragraph, f.editor.currentText())
            assertTrue(f.phase is VoicePhase.Error)
        }
    }
    @Test fun noBroadAnchorOrLateEditsAfterLocalNarrowing() = runBlocking {
        for (mode in listOf("scope", "anchor", "first-anchor", "focus", "late-edit", "early-edit")) Mic().use { f ->
            val other = Editor("第二框")
            f.reply = { n -> when(n) {
                1 -> plan("dictate")
                2 -> {
                    if (mode == "early-edit") f.editor.textBuffer.append('新')
                    plan("need", "sentence", anchor = if (mode == "first-anchor") paragraph else "", instruction = lastOnly)
                }
                else -> {
                    if (mode == "late-edit") f.editor.textBuffer.append('新')
                    if (mode == "focus") f.host.mockConnection = other
                    plan("replace", if (mode == "scope") "previous" else "sentence",
                        if (mode == "anchor") paragraph else last, improved, lastOnly)
                }
            } }
            f.approve(last); f.say(paragraph); f.say(lastOnly, revisions(lastOnly), true)
            if (mode == "early-edit" || mode == "first-anchor") assertEquals(2, f.requests.size)
            else { assertEquals(3, f.requests.size); assertEquals(last, f.user(2)["material"].asString) }
            assertEquals(listOf(paragraph), f.editor.writes); assertTrue(other.writes.isEmpty())
            assertTrue(mode, f.phase !is VoicePhase.SuccessToast)
        }
    }

    private suspend fun selectedReplay(raw: String, allowed: String?, result: String = "明晨集合。",
                                      requested: String = "selection", cue: String = raw, evidence: String = "",
                                      original: String = "保留原句。明早集合。") {
        Mic(left + right).use { f ->
            f.select(left.length, left.length)
            f.reply = { n -> when (n) {
                1 -> plan("dictate")
                2 -> plan("need", requested, anchor = evidence, instruction = cue)
                else -> f.user(2).let { sent ->
                    plan("replace", sent["scope"].asString, sent["material"].asString, result, cue)
                }
            } }
            f.say(original, revisions(original), true)
            assertEquals(left + original + right, f.editor.currentText())
            f.select(left.length, left.length + original.length)
            if (allowed != null) f.approve(allowed)
            f.say(raw, revisions(raw), true)
            val sent = if (f.requests.size == 3) f.user(2)["material"].asString else null
            println("SELECT raw=$raw offered=" + f.user(1)["available"] + " sent=$sent host=" +
                f.editor.currentText().replace('\n', '|') + " calls=" + f.requests.size)
            assertFalse(f.user(1).has("material")); assertEquals(raw, allowed, sent)
            assertTrue(f.requests.none { it.contains("无关的第一段") || it.contains("无关的末段") })
            if (allowed == null) {
                assertEquals(2, f.requests.size)
                if (f.reviews.isEmpty()) assertTrue(f.phase is VoicePhase.Error) else assertEquals(VoicePhase.Idle, f.phase)
                assertEquals(listOf(original), f.editor.writes)
                assertEquals(left + original + right, f.editor.currentText())
            } else {
                assertEquals(3, f.requests.size); assertTrue(f.phase is VoicePhase.SuccessToast)
                if (allowed != original) assertTrue(f.requests.drop(1).none { it.contains("保留原句") })
                assertEquals(left + original.replaceRange(original.lastIndexOf(allowed), original.lastIndexOf(allowed) + allowed.length, result) + right, f.editor.currentText())
                assertEquals(listOf(original, result), f.editor.writes)
                f.say("撤销"); assertEquals(left + original + right, f.editor.currentText())
                assertEquals(listOf(original, result, allowed), f.editor.writes); assertEquals(3, f.requests.size)
            }
        }
    }
    @Test fun selectionIsOnlyAnUpperBound() = runBlocking {
        selectedReplay("只润色选区中的最后一句，前一句原样保留", "明早集合。", requested = "sentence")
        selectedReplay("只润色选区中的最后一句，前一句原样保留", null)
        selectedReplay("只润色选区中的最后一句", "明早集合。", requested = "sentence")
        selectedReplay("只润色选区中的最后一句", "明早集合。", requested = "sentence", original = "明早集合。  明早集合。")
        selectedReplay("只润色选区中的最后一句", "明早集合。", requested = "sentence", original = "早班🙂。\r\n 明早集合。")
    }
    @Test fun preexistingSelectionExcludesIndentationAndTrailingSpaces() = runBlocking {
        val raw = "只润色选区中的最后一句"
        val before = left + "保留原句。\r\n 明早集合。  " + right
        Mic(before).use { f ->
            f.select(left.length, before.length - right.length)
            f.approve("明早集合。")
            f.reply = { if (it == 1) plan("need", "sentence", instruction = raw)
                else plan("replace", "sentence", "明早集合。", "明晨集合。", raw) }
            f.say(raw, revisions(raw), true)
            assertEquals("明早集合。", f.user(1)["material"].asString)
            assertEquals(before.replace("明早", "明晨"), f.editor.currentText())
            f.say("撤销"); assertEquals(before, f.editor.currentText())
            assertEquals(listOf("明晨集合。", "明早集合。"), f.editor.writes)
        }
    }
    @Test fun noConsentEvenWithAnEchoedNeedAndASelection() = runBlocking {
        for (raw in listOf("这段话不要改。", "选区不要改", "请不要润色选区", "这段话不要改", "润色一下",
            "只改选区中的第二个词", "只润色选区中的最后一句的开头", "只改第一句，选区其余不动", "小华举例：“润色整个选区。”", "选区无需调整", "只改选区最后两个字", "选区最后一句，请不要改", "把选区前半段润色一下", "请润色整个选区，先别改", "把选区最后一行缩短"))
            selectedReplay(raw, null)
        selectedReplay("请润色整个选区，但不要动第一句", null, cue = "请润色整个选区")
        selectedReplay("只润色选区中的最后一句，前一句原样保留", null, cue = "只润色选区")
    }
    @Test fun affirmativeWholeSelectionAndLiteralSubset() = runBlocking {
        selectedReplay("请润色整个选区", "保留原句。明早集合。", "请保留原句。明晨集合。")
        selectedReplay("把选中的文字改写成一行", "保留原句。明早集合。", "请保留原句，明晨集合。")
        selectedReplay("帮我排版整个选区，句间用空格分开，别的保持原样", "保留原句。明早集合。", "保留原句。 明早集合。")
        selectedReplay("只润色“明早集合。”", "明早集合。", requested = "quote", evidence = "明早集合。")
        selectedReplay("只润色“明早集合。”", null, requested = "quote", evidence = "明早集合。", original = "明早集合。明早集合。")
    }

    @Test fun selectedMaterialIsBoundAndNeverIncludesNeighbors() = runBlocking {
        Mic("左邻" + source + "右邻").use { f ->
            f.approve(source); f.select(2, 2 + source.length)
            f.reply = { if (it == 1) plan("need", "selection", instruction = request) else plan("replace", "selection", source, notice, request) }
            f.say(request); assertEquals("左邻" + notice + "右邻", f.editor.currentText())
            assertFalse(f.user(0).has("material")); assertEquals(source, f.user(1)["material"].asString)
            assertTrue(f.requests.none { it.contains("左邻") || it.contains("右邻") })
            f.say("撤销"); assertEquals("左邻" + source + "右邻", f.editor.currentText())
        }
    }
    @Test fun punctuationAndAmbiguousDocumentChoicesAreComputedLocallyAfterModelIntent() = runBlocking {
        for ((before, command, patch) in listOf(
            Triple("行，我知道了。", "把逗号删掉。", "，" to ""),
            Triple("界面吧同时可以", "在界面和同时之间加个逗号。", "" to "，"),
            Triple("界面吧同时，可以", "把同时后面的逗号移到同时前面。", "同时，" to "，同时")
        )) Mic(before).use { f ->
            f.reply = { plan("replace", "punctuation", patch.first, patch.second, command) }
            f.say(command, revisions(command)); assertEquals(listOf(patch.second), f.editor.writes)
            assertEquals(if (before.startsWith("行")) "行我知道了。" else "界面吧，同时可以", f.editor.currentText())
            f.say("撤销"); assertEquals(before, f.editor.currentText()); assertEquals(1, f.requests.size)
        }
        Mic("蓝莓，蓝莓").use { f ->
            val cmd = "蓝莓换成青梅"
            f.reply = { plan("replace", "document", "蓝莓", "青梅", cmd) }
            f.decision = { card ->
                assertEquals(VoiceReview.Phase.PICK, card.phase); assertEquals(2, card.items.size)
                assertTrue(f.editor.writes.isEmpty()); assertTrue(card.choose(1)); assertFalse(card.choose(0))
            }
            f.say(cmd); assertEquals("蓝莓，青梅", f.editor.currentText())
            f.say("撤销"); assertEquals("蓝莓，蓝莓", f.editor.currentText()); assertEquals(1, f.requests.size)
        }
    }

    @Test fun pairedOperandsAreNotAnEmbeddedQuoteOrTwoSourceMentions() = runBlocking {
        val long = "明天上午十点去一号会议室"
        for ((old, value) in listOf(long to "待定", "组会" to "周一组会", "组会" to "组会纪要", "组会" to "组会和组会")) {
            for ((l, r) in listOf("" to "", "“" to "”", "‘" to "’", "「" to "」", "『" to "』", "\"" to "\"", "'" to "'", "＂" to "＂")) {
                val raw = "把$l$old${r}改成$l$value$r"
                val before = "备注：$old。"
                Mic(before).use { f ->
                    f.select(0, 0); f.reply = { plan("replace", "document", old, value, raw) }
                    f.say(raw, revisions(raw), true)
                    assertTrue(raw, f.reviews.isEmpty()); assertEquals(raw, 1, f.requests.size)
                    assertFalse(f.user(0).has("material")); assertEquals("备注：$value。", f.editor.currentText())
                    assertEquals(listOf(value), f.editor.writes); assertEquals(listOf(3, 3 + old.length), f.editor.events.single().subList(1, 3))
                    f.say("撤销"); assertEquals(before, f.editor.currentText()); assertEquals(1, f.requests.size)
                    assertEquals(listOf(value, old), f.editor.writes)
                    println("BOUND raw=$raw old=$old value=$value calls=1 cards=0 writes=1 undo=OK")
                }
            }
        }
    }
    @Test fun quotedArgumentsWithMixedDelimitersAndLiteralDestination() = runBlocking {
        for (raw in listOf("把“墨竹”改成「改」", "把『墨竹』换成改", "把墨竹改成“改”")) Mic("展品：墨竹。").use { f ->
            f.reply = { plan("replace", "document", "墨竹", "改", raw) }
            f.say(raw, revisions(raw), true)
            assertTrue(raw, f.reviews.isEmpty()); assertEquals("展品：改。", f.editor.currentText())
            f.say("撤销"); assertEquals("展品：墨竹。", f.editor.currentText()); assertEquals(1, f.requests.size)
        }
    }
    @Test fun aSingleQuoteAroundAnInstructionIsNotTwoAuthorizedArguments() = runBlocking {
        for ((l, r) in listOf("“" to "”", "‘" to "’", "「" to "」", "『" to "』", "\"" to "\"", "'" to "'", "＂" to "＂")) {
            val raw = "请逐字记录我下面这一句，不要编辑当前文稿：${l}把青屿换成岩城$r"
            val before = "驻点：青屿。"
            for (wrong in listOf(false, true)) Mic(before).use { f ->
                f.select(0, 0)
                f.reply = { if (wrong) plan("replace", "document", "青屿", "岩城", raw) else plan("dictate") }
                f.say(raw, revisions(raw), true)
                if (wrong) {
                    assertEquals(VoiceReview.Phase.APPLY, f.reviews.single().phase)
                    assertEquals(before, f.editor.currentText()); assertTrue(f.editor.writes.isEmpty())
                } else {
                    assertTrue(f.reviews.isEmpty()); assertEquals(raw + before, f.editor.currentText())
                    assertEquals(listOf(raw), f.editor.writes); f.say("撤销"); assertEquals(before, f.editor.currentText())
                }
                assertEquals(1, f.requests.size); assertFalse(f.user(0).has("material"))
            }
        }
    }
    @Test fun quotedWithdrawalCannotGrantMaterialAndBadBoundariesCannotAutoApply() = runBlocking {
        val before = "驻点：青屿。"
        val raw = "把“青屿”润色一下，算了，原样保留"
        for (wrong in listOf(false, true)) Mic(before).use { f ->
            f.reply = { if (wrong) plan("need", "quote", "青屿", instruction = raw) else plan("keep", "none", state="withdrawn") }
            f.say(raw, revisions(raw), true)
            assertTrue(f.editor.writes.isEmpty()); assertEquals(before, f.editor.currentText()); assertEquals(1, f.requests.size)
            assertFalse(f.user(0).has("material")); assertEquals(if (wrong) 1 else 0, f.reviews.size)
        }
        for (line in listOf("把“青屿改成岩城", "把“青屿”改为「岩城”", "他念了「把“青屿”换成“岩城”」", "原词青屿，青屿改成岩城")) Mic(before).use { f ->
            f.reply = { plan("replace", "document", "青屿", "岩城", line) }
            f.say(line, revisions(line), true); assertTrue(f.editor.writes.isEmpty())
            assertEquals(VoiceReview.Phase.APPLY, f.reviews.single().phase); assertEquals(before, f.editor.currentText())
        }
    }
    @Test fun quotedRepeatedDocumentAnchorStillNeedsAnOccurrence() = runBlocking {
        val before = "组会和组会。"; val raw = "把“组会”改成“周一组会”"
        Mic(before).use { f ->
            f.select(0, 0); f.reply = { plan("replace", "document", "组会", "周一组会", raw) }
            f.decision = { card ->
                assertEquals(VoiceReview.Phase.PICK, card.phase); assertEquals(2, card.items.size)
                assertTrue(f.editor.writes.isEmpty()); assertTrue(card.choose(1)); assertFalse(card.choose(0))
            }
            f.say(raw, revisions(raw), true); assertEquals("组会和周一组会。", f.editor.currentText())
            assertEquals(listOf("周一组会"), f.editor.writes); f.say("撤销"); assertEquals(before, f.editor.currentText())
            assertEquals(1, f.requests.size); assertEquals(1, f.reviews.size)
        }
    }
    @Test fun documentAnchorMustBeSpokenUniqueAndUnchanged() = runBlocking {
        val raw = "里面那个蓝莓换为青梅"
        for (initial in listOf("前言蓝莓结尾", "蓝莓和蓝莓", "没有目标", "前言蓝莓结尾!")) Mic(initial).use { f ->
            f.reply = {
                if (initial.endsWith('!')) f.editor.textBuffer.append('新')
                plan("replace", "document", "蓝莓", "青梅", raw)
            }
            f.say(raw); assertEquals(1, f.requests.size); assertFalse(f.requests.single().contains("前言"))
            if (initial == "前言蓝莓结尾") {
                assertEquals("前言青梅结尾", f.editor.currentText()); f.say("撤销"); assertEquals(initial, f.editor.currentText())
            } else {
                assertTrue(f.editor.writes.isEmpty())
                if (initial == "蓝莓和蓝莓") assertEquals(VoicePhase.Idle, f.phase) else assertTrue(f.phase is VoicePhase.Error)
            }
        }
    }
    @Test fun repeatQuoteNegationAndOrdinarySpeechStayLiteral() = runBlocking {
        val lines = listOf("对，对，对。", "对，对，对。", "别把逗号删掉。", "他说：“$request”", "在河边散步。")
        Mic().use { f ->
            f.reply = { plan("dictate") }
            for (s in lines) f.say(s, listOf(LiveTranscript(interim = s.take(2)), LiveTranscript(finalized = s)))
            assertEquals(lines, f.editor.writes)
            assertEquals(lines.joinToString(""), f.editor.currentText())
            f.say("撤销"); assertEquals(lines.dropLast(1).joinToString(""), f.editor.currentText())
        }
    }
    @Test fun unsafeRepliesCannotMutateOrBecomeSuccess() = runBlocking {
        val ok = plan("append", "turn", "", notice, request)
        for (answer in listOf("not JSON", ok.dropLast(1), ok + "{}", ok.replaceFirst("{", "{\"op\":\"dictate\","),
            ok.replaceFirst("{", "{\"offset\":0,"), ok.replace("append", "execute"), plan("dictate", text = request),
            plan("append", text = request + notice, instruction = request), plan("replace", "document", source, "改动", request),
            plan("replace", "selection", source, notice, request), plan("clarify", "none"), plan("keep", "none"))) Mic(source).use { f ->
            f.reply = { answer }; f.say(request)
            assertEquals(answer, source, f.editor.currentText()); assertTrue(f.editor.writes.isEmpty())
            assertTrue(f.phase is VoicePhase.Error); assertEquals(1, f.requests.size)
        }
    }
    @Test fun nativeGeminiRequiresSuccessfulStopAndSkipsThoughtParts() = runBlocking {
        for (reason in listOf("STOP", "MAX_TOKENS", "SAFETY")) Mic("邻居").use { f ->
            f.host.repository.updateSettings { it.copy(llmConfig = it.llmConfig.copy(
                baseUrl = "https://synthetic.invalid/v1beta", model = "gemini-synthetic")) }
            f.finish = reason
            f.reply = { plan("dictate") }
            f.say("新口述。")
            assertEquals(1, f.requests.size)
            assertFalse(f.requests.single().contains("邻居"))
            if (reason == "STOP") assertEquals(listOf("新口述。"), f.editor.writes)
            else { assertTrue(f.phase is VoicePhase.Error); assertTrue(f.editor.writes.isEmpty()) }
        }
    }

    @Test fun timeoutHttpFailureAndProviderTruncationNeverFallBackToRawCommit() = runBlocking {
        for (mode in listOf("timeout", "http", "length")) Mic("起点").use { f ->
            if (mode == "length") f.finish = "length"
            if (mode == "http") f.code = 503
            f.reply = { if (mode == "timeout") throw java.net.SocketTimeoutException("local test") else plan("dictate") }
            f.say("一条普通口述。")
            assertEquals(1, f.requests.size); assertTrue(f.editor.writes.isEmpty())
            val error = f.phase as VoicePhase.Error
            assertTrue(error.recoveryText.orEmpty().contains("普通口述")); assertTrue(error.message.contains("未"))
        }
    }
    @Test fun staleContextOrBadSecondResponseCannotWidenScope() = runBlocking {
        for (mode in listOf("setting", "moved", "repeat", "changed", "echo", "numbers", "switch")) Mic(source).use { f ->
            f.select(0, source.length)
            f.approve(source)
            val next = Editor("另一个输入框")
            if (mode == "setting") f.host.repository.updateSettings { it.copy(useSurroundingContext = false) }
            f.reply = {
                if (it == 1 && mode == "moved") f.select(0, 0)
                if (it == 2 && mode == "switch") f.host.mockConnection = next
                if (it == 1 || mode == "repeat") plan("need", "selection", instruction = request)
                else plan("replace", "selection", if (mode == "changed") "别的" else source,
                    when(mode) { "echo" -> request + notice; "numbers" -> notice.replace("4点", "9点"); else -> notice }, request)
            }
            f.say(request); assertTrue(mode, f.editor.writes.isEmpty() && next.writes.isEmpty())
            assertTrue(f.phase !is VoicePhase.SuccessToast); assertTrue(f.requests.size <= 2)
            if (mode in listOf("setting", "moved")) assertTrue(f.requests.none { it.contains(source) })
        }
    }
    private val mixed = "通知大家下午三点到四点开会，等等，改成四点到五点，语气正式一点"
    private val instruction = "等等，改成四点到五点，语气正式一点"
    private val formal = "会议通知\n请大家于下午4点到5点参加会议。"
    private val quote = "请原样记录她说的话：‘等等，改成四点到五点，语气正式一点。’"
    private val left = "无关的第一段🙂\n"
    private val right = "\n无关的末段。"

    private fun revisions(raw: String) = raw.indices.map { i ->
        val end = i + 1
        val split = if (end == raw.length) end else end / 2
        LiveTranscript(raw.take(split), raw.substring(split, end))
    }

    @Test fun correctedMeetingVersusQuotedCorrectionPreserveBothNeighborsAndUndo() = runBlocking {
        for ((raw, expected) in listOf(mixed to formal, quote to quote)) Mic(left + right).use { f ->
            f.select(left.length, left.length)
            val expectedCalls = if (raw == mixed) 2 else 1
            f.reply = { if (it == 2) f.verdict() else if (raw == mixed) plan("append", text = formal, instruction = instruction) else plan("dictate") }
            f.say(raw, revisions(raw), handsFree = true)
            assertEquals(expectedCalls, f.requests.size); assertEquals(raw, f.user(0)["speech"].asString)
            assertTrue(f.requests.none { it.contains("无关的第一段") || it.contains("无关的末段") })
            assertEquals(listOf(expected), f.editor.writes)
            assertEquals(left + expected + right, f.editor.currentText())
            assertTrue(f.phase is VoicePhase.SuccessToast)
            f.say("撤销")
            assertEquals(left + right, f.editor.currentText()); assertEquals(listOf(expected, ""), f.editor.writes)
            assertEquals(expectedCalls, f.requests.size)
            println("AB exact: raw=$raw; delivered=$expected; requests=$expectedCalls; undo=restored")
        }
    }

    @Test fun validShapeDoesNotAuthorizeStaleTimeNewNumbersOrEmbeddedInstruction() = runBlocking {
        for (wrong in listOf(formal.replace("4点到5点", "3点到4点"), formal.replace("4点到5点", "三点到四点"),
            formal.replace("4点到5点", "4点到6点"), formal.replace("下午", "上午"), formal + "地点：301室", formal + "语气正式一点。", formal + instruction)) {
            Mic(left + right).use { f ->
                f.select(left.length, left.length)
                f.reply = { plan("append", text = wrong, instruction = instruction) }
                f.say(mixed, revisions(mixed))
                assertTrue(wrong, f.editor.writes.isEmpty()); assertEquals(left + right, f.editor.currentText())
                assertTrue(f.phase is VoicePhase.Error)
                // An identical second proposal is not a verdict, even if structurally valid.
                assertEquals(if (instruction in wrong) 1 else 2, f.requests.size)
            }
        }
        Mic(left + right).use { f ->
            f.select(left.length, left.length)
            f.reply = { plan("dictate") }
            f.say(mixed, revisions(mixed))
            assertTrue(f.editor.writes.isEmpty()); assertTrue(f.phase is VoicePhase.Error)
        }
        for (cue in listOf(instruction, quote)) Mic(left + right).use { f ->
            f.select(left.length, left.length)
            f.reply = { plan("append", text = formal, instruction = cue) }
            f.say(quote, revisions(quote))
            assertTrue(f.editor.writes.isEmpty()); assertTrue(f.phase is VoicePhase.Error)
        }
    }

    @Test fun lateValidOrInvalidMixedMeetingNeverFollowsFocusOrFallsBackToWritingSpeech() = runBlocking {
        val valid = plan("append", text = formal, instruction = instruction)
        for (answer in listOf(valid, valid.dropLast(1), valid.replaceFirst("{", "{\"offset\":0,"))) Mic(left + right).use { f ->
            f.select(left.length, left.length)
            val other = Editor("另一个输入框")
            val arrived = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            f.reply = { arrived.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); answer }
            val job = launch { f.say(mixed, revisions(mixed)) }
            try {
                withTimeout(5000L) { arrived.await() }
                assertTrue(f.editor.writes.isEmpty()); f.host.mockConnection = other
            } finally { release.countDown() }
            job.join()
            assertTrue(f.editor.writes.isEmpty() && other.writes.isEmpty() && other.drafts.isEmpty())
            assertEquals(left + right, f.editor.currentText()); assertEquals("另一个输入框", other.currentText())
            assertTrue(f.phase !is VoicePhase.SuccessToast)
            assertFalse((f.phase as? VoicePhase.Error)?.recoveryText.orEmpty().contains(mixed))
            assertEquals(1, f.requests.size)
            println("AB switched: valid=${answer == valid}; oldWrites=0; newWrites=0; requests=1")
        }
    }

    @Test fun blindReviewHasNoContextOrPriorVerdictAndCannotCommandAnEdit() = runBlocking {
        val old = "右边放海报。"
        for (verdict in listOf("accept", "reject", "clarify", "replace", "need", "stale", "moved", "failed")) Mic(old).use { f ->
            val raw = if (verdict == "accept") "我并未让她把海报换成海图。" else "把海报换成海图。"
            f.reply = { n -> if (n == 1) plan("dictate") else {
                assertEquals(2, n); assertTrue(f.editor.writes.isEmpty())
                val input = f.user(1)
                assertEquals(setOf("speech", "review", "id"), input.keySet())
                assertEquals(raw, input["speech"].asString); assertEquals("literal", input["review"].asString)
                assertTrue(f.requests[1].contains("独立校对员")); assertFalse(f.requests[1].contains("右边放"))
                when (verdict) {
                    "stale" -> plan("accept", "none", "previous")
                    "moved" -> { f.select(0, 0); f.verdict() }
                    "failed" -> { f.finish = "length"; f.verdict() }
                    "replace" -> plan("replace", "document", "海报", "海图", raw)
                    "need" -> plan("need", "previous", instruction = raw)
                    else -> f.verdict(verdict)
                }
            } }
            f.say(raw, revisions(raw), true); assertEquals(2, f.requests.size)
            if (verdict == "accept") {
                assertEquals(listOf(raw), f.editor.writes); f.say("撤销"); assertEquals(2, f.requests.size)
            } else { assertTrue(f.editor.writes.isEmpty()); assertTrue(f.phase !is VoicePhase.SuccessToast) }
            assertEquals(old, f.editor.currentText())
        }
    }
    @Test fun reviewedDraftCannotBeReplacedByReviewerOrWriteAfterFieldChange() = runBlocking {
        for (mode in listOf("reject", "clarify", "rewrite", "mismatch", "extra", "switch", "changed", "timeout")) Mic("私有邻段").use { f ->
            val other = Editor("另一个框")
            f.reply = { n -> if (n == 1) plan("append", text = formal, instruction = instruction) else {
                assertEquals(setOf("speech", "review", "id", "candidate"), f.user(1).keySet())
                assertEquals(formal, f.user(1)["candidate"].asString); assertTrue(f.editor.writes.isEmpty())
                when (mode) {
                    "rewrite" -> plan("append", text = "新稿", instruction = instruction)
                    "mismatch" -> plan("accept", "none", "stale")
                    "extra" -> f.verdict().dropLast(1) + ",\"offset\":0}"
                    "switch" -> { f.host.mockConnection = other; f.verdict() }
                    "changed" -> { f.editor.textBuffer.append('字'); f.verdict() }
                    "timeout" -> throw java.net.SocketTimeoutException("fixture")
                    else -> f.verdict(mode)
                }
            } }
            f.say(mixed, revisions(mixed), true)
            assertEquals(2, f.requests.size); assertTrue(f.requests.none { it.contains("私有邻段") })
            assertTrue(f.editor.writes.isEmpty() && other.writes.isEmpty()); assertTrue(f.phase !is VoicePhase.SuccessToast)
        }
    }
    private val three = "须保留标题。\n明早集合。\n须保留署名。"
    private val middle = "请帮我处理选区，只润色中间那一行，两端保持原样。"
    private val revoke = "请润色整个选区，算了，保持原样。"
    private val changed = "只润色选区的最后一句，等等，改为只润色中间那句。"
    private val suffix = "只润色选区内的最后一句，里面仅改结尾两个字，其余照旧。"

    @Test fun fourFreshErrorsCannotUseTheirOwnRequestAsConsent() = runBlocking {
        for ((raw, scope) in listOf(middle to "selection", revoke to "selection", changed to "sentence", suffix to "sentence")) {
            Mic(left + three + right).use { f ->
                f.select(left.length, left.length + three.length)
                f.reply = { n -> if (n == 1) plan("need", scope, instruction = raw) else {
                    val data = f.user(1)
                    plan("replace", scope, data["material"].asString, "核对完毕。", raw)
                } }
                f.decision = { card ->
                    assertEquals(raw, card.speech); assertTrue(f.editor.writes.isEmpty()); assertEquals(1, f.requests.size)
                    assertEquals(if (scope == "selection") three else "须保留署名。", card.items.single().old)
                    assertTrue(card.dismiss()); assertFalse(card.choose(0))
                }
                f.say(raw, revisions(raw), true)
                assertEquals(1, f.reviews.size); assertEquals(1, f.requests.size); assertEquals(VoicePhase.Idle, f.phase)
                assertEquals(setOf("speech", "available"), f.user(0).keySet())
                assertTrue(f.requests.none { it.contains("须保留") || it.contains("明早集合") })
                assertEquals(left + three + right, f.editor.currentText()); assertTrue(f.editor.writes.isEmpty())
                println("FRESH wrong=$scope raw=$raw phase=" + f.reviews.single().phase + " dismissed; calls=1 material=0 writes=0")
            }
        }
    }
    @Test fun approvedNarrowLineAndAmendedWholeHaveDifferentGrants() = runBlocking {
        for (mode in listOf("narrow", "amended", "whole", "decline", "stale", "move", "setting", "hidden", "switch")) {
            val broad = mode == "whole" || mode == "decline"
            val raw = if (broad) "请将整个选区改写成一句话" else if (mode == "amended") changed else middle
            val scope = if (broad) "selection" else "line:middle"
            val span = if (broad) three else "明早集合。"
            val draft = "明晨集合。"
            val before = left + three + right
            Mic(before).use { f ->
                val other = Editor("另一框")
                f.select(left.length, left.length + three.length)
                f.reply = { n -> when (n) {
                    1 -> plan("need", scope, instruction = raw, state = if (mode == "amended") "amended" else "final")
                    2 -> {
                        assertEquals(span, f.user(1)["material"].asString); assertTrue(f.editor.writes.isEmpty())
                        plan("replace", scope, span, draft, raw)
                    }
                    else -> error("third request")
                } }
                f.decision = { card ->
                    assertTrue(f.editor.writes.isEmpty()); assertEquals(span, card.items.single().old)
                    if (card.phase == VoiceReview.Phase.APPLY) {
                        assertEquals(2, f.requests.size); assertEquals(draft, card.items.single().draft)
                        assertFalse(f.reviews.first().choose(0))
                        if (mode == "decline") card.dismiss() else card.choose(0)
                    } else {
                        assertEquals(1, f.requests.size)
                        assertEquals(if (broad || mode == "amended") VoiceReview.Phase.SEND else VoiceReview.Phase.SEND_AND_EDIT, card.phase)
                        when (mode) {
                            "stale" -> f.editor.textBuffer.append('变')
                            "move" -> { f.select(0, 0); f.voice.onSelectionUpdated(-1,-1,0,0,-1,-1) }
                            "setting" -> f.host.repository.updateSettings { it.copy(useSurroundingContext = false) }
                            "hidden" -> f.voice.stopRecordingOnTabSwitchOrWindowHidden()
                            "switch" -> f.host.mockConnection = other
                        }
                        card.choose(0); assertFalse(card.choose(0))
                    }
                }
                f.say(raw, revisions(raw), true)
                val success = mode in setOf("narrow", "amended", "whole")
                assertEquals(mode, if (success || mode == "decline") 2 else 1, f.requests.size)
                assertEquals(mode, if (broad || mode == "amended") 2 else 1, f.reviews.size)
                assertTrue(other.writes.isEmpty()); assertTrue(f.requests.none { it.contains("无关的第一段") || (!broad && it.contains("须保留")) })
                println("APPROVAL $mode calls=" + f.requests.size + " cards=" + f.reviews.map { it.phase } + " writes=" + f.editor.writes)
                if (success) {
                    assertEquals(listOf(draft), f.editor.writes); assertEquals(before.replace(span, draft), f.editor.currentText())
                    f.say("撤销"); assertEquals(before, f.editor.currentText()); assertEquals(listOf(draft, span), f.editor.writes)
                    assertEquals(2, f.requests.size)
                } else assertTrue(f.editor.writes.isEmpty())
            }
        }
    }
    @Test fun noDialogForDictationCreationMixedOrExactSpokenChange() = runBlocking {
        for (raw in listOf("上午八点到九点整理资料，下午两点到三点接待新人", "店员举例：“请把署名改成落款。”", "我没让他改成周三。", "再来，再来。")) {
            Mic().use { f ->
                f.reply = { plan("dictate") }; f.say(raw, revisions(raw), true)
                assertEquals(listOf(raw), f.editor.writes); assertEquals(1, f.requests.size); assertTrue(f.reviews.isEmpty())
                f.say("撤销"); assertEquals("", f.editor.currentText()); assertEquals(1, f.requests.size)
                println("AUTO dictate calls=1 cards=0 undo=OK raw=$raw")
            }
        }
        for (kind in listOf("compose", "append", "literal", "selected")) Mic(left + three + right).use { f ->
            val direct = kind == "literal" || kind == "selected"
            if (kind == "selected") f.select(left.length, left.length + three.length) else f.select(0, 0)
            val old = "明早集合。"
            val cue = if (kind == "compose") "帮我写一句集合提醒" else "请整理成正式的集合提醒"
            val raw = if (direct) "把署名改为落款" else if (kind == "compose") cue + "，明天早上集合。" else old + cue
            val draft = "请于明晨集合。"
            f.reply = { n -> when {
                n == 2 -> f.verdict()
                direct -> plan("replace", "document", "署名", "落款", raw)
                else -> plan(kind, anchor = if (kind == "append") old else "", text = draft, instruction = cue)
            } }
            f.say(raw, revisions(raw), true)
            assertTrue(f.reviews.isEmpty()); assertEquals(if (direct) 1 else 2, f.requests.size)
            assertTrue(f.requests.none { it.contains("须保留标题") || it.contains("无关的第一段") })
            val before = left + three + right
            assertEquals(if (direct) before.replace("署名", "落款") else draft + before, f.editor.currentText())
            assertEquals(1, f.editor.writes.size); val n = f.requests.size
            f.say("撤销"); assertEquals(n, f.requests.size); assertEquals(if (kind == "append") old + before else before, f.editor.currentText())
            println("AUTO $kind calls=$n cards=0 undo=OK")
        }
    }
    @Test fun amendedExactChangeWaitsForDiffAndCannotReuseAnOldCard() = runBlocking {
        val raw = "前面的决定撤回，还是把署名换成落款"
        var expired: VoiceReview? = null
        Mic(three).use { f ->
            f.select(0, 0)
            f.reply = { plan("replace", "document", "署名", "落款", raw, "amended") }
            f.decision = { card ->
                assertEquals(VoiceReview.Phase.APPLY, card.phase); assertTrue(f.editor.writes.isEmpty())
                assertEquals("署名", card.items.single().old); assertEquals("落款", card.items.single().draft)
                if (expired == null) { expired = card; assertTrue(card.dismiss()) }
                else { assertFalse(expired!!.choose(0)); assertTrue(card.choose(0)) }
            }
            f.say(raw, revisions(raw), true); assertEquals(VoicePhase.Idle, f.phase); assertTrue(f.editor.writes.isEmpty())
            f.say(raw, revisions(raw), true); assertEquals(three.replace("署名", "落款"), f.editor.currentText())
            f.say("撤销"); assertEquals(listOf("落款", "署名"), f.editor.writes); assertEquals(2, f.requests.size)
        }
    }
    @Test fun withdrawalUnresolvedTargetAndForgedApprovalNeverWrite() = runBlocking {
        for ((raw, answer) in listOf(revoke to plan("keep", "none", state="withdrawn"),
            changed to plan("clarify", "none", state="ambiguous"), suffix to plan("need", "sentence", instruction=suffix, state="ambiguous"),
            suffix to plan("replace", "document", "署名", "落款", suffix),
            revoke to plan("need", "selection", instruction=revoke).replaceFirst("{", "{\"confirmed\":true,"),
            middle to plan("need", "line:4", instruction=middle),
            middle to plan("need", "line:2", instruction=middle).replace("\"state\":\"final\"", "\"state\":true"))) {
            Mic(three).use { f ->
                f.select(0, three.length); f.reply = { answer }; f.say(raw, revisions(raw), true)
                assertTrue(f.reviews.isEmpty()); assertEquals(1, f.requests.size); assertTrue(f.editor.writes.isEmpty())
                assertEquals(three, f.editor.currentText()); assertFalse(f.user(0).has("material"))
            }
        }
    }
    @Test fun acknowledgementWithoutWriteHasNoSuccessOrSecondTry() = runBlocking {
        Mic("开头").use { f ->
            f.editor.ignore = true; f.reply = { plan("dictate") }; f.say("新的口述")
            assertEquals(listOf("新的口述"), f.editor.writes); assertEquals("开头", f.editor.currentText())
            assertTrue(f.phase is VoicePhase.Error)
        }
    }
}
