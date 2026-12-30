package com.typefree.ime.ime

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.LlmConfig
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.ime.ContinuousDictationTest.FakeEditor
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.network.PromptBuilder
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** The fake provider supplies a decision, not an assertion about model accuracy. Every request
 * is intercepted before DNS and passes through production serialization and response parsing. */
class VoiceSemanticsTest {
    private val gson = Gson()
    private fun op(kind: String, source: String, vararg args: Pair<String, String>) =
        mapOf("op" to kind, "source" to source, *args)
    private fun intent(vararg ops: Map<String, String>) = gson.toJson(ops)
    private fun draft(speech: String, scope: String = "turn") = intent(op("draft", speech, "scope" to scope))

    private class Provider(vararg scripted: String, mode: com.typefree.core.offline.OfflineMode = com.typefree.core.offline.OfflineMode.OFF) {
        val requests = mutableListOf<Pair<String, String>>()
        private val settings = AppSettings(pipelineMode = PipelineMode.DUAL_STAGE,
            offlineConfig = com.typefree.ime.data.OfflineModelConfig(mode = mode),
            sttConfig = com.typefree.ime.data.SttConfig(apiKey = ""),
            llmConfig = LlmConfig(enabled = true, baseUrl = "https://voice.invalid/v1", apiKey = "synthetic", model = "fake"))
        private val engine = AiPipelineEngine(httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.host == "voice.invalid")
            val buf = Buffer()
            request.body!!.writeTo(buf)
            val messages = JsonParser.parseString(buf.readUtf8()).asJsonObject.getAsJsonArray("messages")
            check(messages.size() == 2)
            check(messages[0].asJsonObject["role"].asString == "system")
            check(messages[1].asJsonObject["role"].asString == "user")
            val content = scripted[requests.size]
            requests += messages[0].asJsonObject["content"].asString to messages[1].asJsonObject["content"].asString
            val json = Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("role" to "assistant", "content" to content)))))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build())

        suspend fun say(turn: DictationTurn, e: FakeEditor, line: String) = turn.accept(line, e,
            classify = { engine.planContinuousSpeech(settings, it) },
            generate = { engine.draftContinuousSpeech(settings, it) })
    }

    @Test fun implicitNoticeAndQuotedTitleUseSeparatePlanningAndWritingRequests() = runBlocking {
        for (line in listOf("我今天要发一个通知，开头写各位同事，明天放假，落款小黎", "帮我写一份通知，标题叫“放假安排”，明天放假，落款小黎")) {
            val output = "放假安排\n各位同事：\n明天放假。\n小黎"
            val api = Provider(draft(line), output)
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            assertTrue(api.say(turn, e, line))
            assertEquals("前缀🙂$output", e.text)
            assertEquals(1, e.commits)
            assertEquals(VoiceSemantics.SYSTEM, api.requests.first().first)
            assertEquals(line, JsonParser.parseString(api.requests.first().second).asJsonObject["speech"].asString)
            assertTrue(api.requests.last().second.contains(PromptBuilder.CONTINUOUS_DRAFT))
            assertTrue(api.requests.last().second.contains(line))
            assertFalse(api.requests.toString().contains("前缀"))
        }
    }

    @Test fun conditionsPoliteQuestionsAndQuotedTitlesUseTextOnlyHybridRequests() = runBlocking {
        for ((speech, output) in listOf(
            "帮我写一份通知，如果下雨就改到室内" to "通知：如遇下雨，活动改到室内。",
            "能帮我拟一份通知吗？" to "通知：请各位留意【待补】。",
            "能帮我写一份标题叫“雨天安排”的通知吗？" to "雨天安排\n时间：【待补】"
        )) {
            val api = Provider(draft(speech), output, mode = com.typefree.core.offline.OfflineMode.HYBRID)
            val e = FakeEditor()
            assertTrue(api.say(DictationTurn(CorrectionTarget(e.cursor, "")), e, speech))
            assertEquals(2, api.requests.size)
            assertEquals(VoiceSemantics.SYSTEM, api.requests.first().first)
            assertEquals(speech, JsonParser.parseString(api.requests.first().second).asJsonObject["speech"].asString)
            assertTrue(api.requests.last().second.contains(PromptBuilder.CONTINUOUS_DRAFT))
            assertTrue(api.requests.last().second.contains(speech))
            assertEquals("前缀🙂$output", e.text)
            assertEquals(1, e.commits)
        }
    }

    @Test fun ordinaryQuestionsAreClassifiedButExplicitQuotesAreLiteral() = runBlocking {
        for (speech in listOf("如果下雨就改到室内吗？", "通知要怎么写？", "她说能帮我拟一份通知吗？")) {
            val api = Provider(intent(op("text", speech)))
            val e = FakeEditor()
            assertTrue(api.say(DictationTurn(CorrectionTarget(e.cursor, "")), e, speech))
            assertEquals(1, api.requests.size)
            assertEquals(speech, JsonParser.parseString(api.requests.single().second).asJsonObject["speech"].asString)
            assertEquals("前缀🙂$speech", e.text)
        }
        for (speech in listOf("他说：帮我写一份通知，如果下雨就改到室内", "“能帮我拟一份通知吗？”")) {
            val e = FakeEditor()
            val api = Provider()
            assertTrue(api.say(DictationTurn(CorrectionTarget(e.cursor, "")), e, speech))
            assertTrue(api.requests.isEmpty())
            assertEquals("前缀🙂$speech", e.text)
        }
    }

    @Test fun firstOrganizeRequestContainsItsOwnBrief() = runBlocking {
        val speech = "帮我整理成一份通知，明天下午三点开会"
        val output = "通知：明天下午三点开会。"
        for (scope in listOf("turn", "session")) {
            val api = Provider(draft(speech, scope), output)
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            assertTrue(api.say(turn, e, speech))
            assertEquals("前缀🙂$output", e.text)
            assertEquals(2, api.requests.size)
            val query = JsonParser.parseString(api.requests.first().second).asJsonObject
            assertFalse(query["hasSession"].asBoolean)
            assertEquals(speech, query["speech"].asString)
            assertTrue(api.requests.last().second.contains(speech))
            assertFalse(api.requests.last().second.contains("前缀"))
        }
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        assertTrue(turn.accept(speech, e) { assertEquals(speech, it); output })
        assertEquals("前缀🙂$output", e.text)
        val next = "帮我整理成一份通知，周五休息"
        val api = Provider(draft(next, "session"), "通知：周五休息。")
        assertTrue(api.say(turn, e, next))
        assertFalse(api.requests.last().second.contains("开会"))
        assertEquals("前缀🙂${output}通知：周五休息。", e.text)
    }

    @Test fun threeSegmentsComposeOnlyThisSessionThenReviseAndUndo() = runBlocking {
        val lines = listOf("参加人是小李", "明天两点集合", "记得带电脑")
        val collect = "把刚才这些整理成通知"
        val output = "通知：小李明天两点集合，记得带电脑。"
        val correction = "这里的两点不合适，换作三点吧"
        val undo = "刚那次调整收回吧"
        val api = Provider(*lines.map { intent(op("text", it)) }.toTypedArray(), draft(collect, "session"), output,
            intent(op("edit", correction, "mode" to "replace", "old" to "两点", "new" to "三点")), intent(op("undo", undo)))
        val e = FakeEditor("前缀🙂尾部", 4)
        val turn = DictationTurn(CorrectionTarget(4, ""))
        for (s in lines) assertTrue(api.say(turn, e, s))
        assertEquals("前缀🙂参加人是小李，明天两点集合，记得带电脑尾部", e.text)
        assertTrue(api.say(turn, e, collect))
        assertEquals("前缀🙂${output}尾部", e.text)
        assertTrue(api.requests[4].second.contains(lines.joinToString("，")))
        assertFalse(api.requests[3].second.contains("小李"))
        assertTrue(api.say(turn, e, correction))
        assertEquals("前缀🙂${output.replace("两点", "三点")}尾部", e.text)
        assertTrue(api.say(turn, e, undo))
        assertEquals("前缀🙂${output}尾部", e.text)
        assertEquals(7, api.requests.size)
        assertFalse(api.requests.toString().contains("前缀"))
        assertFalse(api.requests.toString().contains("尾部"))
    }

    @Test fun mixedOperationSourceMustCoverEveryCharacterInOrder() = runBlocking {
        val left = "明天下午两点开会，"
        val edit = "啊，把两点改成三点，"
        val right = "然后记得带电脑"
        val raw = left + edit + right
        val ops = listOf(op("text", left), op("edit", edit, "mode" to "replace", "old" to "两点", "new" to "三点"), op("text", right))
        val following = "那个文件也带上。"
        val api = Provider(gson.toJson(ops), intent(op("text", following)))
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        assertTrue(api.say(turn, e, raw))
        assertEquals("前缀🙂明天下午三点开会，记得带电脑", e.text)
        assertEquals(1, e.commits)
        assertTrue(api.say(turn, e, following))
        assertEquals("前缀🙂明天下午三点开会，记得带电脑，那个文件也带上。", e.text)
        assertEquals(2, api.requests.size)
        val invalid = listOf(gson.toJson(ops.reversed()), gson.toJson(ops.dropLast(1)),
            gson.toJson(ops).replace("\"new\":\"三点\"", "\"new\":\"五点\""),
            intent(op("text", raw, "start" to "0")), intent(op("deleteDocument", raw)),
            "[{\"op\":\"undo\",\"op\":\"text\",\"source\":\"$raw\"}]", "[] trailing", "{\"text\":\"arbitrary\"}")
        for (result in invalid) {
            assertTrue(turn.accept(raw, e, { result }) { error("untrusted request") })
            assertEquals(2, e.commits)
        }
    }

    @Test fun preserveReportedSpeechAndDoNotTreatQuotedTitleAsReportedSpeech() = runBlocking {
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        val reported = "他说：帮我写一份通知，标题叫“放假安排”"
        assertTrue(Provider().say(turn, e, reported))
        val ordinary = "帮我问王总几点开会"
        val api = Provider(intent(op("text", ordinary)))
        assertTrue(api.say(turn, e, ordinary))
        assertTrue(e.text.endsWith(ordinary))
        assertTrue(e.text.contains(reported))
        assertEquals(1, api.requests.size)
    }

    @Test fun staleEarlierSegmentBlocksDraftBeforeMaterialLeavesDevice() = runBlocking {
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        for (line in listOf("先说甲", "再说乙", "还有丙")) turn.accept(line, e) { error("unexpected") }
        e.text = e.text.replace("甲", "丁")
        val line = "把刚才这些整理成通知"
        val api = Provider(draft(line, "session"))
        assertFalse(api.say(turn, e, line))
        assertEquals(1, api.requests.size)
        assertFalse(api.requests.single().second.contains("先说"))
        assertEquals(3, e.commits)
    }

    @Test fun rejectSelectionEgressAndOverflowRatherThanSilentlySummarizingASuffix() = runBlocking {
        val ask = "把刚才这些整理成通知"
        val selected = FakeEditor("用户选中")
        selected.start = 0
        val selection = DictationTurn(CorrectionTarget(0, selected.text, true))
        val api = Provider(draft(ask, "session"))
        assertTrue(api.say(selection, selected, ask))
        assertFalse(api.requests.toString().contains("用户选中"))
        assertEquals(0, selected.commits)
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        repeat(3) { turn.accept("甲".repeat(200), e) { error("unexpected") } }
        assertTrue(turn.accept(ask, e, { draft(ask, "session") }) { error("truncated material") })
        assertEquals(3, e.commits)
    }

    @Test fun joinAcrossFinalsWithoutDoublingPunctuation() {
        for ((a, b, sep) in listOf(Triple("带电脑", "那个文件", "，"), Triple("带电脑。", "那个文件", ""),
            Triple("带电脑", "，还有水", ""), Triple("bring", "the laptop", " "), Triple("Ready.", "Next", " "),
            Triple("会议", "Room A", " "), Triple("Hello", "世界", " "), Triple("Yes ", "please", ""),
            Triple("notes", "\nnext", ""))) assertEquals("$a|$b", sep, SegmentJoin.between(a, b))
    }
}
