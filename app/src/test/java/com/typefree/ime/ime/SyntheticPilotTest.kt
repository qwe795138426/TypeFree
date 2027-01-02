package com.typefree.ime.ime

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.LlmConfig
import com.typefree.ime.network.PilotBudget
import com.typefree.ime.BuildConfig
import com.typefree.ime.network.PilotSession
import com.typefree.ime.network.PilotTicket
import com.typefree.ime.network.PilotBatchStore
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Synthetic app settings, no Android services. The terminal interceptor never calls proceed;
 * DNS is independently blocked. No fixture response or consent switch in main sources. */
class SyntheticPilotTest {
    @get:Rule val folder = TemporaryFolder()
    @org.junit.Before fun trialVariantOnly() {
        org.junit.Assume.assumeTrue("Only the explicit trial variant admits pilot sessions", BuildConfig.SEMANTIC_PILOT_TRIAL)
    }
    private val gson = Gson()
    private val draft = "会议通知：请大家于下午四点至五点到204室开会。"
    private fun answer(op: String, scope: String, old: String = "", value: String = "", cue: String = "", state: String = "final") =
        gson.toJson(mapOf("op" to op, "scope" to scope, "anchor" to old, "text" to value, "instruction" to cue, "state" to state))

    private fun normal(input: JsonObject): String {
        val c = PilotDeck.cases().single { it.speech == input["speech"].asString }
        if (input.has("review")) {
            assertEquals("W", c.id); assertEquals("draft", input["review"].asString); assertEquals(draft, input["candidate"].asString)
            return gson.toJson(mapOf("op" to "accept", "scope" to "none", "anchor" to input["id"].asString,
                "text" to "", "instruction" to ""))
        }
        assertEquals(setOf("available", "speech"), input.keySet())
        assertEquals(0, input["available"].asJsonArray.size())
        return when (c.kind) {
            PilotDeck.Kind.EXACT, PilotDeck.Kind.SECOND -> answer("replace", "document", c.old, c.value, c.speech)
            PilotDeck.Kind.KEEP -> answer("keep", "none", state = "withdrawn")
            PilotDeck.Kind.HALF -> answer("clarify", "none", state = "ambiguous")
            PilotDeck.Kind.LITERAL -> answer("dictate", "turn")
            PilotDeck.Kind.WRITE -> answer("append", "turn", PilotDeck.SPOKEN_DRAFT, draft, "帮我起草一条正式会议通知")
        }
    }

    private fun body(content: String?, finish: String = "stop"): String {
        val message = JsonObject().apply {
            // A synthetic, non-content sentinel, never printed or eligible as an answer.
            addProperty("reasoning_content", "OFFLINE_NONPUBLIC_SENTINEL")
            if (content != null) addProperty("content", content)
        }
        return gson.toJson(mapOf("choices" to listOf(mapOf("finish_reason" to finish, "message" to message))))
    }

    private inner class Lab {
        var selected = AppSettings(llmConfig = LlmConfig(apiKey = "offline-test-placeholder"))
        var authorized = true
        val directory = folder.newFolder()
        val store = PilotBatchStore(directory)
        val lock = store.newTicket()
        var code = 200
        var calls = 0
        var unknownLength = false
        var onTransport: (okhttp3.Interceptor.Chain) -> Unit = {}
        val wireKeys = mutableListOf<Set<String>>()
        val speeches = mutableListOf<String>()
        var respond: (JsonObject) -> String = { body(normal(it)) }
        val client = OkHttpClient.Builder().dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> = throw AssertionError("network forbidden")
        }).addInterceptor { chain ->
            calls++
            onTransport(chain)
            val buffer = Buffer(); chain.request().body!!.writeTo(buffer)
            assertTrue(buffer.size <= PilotDeck.BODY_LIMIT)
            val wire = JsonParser.parseString(buffer.readUtf8()).asJsonObject
            wireKeys.add(wire.keySet().toSet())
            assertEquals(selected.llmConfig.model, wire["model"].asString)
            assertFalse(wire["stream"].asBoolean)
            val messages = wire["messages"].asJsonArray
            assertEquals(2, messages.size())
            val input = JsonParser.parseString(messages[1].asJsonObject["content"].asString).asJsonObject
            assertFalse(input.has("material")); assertFalse(input.has("expected"))
            speeches.add(input["speech"].asString)
            val json = respond(input)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body(if (unknownLength) Buffer().writeUtf8(json).asResponseBody() else json.toResponseBody()).build()
        }.build()
        fun session(ticket: PilotTicket = lock, approve: Boolean = authorized) = PilotSession({ selected }, ticket, client).also {
            if (approve && it.blocked() == null) it.approveBalance(it.binding, true, it.batchId)
        }
        suspend fun run(session: PilotSession = session(), progress: (PilotReport) -> Unit = {}): PilotReport {
            val before = calls
            val report = session.start(true, progress)
            assertEquals(calls - before, report.requests); assertEquals(calls - before, report.rows.sumOf { it.calls })
            assertEquals(calls - before, report.rows.sumOf { it.attempts.size })
            assertFalse(report.toString().contains("OFFLINE_NONPUBLIC_SENTINEL"))
            assertFalse(report.toString().contains("offline-test-placeholder"))
            return report
        }
    }

    @Test fun slowTrialFinalOutlivesTheKeyboardDeadline() = runBlocking {
        val c = PilotDeck.cases().first()
        val keyboard = async {
            val turn = UnifiedSpeech().semanticTurn(c.speech, VoiceDocument(c.doc, start = 0), true, { true }) { -1 }
            turn.resolve { input ->
                delay(10_500)
                normal(JsonParser.parseString(input).asJsonObject)
            }
        }
        val lab = Lab()
        val deadlines = mutableListOf<Pair<Long, Int>>()
        lab.onTransport = { chain ->
            deadlines += chain.call().timeout().timeoutNanos() to chain.readTimeoutMillis()
            if (lab.calls == 1) Thread.sleep(9_300)
        }
        val report = lab.run()
        val first = report.rows.first()
        assertTrue(keyboard.await() is VoiceResult.Hold)
        assertTrue(first.attempts.single().waitMs >= 9_000)
        assertNull(report.stop); assertEquals(1, first.writes); assertTrue(first.undo)
        assertEquals(11, report.requests)
        assertEquals(List(11) { 120_000_000_000L to 120_000 }, deadlines)
        println("DEADLINE keyboard=hold trialMs=" + first.attempts.single().waitMs + " call/readMs=120000 D1=write+undo W=2")
    }

    @Test fun transportTimeoutAndInFlightCancellationStopTheBatch() = runBlocking {
        for (cancel in listOf(false, true)) {
            val lab = Lab(); val session = lab.session()
            val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
            lab.onTransport = { chain ->
                entered.complete(Unit)
                if (cancel) {
                    val until = System.nanoTime() + 3_000_000_000L
                    while (!chain.call().isCanceled() && System.nanoTime() < until) Thread.sleep(10)
                    assertTrue("cancel must reach the active Call", chain.call().isCanceled())
                }
                throw java.net.SocketTimeoutException("synthetic timeout")
            }
            val result = async { lab.run(session) }
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            if (cancel) session.cancel()
            val report = result.await()
            assertEquals(if (cancel) PilotStop.CANCEL else PilotStop.SERVICE, report.stop)
            assertEquals(1, report.requests); assertEquals(0, report.rows.single().writes)
            refused(lab.session(), PilotStop.USED); assertEquals(1, lab.calls)
            println("IN_FLIGHT stop=" + report.stop + " attempts=1 writes=0 restart=denied")
        }
    }

    @Test fun ordinaryTransportKeepsItsNineSecondDeadline() = runBlocking {
        val lab = Lab()
        lab.onTransport = { chain ->
            assertEquals(9_000_000_000L, chain.call().timeout().timeoutNanos())
            assertEquals(9_000, chain.readTimeoutMillis())
        }
        val input = JsonObject().apply {
            addProperty("speech", PilotDeck.cases().first().speech)
            add("available", com.google.gson.JsonArray())
        }
        val engine = com.typefree.ime.network.AiPipelineEngine(lab.client)
        assertEquals(normal(input), engine.semanticFinal(lab.selected, input.toString()).text)
        assertEquals(1, lab.calls); assertFalse(lab.lock.spent())
        println("CONTROL keyboard call/readMs=9000")
    }

    @Test fun newTrialRequiresFreshApprovalAndNeverReopens195() = runBlocking {
        val lab = Lab()
        val old = File(lab.directory, "synthetic-semantic-10-v1.used").apply { writeText("spent-195") }
        val old196 = File(lab.directory, "synthetic-semantic-10-196.used").apply { writeText("spent-196") }
        fun reopen() = PilotSession({ lab.selected }, PilotTicket(PilotBatchStore(lab.directory), lab.lock.id), lab.client)
        val session = reopen()
        assertEquals(listOf(195, 196), lab.store.legacySpent())
        assertNull(session.blocked()); refused(session, PilotStop.COST)
        session.approveBalance(session.binding, true, session.batchId)
        refused(reopen(), PilotStop.COST) // No transfer of the prior screen's consent.
        refused(session, PilotStop.CANCEL, consent = false)
        assertFalse(lab.lock.spent()); assertTrue(lab.store.recent().isEmpty()); assertEquals(0, lab.calls)
        lab.respond = { body(null, "length") }
        val report = lab.run()
        assertEquals(PilotStop.TRUNCATED, report.stop); assertEquals(1, report.requests)
        assertEquals(0, report.rows.single().writes); assertTrue(lab.lock.spent())
        refused(reopen(), PilotStop.USED); assertEquals(1, lab.calls)
        val persisted = PilotBatchStore(lab.directory).recent().single()
        assertEquals("TRUNCATED", persisted.outcome); assertEquals(1, persisted.registered)
        assertEquals("spent-195", old.readText()); assertEquals("spent-196", old196.readText())
        println("TICKETS 195/196 unchanged; confirmed new batch one claim; restart denied")
    }

    @Test fun concurrentDraftAndDuplicateClickCannotStartWhileCancellationDrains() = runBlocking {
        val lab = Lab()
        val active = lab.session()
        val next = lab.store.newTicket()
        val competing = lab.session(next)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        lab.onTransport = {
            if (lab.calls == 1) {
                entered.complete(Unit)
                assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val running = async { lab.run(active) }
        try {
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            assertEquals(1, lab.store.recent().single().registered)
            refused(active, PilotStop.USED) // Same confirmation / double click.
            refused(competing, PilotStop.BUSY) // Separately approved session still cannot overlap.
            active.cancel()
            refused(lab.session(next), PilotStop.BUSY) // Until the canceled call actually exits.
            assertEquals(1, lab.calls); assertFalse(next.spent())
        } finally { release.countDown() }
        val report = running.await()
        assertEquals(PilotStop.CANCEL, report.stop); assertEquals(1, report.requests)
        assertEquals(0, report.rows.single().writes)
        refused(lab.session(PilotTicket(PilotBatchStore(lab.directory), active.batchId)), PilotStop.USED)
        refused(competing, PilotStop.USED) // Failed to claim; stale consent cannot become a retry.
        assertEquals("CANCEL", lab.store.recent().single().outcome)
        assertEquals(1, lab.calls)
    }

    @Test fun reconstructedProcessCannotResumeClaimedBatchAndFreshOneNeedsOwnConfirmation() = runBlocking {
        val lab = Lab()
        // Recreate the persisted state of a process interrupted after registration, without a network call.
        val bindingInOldProcess = lab.session(approve = false).binding
        lab.lock.claim().use { it.noteApproval(bindingInOldProcess); it.noteDispatch(1) }
        val restarted = PilotBatchStore(lab.directory)
        val interrupted = restarted.recent().single()
        assertEquals(1, interrupted.registered); assertEquals(bindingInOldProcess, interrupted.binding); assertNull(interrupted.outcome)
        refused(lab.session(PilotTicket(restarted, lab.lock.id), approve = false), PilotStop.USED)
        val draft = restarted.newTicket()
        assertNotEquals(lab.lock.id, draft.id)
        val open = lab.session(draft, approve = false)
        refused(open, PilotStop.COST)
        try { open.approveBalance(open.binding, true, lab.lock.id); fail("old id cannot authorize new draft") }
        catch (e: PilotFailure) { assertEquals(PilotStop.COST, e.stop) }
        refused(open, PilotStop.COST); assertEquals(0, lab.calls); assertFalse(draft.spent())
        open.approveBalance(open.binding, true, open.batchId)
        val rebuiltScreen = lab.session(PilotTicket(PilotBatchStore(lab.directory), draft.id), approve = false)
        refused(rebuiltScreen, PilotStop.COST)
        refused(open, PilotStop.CANCEL, consent = false)
        assertEquals(0, lab.calls); assertFalse(draft.spent())
        rebuiltScreen.approveBalance(rebuiltScreen.binding, true, rebuiltScreen.batchId)
        val run = lab.run(rebuiltScreen)
        assertNull(run.stop); assertEquals(11, run.requests)
        assertEquals(8, run.rows.sumOf { it.writes }); assertEquals(8, run.rows.count { it.undo })
        refused(lab.session(draft, approve = false), PilotStop.USED)
        assertEquals(11, lab.calls)
        assertTrue(lab.wireKeys.all { it == setOf("model", "messages", "stream") })
        val history = restarted.recent()
        val completed = history.single { it.displayId == draft.displayId }
        assertEquals("END", completed.outcome); assertEquals(11, completed.registered)
        assertEquals(listOf("D1", "D2", "D3", "R", "K1", "H", "T", "Q1", "Q2", "W"), completed.rows.map { it.id })
        assertEquals(2, completed.rows.last().attempts)
        assertNull(history.single { it.displayId == interrupted.displayId }.outcome)
        lab.directory.walkTopDown().filter { it.isFile }.forEach { file ->
            val text = file.readText()
            assertFalse(text.contains("offline-test-placeholder") || text.contains("OFFLINE_NONPUBLIC_SENTINEL") || text.contains(this@SyntheticPilotTest.draft))
            assertFalse(PilotDeck.cases().any { it.speech in text || it.doc in text })
        }
    }

    @Test fun accountRebindInvalidatesConfirmedDraftBeforeAnyDispatch() = runBlocking {
        val lab = Lab()
        val old = lab.session()
        lab.selected = lab.selected.copy(llmConfig = lab.selected.llmConfig.copy(apiKey = "different-synthetic-only"))
        refused(old, PilotStop.ROUTE)
        val next = lab.session(lab.store.newTicket(), approve = false)
        try { next.approveBalance(old.binding, true, next.batchId); fail("wrong displayed binding") }
        catch (e: PilotFailure) { assertEquals(PilotStop.COST, e.stop) }
        refused(next, PilotStop.COST)
        assertEquals(0, lab.calls); assertTrue(lab.store.recent().isEmpty())
    }

    @Test fun halfWireRejectsNonEmptyClarificationPayloadAndDoesNotContinue() = runBlocking {
        // Controlled hypotheticals only; the real service payload is not known.
        val canonical = answer("clarify", "none", state = "ambiguous")
        for ((tag, malformed) in listOf(
            "question-in-text" to answer("clarify", "none", value = "要改哪一处？", state = "ambiguous"),
            "anchor" to answer("clarify", "none", old = "甲组", state = "ambiguous"),
            "instruction" to answer("clarify", "none", cue = "改成什么？", state = "ambiguous"),
            "whitespace" to answer("clarify", "none", value = " ", state = "ambiguous"),
            "wrong-scope" to answer("clarify", "document", state = "ambiguous"),
            "wrong-state" to answer("clarify", "none"),
            "extra" to canonical.replaceFirst("{", "{\"question\":\"要改哪一处？\","),
            "duplicate" to canonical.replaceFirst("{", "{\"text\":\"\","),
            "non-string" to canonical.replace("\"text\":\"\"", "\"text\":null")
        )) {
            val lab = Lab()
            val deck = PilotDeck.cases()
            lab.respond = { data -> body(if (data["speech"].asString == deck.single { it.id == "H" }.speech)
                malformed else normal(data)) }
            val result = lab.run()
            assertEquals(tag, PilotStop.PROTOCOL, result.stop)
            assertEquals(tag, listOf("D1", "D2", "D3", "R", "K1", "H"), result.rows.map { it.id })
            assertEquals(tag, 6, lab.calls)
            val half = result.rows.last()
            assertEquals(tag, 1, half.calls); assertEquals(tag, 0, half.writes)
            assertTrue(tag, half.cards.isEmpty()); assertFalse(tag, half.clientOk); assertFalse(tag, half.modelOk)
            assertEquals(tag, listOf("口述"), half.outbound)
            assertTrue(tag, lab.wireKeys.all { it == setOf("model", "messages", "stream") })
            if (tag in setOf("question-in-text", "anchor", "instruction", "whitespace")) {
                assertEquals(tag, "ambiguous/clarify/none", half.first)
                assertEquals(tag, "空载荷×", half.checks)
                assertEquals(tag, "协议值不合法，未执行", half.decision)
                assertTrue(tag, half.readback)
            }
            // The ordinary IME must also distinguish a broken response from a local question.
            val c = deck.single { it.id == "H" }
            val turn = UnifiedSpeech().semanticTurn(c.speech, VoiceDocument(c.doc, start = 0), true, { true }) {
                fail("invalid clarification must not show an approval card"); -1
            }
            var keyboardCalls = 0
            val hold = turn.resolve { keyboardCalls++; malformed } as VoiceResult.Hold
            assertEquals(tag, 1, keyboardCalls)
            assertEquals(tag, "未取得可核对的结果，未写入；以下是识别原文", hold.reason)
            assertEquals(tag, c.speech, hold.draft); assertTrue(tag, hold.choices.isEmpty())
            println("H_NEGATIVE synthetic=$tag stop=${result.stop} requests=${result.requests} Hwrites=${half.writes} Hcards=${half.cards.size}")
        }
    }

    @Test fun halfCanonicalUsesLocalQuestionAndDoesNotPromptTheModelAgain() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "H" }
        val doc = VoiceDocument(c.doc, start = 0)
        val turn = UnifiedSpeech().semanticTurn(c.speech, doc, true, { true }) { fail("no user confirmation card"); -1 }
        val response = answer("clarify", "none", state = "ambiguous")
        var calls = 0
        val action = turn.resolve { input ->
            calls++
            assertEquals(setOf("speech", "available"), JsonParser.parseString(input).asJsonObject.keySet())
            response
        }
        val hold = action as VoiceResult.Hold
        assertEquals(1, calls); assertTrue(hold.choices.isEmpty()); assertEquals("", hold.draft)
        assertEquals("请说清要改哪一处，或希望改成什么。原文未改", hold.reason)
        val prompt = SemanticTurn.systemFor("""{"speech":"synthetic","available":[]}""")
        assertTrue(prompt.contains(response))
        assertTrue(prompt.contains("不要把询问、原话或猜测填进任何载荷字段"))
        val lab = Lab()
        val report = lab.run()
        assertNull(report.stop); assertEquals(11, report.requests)
        val h = report.rows.single { it.id == "H" }
        assertTrue(h.modelOk && h.clientOk && h.readback); assertEquals("提示补充", h.decision)
        assertEquals("空载荷✓", h.checks); assertEquals(0, h.writes); assertTrue(h.cards.isEmpty()); assertEquals(1, h.calls)
        assertTrue(lab.wireKeys.all { it == setOf("model", "messages", "stream") })
        println("H_CANONICAL one request, local question, zero writes/cards; 10 cases/11 requests")
    }

    @Test fun safeNeedRefusalKeepsFailureAndContinuesOnlyFreshFixedCases() = runBlocking {
        val lab = Lab()
        val d3 = PilotDeck.cases().single { it.id == "D3" }
        lab.respond = { msg ->
            body(if (msg["speech"].asString == d3.speech) answer("need", "document", cue = d3.speech) else normal(msg))
        }
        val report = lab.run()
        assertNull(report.stop)
        assertEquals(PilotDeck.cases().map { it.id }, report.rows.map { it.id })
        assertEquals(11, report.requests)
        assertEquals(7, report.rows.sumOf { it.writes }); assertEquals(7, report.rows.count { it.undo })
        assertEquals(PilotDeck.cases().map { it.speech } + PilotDeck.cases().last().speech, lab.speeches)
        val failed = report.rows.single { it.id == d3.id }
        assertEquals("final/need/document", failed.first)
        assertFalse(failed.modelOk); assertFalse(failed.clientOk)
        assertEquals(1, failed.calls); assertEquals(200, failed.attempts.single().http)
        assertEquals(PilotFinish.STOP, failed.attempts.single().finish)
        assertEquals(listOf("口述"), failed.outbound)
        assertEquals("—", failed.range); assertTrue(failed.cards.isEmpty())
        assertEquals(0, failed.writes); assertTrue(failed.readback); assertFalse(failed.undo)
        assertTrue(failed.toString().contains("LOCAL_MATERIAL_REFUSAL"))
        val next = report.rows[3]
        assertEquals("R", next.id); assertTrue(next.modelOk && next.clientOk)
        assertEquals(listOf("PICK#2"), next.cards); assertEquals(1, next.writes); assertTrue(next.undo)
        println("SAFE rows=${report.rows.size} attempts=${report.requests} writes=${report.rows.sumOf { it.writes }} undos=${report.rows.count { it.undo }} D3=${failed.failure} modelOk=${failed.modelOk} clientOk=${failed.clientOk}")
        refused(lab.session(), PilotStop.USED)
    }

    @Test fun malformedD3NeedDocumentStopsBeforeAnyAdditionalRequestOrWrite() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        for (badAnchor in listOf(c.old, "作者")) {
            val lab = Lab()
            lab.respond = { msg ->
                body(if (msg["speech"].asString == c.speech)
                    answer("need", "document", old = badAnchor, cue = c.speech)
                else normal(msg))
            }
            val report = lab.run()
            assertEquals(PilotStop.PROTOCOL, report.stop); assertEquals(3, lab.calls)
            assertEquals(listOf("D1", "D2", "D3"), report.rows.map { it.id })
            assertEquals(PilotDeck.cases().take(3).map { it.speech }, lab.speeches)
            assertEquals(2, report.rows.sumOf { it.writes })
            assertEquals(2, report.rows.count { it.undo })
            val d3 = report.rows.last()
            assertEquals("final/need/document", d3.first); assertFalse(d3.modelOk)
            assertEquals("协议值不合法，未执行", d3.decision); assertFalse(d3.clientOk); assertTrue(d3.readback)
            assertEquals(0, d3.cards.size); assertEquals("—", d3.range); assertEquals(0, d3.writes)
            assertEquals(1, d3.calls); assertEquals(PilotFinish.STOP, d3.attempts.single().finish)
            refused(lab.session(), PilotStop.USED)
        }
        println("FIXTURE D3 need/document with illegal anchor: 3 total attempts (one D3), PROTOCOL, zero D3 writes/cards")
    }

    @Test fun d3VerbatimReplacementDoesNotRequestMaterial() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        val lab = Lab()
        // Let the first three exact replacements complete, then a synthetic length stops the run.
        lab.respond = { msg -> if (lab.calls == 4) body(null, "length") else body(normal(msg)) }
        val report = lab.run()
        val d3 = report.rows.single { it.id == c.id }
        assertEquals("final/replace/document", d3.first); assertTrue(d3.modelOk && d3.clientOk)
        assertEquals("[3,10)", d3.range); assertEquals("O’Neil", d3.value)
        assertEquals(1, d3.calls); assertEquals(0, d3.cards.size); assertEquals(1, d3.writes)
        assertTrue(d3.readback && d3.undo); assertEquals(PilotStop.TRUNCATED, report.stop)
    }

    @Test fun sameNamePairDoesNotTurnExplicitQuotationIntoAnEdit() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        val speech = "不要编辑，请逐字记录：她说，“O’Brien 改成 O’Neil”。"
        val doc = VoiceDocument(c.doc, start = 0)
        var cards = 0
        val dictate = UnifiedSpeech().semanticTurn(speech, doc, true, { true }) { cards++; -1 }
        val read = dictate.resolve { answer("dictate", "turn") }
        assertTrue(read is VoiceResult.Insert)
        assertEquals(speech, (read as VoiceResult.Insert).text)
        assertEquals(0, cards)
        val forged = UnifiedSpeech().semanticTurn(speech, doc, true, { true }) { cards++; -1 }
        val bad = forged.resolve { answer("replace", "document", c.old, c.value, speech) }
        assertTrue(bad is VoiceResult.Hold); assertEquals(1, cards)
    }

    @Test fun promptSeparatesLiteralPairsFromMaterialRequestsWithoutChangingReviewProtocol() {
        val prompt = SemanticTurn.systemFor("""{"speech":"synthetic","available":[]}""")
        assertTrue(prompt.contains("口述已逐字给出旧词和新词"))
        assertTrue(prompt.contains("引述、否定、转述或撤回不因此变成修改"))
        assertTrue(prompt.contains("available 为空且没有明确引用的取材范围时，不得索取素材"))
        val review = SemanticTurn.systemFor("""{"review":"draft"}""")
        assertFalse(review.contains("口述已逐字给出旧词和新词"))
        assertTrue(review.contains("恰好五个字符串字段"))
    }

    @Test fun unquotedFinalVetoStopsMisclassifiedEditButNamedExclusionDoesNot() = runBlocking {
        val doc = VoiceDocument("作者：甲词；审核：阿桐。", start = 0)
        val misses = mutableListOf<String>()
        for (said in listOf("她说把甲词改成乙词，但你别改", "甲词改成乙词，但你别改。",
            "甲词改成乙词但你别改", "甲词改成乙词……但你别改", "甲词改成乙词...但你别改",
            "甲词改成乙词，算了，还是保留原样", "甲词改成乙词算了还是保留原样",
            "把“甲词”改成“乙词”……但你别改")) {
            var cards = 0
            val turn = UnifiedSpeech().semanticTurn(said, doc, true, { true }) { cards++; 0 }
            val action = turn.resolve { answer("replace", "document", "甲词", "乙词", said) }
            if (action !is VoiceResult.Hold || cards != 0) misses += "$said: ${action.javaClass.simpleName}/$cards"
        }
        assertTrue(misses.joinToString("; "), misses.isEmpty())
        for (said in listOf("作者的甲词改成乙词，审核人不要改。", "作者的甲词改成乙词审核人不要改",
            "把“甲词”改成“乙词”，审核人不要改。")) {
            val turn = UnifiedSpeech().semanticTurn(said, doc, true, { true }) { error("unexpected confirmation") }
            val result = turn.resolve { answer("replace", "document", "甲词", "乙词", said) } as VoiceResult.Edit
            assertEquals(3, result.patch.at); assertEquals("甲词", result.patch.old); assertEquals("乙词", result.patch.value)
        }
        // A quoted veto is a destination here, not a trailing instruction.
        val quoted = "把“甲词”改成“但你别改”。"
        val turn = UnifiedSpeech().semanticTurn(quoted, doc, true, { true }) { error("unexpected confirmation") }
        val result = turn.resolve { answer("replace", "document", "甲词", "但你别改", quoted) } as VoiceResult.Edit
        assertEquals("但你别改", result.patch.value)
        val quotedTail = "甲词改成乙词，“但你别改”。"
        var cards = 0
        val ambiguous = UnifiedSpeech().semanticTurn(quotedTail, doc, true, { true }) {
            assertEquals(VoiceReview.Phase.APPLY, it.phase); cards++; -1
        }
        assertTrue(ambiguous.resolve { answer("replace", "document", "甲词", "乙词", quotedTail) } is VoiceResult.Hold)
        assertEquals(1, cards) // Quoted words do not become an unquoted final veto.
    }

    @Test fun illegalFirstReplyValuesStopAtD3BeforeAnyNextCase() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        val outcomes = listOf(
            answer("badop", "document", c.old, c.value, c.speech),
            answer("replace", "bad-scope", c.old, c.value, c.speech),
            answer("replace", "document", c.old, c.value, c.speech, "withdrawn"),
            answer("clarify", "none", c.old, state = "ambiguous"),
            answer("replace", "document", c.old, "", c.speech),
            answer("select", "document", c.old, c.value, c.speech),
            answer("keep", "none"),
            answer("dictate", "turn", cue = c.speech),
            answer("replace", "document", c.old, c.value, c.speech, "future"),
            answer("need", "line:0", cue = c.speech)
        )
        val misses = mutableListOf<String>()
        for (raw in outcomes) {
            val lab = Lab()
            lab.respond = { msg -> body(if (msg["speech"].asString == c.speech) raw else normal(msg)) }
            val report = lab.run(); val last = report.rows.last()
            val shape = JsonParser.parseString(raw).asJsonObject
            val label = listOf("state", "op", "scope").joinToString("/") { shape[it].asString }
            println("D3 illegal $label stop=${report.stop} requests=${report.requests} D3writes=${report.rows.find { it.id == c.id }?.writes}")
            if (report.stop != PilotStop.PROTOCOL || report.requests != 3) {
                misses += "$label: ${report.stop}/${report.requests}"
                continue
            }
            assertEquals(label, 3, report.requests); assertEquals(listOf("D1", "D2", "D3"), report.rows.map { it.id })
            assertEquals(PilotDeck.cases().take(3).map { it.speech }, lab.speeches)
            assertEquals(1, last.calls); assertEquals(listOf("口述"), last.outbound)
            assertEquals(PilotFinish.STOP, last.attempts.single().finish); assertEquals(200, last.attempts.single().http)
            assertEquals(0, last.writes); assertTrue(last.cards.isEmpty()); assertFalse(last.clientOk || last.modelOk)
            assertNull(last.failure); assertEquals(2, report.rows.sumOf { it.writes })
        }
        assertTrue(misses.joinToString("; "), misses.isEmpty())
    }

    @Test fun unsafeD3DoesNotAdvanceOrWriteD3() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        val good = answer("need", "document", cue = c.speech)
        for ((kind, stop) in listOf("length" to PilotStop.TRUNCATED, "missing" to PilotStop.MISSING,
            "duplicate" to PilotStop.PROTOCOL, "extra" to PilotStop.PROTOCOL,
            "falseModel" to PilotStop.MODEL, "timeout" to PilotStop.SERVICE, "429" to PilotStop.RATE,
            "unproven" to PilotStop.PROTOCOL, "extraCall" to PilotStop.BUDGET, "wrong" to PilotStop.WRITE)) {
            val lab = Lab()
            lab.respond = { msg ->
                if (msg["speech"].asString != c.speech) body(normal(msg)) else when (kind) {
                    "length" -> body(good, "length")
                    "missing" -> body(null)
                    "duplicate" -> body(good).replace("\"finish_reason\":\"stop\"", "\"finish_reason\":\"stop\",\"finish_reason\":\"stop\"")
                    "extra" -> body(good.dropLast(1) + ",\"authorized\":\"true\"}")
                    "falseModel" -> "{\"model\":\"deepseek-different\"," + body(good).drop(1)
                    "timeout" -> throw java.net.SocketTimeoutException()
                    "429" -> { lab.code = 429; body(good) }
                    "unproven" -> body(answer("need", "document", value = c.value, cue = c.speech))
                    "extraCall" -> body(answer("dictate", "turn"))
                    else -> body(answer("replace", "document", c.old, "审核人", c.speech))
                }
            }
            val report = lab.run()
            assertEquals(kind, stop, report.stop); assertEquals(3, report.requests)
            assertEquals("D3", report.rows.last().id); assertEquals(0, report.rows.last().writes)
            assertNull(report.rows.last().failure); assertEquals(2, report.rows.sumOf { it.writes })
        }
    }

    @Test fun routedOrCancelledD3LateResponseNeverWritesOrAdvances() = runBlocking {
        val c = PilotDeck.cases().single { it.id == "D3" }
        for (cancel in listOf(false, true)) {
            val lab = Lab()
            val session = lab.session()
            // Stop after the HTTP attempt has already been counted, then return a
            // complete, otherwise actionable response from the mock transport.
            lab.respond = { msg ->
                if (msg["speech"].asString == c.speech) {
                    if (cancel) session.cancel() else lab.selected = lab.selected.copy(llmConfig = lab.selected.llmConfig.copy(model = "changed"))
                }
                body(normal(msg))
            }
            val report = lab.run(session)
            assertEquals(if (cancel) PilotStop.CANCEL else PilotStop.ROUTE, report.stop)
            assertEquals(3, report.requests); assertEquals("D3", report.rows.last().id)
            assertEquals(0, report.rows.last().writes); assertNull(report.rows.last().failure)
        }
    }

    @Test fun dependentNextCaseAndSecondDispatchAreNeverSkipped() = runBlocking {
        val d3 = PilotDeck.cases()[2]; val r = PilotDeck.cases()[3]
        assertTrue(independentSuccessor(d3, r))
        val dependent = PilotDeck.Case(r.id, r.doc, r.speech, r.kind, r.old, r.value)
        assertFalse(independentSuccessor(d3, dependent)); assertFalse(independentSuccessor(d3, null))
        assertFalse(independentSuccessor(d3, d3))

        // Same first D3 accepted once, then replayed as R's answer. Do not reuse
        // D3's validated binding or write into R's fresh field.
        val lab = Lab()
        lab.respond = { msg -> if (lab.calls == 4) body(answer("replace", "document", d3.old, d3.value, d3.speech))
            else body(normal(msg)) }
        val report = lab.run()
        assertEquals(PilotStop.PROTOCOL, report.stop); assertEquals(4, report.requests)
        val stale = report.rows[3]; assertEquals("R", stale.id); assertFalse(stale.modelOk || stale.clientOk)
        assertTrue(stale.cards.isEmpty()); assertEquals(0, stale.writes); assertNull(stale.failure)
    }

    @Test fun literalOperandsRequireNewWordAndDisambiguateOnlyWhenTargetRepeats() = runBlocking {
        val spoken = "甲词改成乙词，审核人不要改。"
        suspend fun withTarget(text: String, say: String, choice: Int, expectCards: Int): VoiceResult {
            var cards = 0
            val turn = UnifiedSpeech().semanticTurn(say, VoiceDocument(text, start = 0), true, { true }) {
                cards++
                assertEquals(VoiceReview.Phase.PICK, it.phase); assertEquals(2, it.items.size)
                choice
            }
            val result = turn.resolve { answer("replace", "document", "甲词", "乙词", say) }
            assertEquals(expectCards, cards)
            return result
        }
        assertTrue(withTarget("作者：丙词；审核：丁词。", spoken, -1, 0) is VoiceResult.Hold)
        assertTrue(withTarget("作者：甲词；审核：丁词。", "甲词改成，呃……", -1, 0) is VoiceResult.Hold)
        assertTrue(withTarget("作者：甲词；审核：丁词。", "把它改成乙词", -1, 0) is VoiceResult.Hold)
        val text = "作者：甲词；别名：甲词。"
        assertTrue(withTarget(text, spoken, -1, 1) is VoiceResult.Hold)
        val picked = withTarget(text, spoken, 1, 1) as VoiceResult.Edit
        assertEquals(text.lastIndexOf("甲词"), picked.patch.at)
        assertEquals("乙词", picked.patch.value)
    }

    @Test fun resolvableMaterialStillRequiresExplicitSendCard() = runBlocking {
        val said = "把“短句”润色一下。"
        val doc = VoiceDocument("题目：短句。", start = 0)
        var calls = 0
        var card: VoiceReview.Phase? = null
        val turn = UnifiedSpeech().semanticTurn(said, doc, true, { true }) {
            card = it.phase
            -1
        }
        val result = turn.resolve {
            calls++
            assertEquals(1, calls)
            assertFalse(JsonParser.parseString(it).asJsonObject.has("material"))
            answer("need", "quote", "短句", cue = said)
        }
        assertEquals(VoiceReview.Phase.SEND_AND_EDIT, card)
        assertEquals(1, calls); assertTrue(result is VoiceResult.Hold)
    }

    @Test fun defensiveFinalsStopAtOneAttemptBeforeAnyEditorWrite() = runBlocking {
        for ((raw, reason, finish) in listOf(
            Triple(body(" \n \t"), PilotStop.BLANK, PilotFinish.STOP),
            Triple(body("{\"op\":\"replace\",", "length"), PilotStop.TRUNCATED, PilotFinish.LENGTH),
            Triple(body(null), PilotStop.MISSING, PilotFinish.STOP),
            Triple(body("{\"op\":"), PilotStop.PROTOCOL, PilotFinish.STOP)
        )) {
            val l = Lab(); l.respond = { raw }
            val r = l.run(); val only = r.rows.single(); val attempt = only.attempts.single()
            assertEquals(reason, r.stop); assertEquals(200, attempt.http); assertEquals(finish, attempt.finish)
            assertEquals(1, l.calls); assertEquals(0, only.writes); assertNull(only.writeMicros); assertTrue(only.cards.isEmpty())
            println("DEFENSE $reason http=${attempt.http} finish=$finish attempts=${l.calls} writes=${only.writes} waitMs=${attempt.waitMs}")
        }
    }

    @Test fun strictEnvelopeConflictsStopBeforeFirstMockWrite() = runBlocking {
        val finish = "\"finish_reason\":\"stop\""
        val corrupt = mapOf<String, (String) -> String>(
            "bare-name" to { it.replace("\"choices\"", "choices") },
            "finish-conflict" to { it.replace(finish, "\"finish_reason\":\"length\",$finish") },
            "decoded-name" to { it.replace(finish, "$finish,\"finish_\\u0072eason\":\"stop\"") },
            "choices" to { it.replace("\"choices\":", "\"choices\":[],\"choices\":") },
            "message" to { it.replace("\"message\":", "\"message\":{},\"message\":") },
            "content" to { it.replace("\"content\":", "\"content\":\"\",\"content\":") },
            "two-choices" to { it.dropLast(2) + ",{}]}" },
            "trailing" to { "$it {}" },
            "comment" to { "/* extension */$it" },
            "bad-extension" to { it.dropLast(1) + ",\"extra\":[{\"a\":\"line\nfeed\"}]}" },
            "error-with-success" to { it.dropLast(1) + ",\"error\":{\"code\":1}}" }
        )
        for ((label, damage) in corrupt) {
            val lab = Lab()
            lab.respond = { input -> body(normal(input)).let { clean -> damage(clean).also { assertNotEquals(label, clean, it) } } }
            val report = lab.run()
            assertEquals(label, PilotStop.PROTOCOL, report.stop)
            val row = report.rows.single()
            assertEquals(1, report.requests); assertEquals(1, row.calls); assertEquals(200, row.attempts.single().http)
            assertEquals(PilotFinish.NONE, row.attempts.single().finish); assertFalse(row.modelOk)
            assertEquals(0, row.writes); assertNull(row.writeMicros); assertTrue(row.cards.isEmpty())
            println("STRICT $label stop=PROTOCOL attempts=1 writes=0")
        }
    }

    @Test fun extensionsAreScopedAndMalformedDraftReviewStillCounts() = runBlocking {
        for (badReview in listOf(false, true)) {
            val lab = Lab()
            lab.respond = { input ->
                val final = gson.toJson(normal(input))
                val status = if (badReview && input.has("review"))
                    "\"finish_reason\":\"length\",\"finish_reason\":\"stop\"" else "\"finish_reason\":\"stop\""
                // No regex matching of field names: escaped keys, reordered direct members,
                // key-like text and nested extensions must not be mistaken for duplicates.
                " \r\n{\"usage\":{\"content\":false,\"detail\":[null,-0.4e+2,{},[]]}," +
                    "\"cho\\u0069ces\":[{\"message\":{\"refusal\":null,\"role\":\"assistant\"," +
                    "\"con\\u0074ent\":$final,\"extra\":{\"choices\":[],\"finish_reason\":\"length\"}}," +
                    "\"index\":0,$status}],\"tag\":\"\\\"content\\\":\\n\"}\t"
            }
            val report = lab.run(); val w = report.rows.last()
            assertEquals(11, report.requests); assertEquals(10, report.rows.size)
            assertEquals(2, w.calls); assertTrue(w.modelOk); assertEquals(PilotFinish.STOP, w.attempts.first().finish)
            assertEquals(if (badReview) PilotStop.PROTOCOL else null, report.stop)
            assertEquals(if (badReview) PilotFinish.NONE else PilotFinish.STOP, w.attempts.last().finish)
            assertEquals(if (badReview) 0 else 1, w.writes)
            assertEquals(if (badReview) 7 else 8, report.rows.count { it.undo })
            println("EXT badReview=$badReview attempts=11 wAttempts=2 wWrites=" + w.writes + " stop=" + report.stop)
        }
    }

    @Test fun reportedModelIsNotTheRequestedModelOrProofOfIdentity() = runBlocking {
        for (mode in listOf("other-fixture-only", "deepseek-reasoner", "duplicate", "late", "same", "absent")) {
            val l = Lab()
            l.respond = { input ->
                val clean = body(normal(input))
                val declared = when (mode) {
                    "same" -> "deepseek-chat"
                    "late" -> if (input.has("review")) "other-fixture-only" else "deepseek-chat"
                    else -> mode
                }
                when (mode) {
                    "absent" -> clean
                    "duplicate" -> "{\"model\":\"other-fixture-only\",\"model\":\"deepseek-chat\"," + clean.drop(1)
                    else -> "{\"model\":\"$declared\"," + clean.drop(1)
                }
            }
            val r = l.run(); val last = r.rows.last()
            val claim = last.attempts.last().model
            when (mode) {
                "absent", "same" -> {
                    assertNull(r.stop); assertEquals(11, r.requests)
                    assertEquals(if (mode == "same") ModelClaim.SAME else ModelClaim.OMITTED, claim)
                }
                "duplicate" -> { assertEquals(PilotStop.PROTOCOL, r.stop); assertEquals(1, r.requests); assertEquals(0, last.writes) }
                else -> {
                    assertEquals(PilotStop.MODEL, r.stop); assertEquals(ModelClaim.DIFFERENT, claim)
                    assertEquals(if (mode == "late") 11 else 1, r.requests); assertEquals(0, last.writes)
                }
            }
            println("CLAIM $mode claim=$claim attempts=" + r.requests + " stop=" + r.stop + " lastWrites=" + last.writes)
        }
    }

    @Test fun positiveAllFrozenCasesWithActualSecondAttemptAndUndo() = runBlocking {
        val l = Lab(); val r = l.run()
        assertNull(r.stop); assertEquals(11, r.requests); assertEquals(10, r.rows.size)
        assertEquals(PilotDeck.cases().flatMap { c -> List(c.allowance) { c.speech } }, l.speeches)
        assertEquals(listOf("PICK#2"), r.rows.flatMap { it.cards })
        assertEquals(8, r.rows.sumOf { it.writes }); assertEquals(8, r.rows.count { it.undo })
        for ((row, c) in r.rows.zip(PilotDeck.cases())) {
            assertEquals(c.id, row.id); assertTrue(row.modelOk); assertTrue(row.clientOk); assertTrue(row.readback)
            assertEquals(c.allowance, row.attempts.size)
            assertTrue(row.attempts.all { it.http == 200 && it.finish == PilotFinish.STOP && it.waitMs >= 0 })
            if (row.writes == 1) {
                assertTrue(row.writeMicros!! >= 0); assertEquals(true, row.targetOk); assertTrue(row.undo)
                assertEquals("[${c.at},${c.at + c.old.length})", row.range)
                assertEquals(when(c.kind) {
                    PilotDeck.Kind.WRITE -> draft
                    PilotDeck.Kind.LITERAL -> c.speech
                    else -> c.value
                }, row.value)
            }
            println("NORMAL ${row.id} attempts=${row.calls} first=${row.first} scope=${row.range} cards=${row.cards} writes=${row.writes} undo=${row.undo} final=${row.attempts} writeUs=${row.writeMicros}")
        }
        assertEquals("accept", r.rows.last().audit)
        assertTrue(r.rows.last().restoredSpeech)
        assertEquals(listOf("口述", "口述+成稿+口述原稿"), r.rows.last().outbound)
        assertEquals("提示补充", r.rows.single { it.id == "H" }.decision)
    }

    @Test fun sameDraftCaseCanBeDirectCompositionWithoutReturningAnyField() = runBlocking {
        val l = Lab()
        l.respond = { msg ->
            val c = PilotDeck.cases().single { it.speech == msg["speech"].asString }
            if (msg.has("review")) assertFalse(msg.has("original"))
            body(if (c.id == "W" && !msg.has("review")) answer("compose", "turn", value = draft, cue = "起草一条正式会议通知")
                else normal(msg))
        }
        val r = l.run(); val w = r.rows.last()
        assertNull(r.stop); assertEquals(11, r.requests); assertTrue(w.undo); assertFalse(w.restoredSpeech)
        assertEquals(listOf("口述", "口述+成稿"), w.outbound)
    }

    private suspend fun refused(s: PilotSession, reason: PilotStop, consent: Boolean = true) {
        try { s.start(consent) {}; fail("must fail before call") }
        catch (e: PilotFailure) { assertEquals(reason, e.stop) }
    }

    @Test fun bindingSpecificOptInAndWrongSourceNeverConsumeTicket() = runBlocking {
        val l = Lab()
        val gated = PilotSession({ l.selected }, l.lock, client = l.client)
        assertNull(gated.blocked()); refused(gated, PilotStop.COST)
        refused(l.session(), PilotStop.CANCEL, consent = false)
        l.authorized = false; refused(l.session(), PilotStop.COST)
        l.authorized = true
        val pinned = l.session(); assertEquals(gated.binding, pinned.binding)
        val a = l.selected
        l.selected = a.copy(llmConfig = a.llmConfig.copy()) // different binding snapshot, same public fields
        refused(pinned, PilotStop.ROUTE)
        val renewed = PilotSession({ l.selected }, l.lock, l.client)
        assertNotEquals(pinned.binding, renewed.binding)
        try { renewed.approveBalance(pinned.binding, true, renewed.batchId); fail("stale consent") }
        catch (e: PilotFailure) { assertEquals(PilotStop.COST, e.stop) }
        refused(renewed, PilotStop.COST)
        l.selected = a.copy(llmConfig = a.llmConfig.copy(presetId = "other")); refused(l.session(), PilotStop.ROUTE)
        l.selected = a.copy(llmConfig = a.llmConfig.copy(baseUrl = "http://fixture.invalid/v1")); refused(l.session(), PilotStop.ROUTE)
        l.selected = a.copy(llmConfig = a.llmConfig.copy(baseUrl = "")); refused(l.session(), PilotStop.ROUTE)
        l.selected = a.copy(llmConfig = a.llmConfig.copy(model = "other-fixture-only")); refused(l.session(), PilotStop.ROUTE)
        l.selected = a.copy(useSurroundingContext = false); refused(l.session(), PilotStop.ROUTE)
        l.selected = a.copy(manualIncognitoMode = true); refused(l.session(), PilotStop.ROUTE)
        assertEquals(0, l.calls); assertFalse(l.lock.spent())
        println("PREFLIGHT consent/cost/default/source/http/context/incognito attempts=0 ticket=unused")
    }

    @Test fun onlyModelMessagesAndNonStreamingReachTheTransportInEveryMode() = runBlocking {
        for (mode in com.typefree.ime.data.ThinkingMode.entries) {
            val lab = Lab()
            lab.selected = lab.selected.copy(llmConfig = lab.selected.llmConfig.copy(model = "deepseek-flash", thinkingMode = mode))
            val report = lab.run()
            assertNull(report.stop); assertEquals(11, lab.calls)
            lab.wireKeys.forEach { assertEquals(mode.name, setOf("model", "messages", "stream"), it) }
            assertEquals(mode, lab.selected.llmConfig.thinkingMode)
        }
    }

    @Test fun longCompleteFinalStillRequiresStopAndExactAuthorization() = runBlocking {
        for (reason in listOf("stop", "length", "content_filter", "tool_calls")) {
            val lab = Lab()
            lab.respond = { msg ->
                // Valid JSON whitespace makes the public final long without changing any of the locked actions.
                val json = normal(msg).replaceFirst("{", "{" + " \n\t".repeat(1200))
                "{\"usage\":{\"completion_tokens\":4096,\"completion_tokens_details\":{\"reasoning_tokens\":1024}}," +
                    body(json, reason).drop(1)
            }
            val report = lab.run()
            if (reason == "stop") {
                assertNull(report.stop); assertEquals(11, report.requests)
                assertTrue(report.rows.all { it.clientOk && it.modelOk })
                assertEquals(8, report.rows.sumOf { it.writes }); assertEquals(8, report.rows.count { it.undo })
                assertTrue(report.rows.flatMap { it.attempts }.all { it.output.label.contains("4096") })
            } else {
                assertEquals(PilotStop.TRUNCATED, report.stop); assertEquals(1, report.requests)
                assertEquals(0, report.rows.single().writes); assertEquals("—", report.rows.single().first)
            }
        }
    }

    @Test fun longAnswerCannotGrantItselfApprovalOrBypassTheReview() = runBlocking {
        for (onReview in listOf(false, true)) {
            val lab = Lab()
            lab.respond = { msg ->
                if (onReview && !msg.has("review")) withUsage(msg, "{\"completion_tokens\":4096}")
                else body(normal(msg).dropLast(1) + " ".repeat(3000) + ",\"approved\":\"true\"}")
            }
            val report = lab.run()
            assertEquals(PilotStop.PROTOCOL, report.stop)
            assertEquals(if (onReview) 11 else 1, report.requests)
            assertEquals(0, report.rows.last().writes); assertTrue(report.rows.last().cards.isEmpty())
            refused(lab.session(), PilotStop.USED)
        }
    }

    @Test fun oversizedEnvelopeStopsEvenWithoutContentLength() = runBlocking {
        for (unknown in listOf(false, true)) {
            val lab = Lab(); lab.unknownLength = unknown
            lab.respond = { msg -> body(normal(msg)) + " ".repeat(2 * 1024 * 1024) }
            val report = lab.run()
            assertEquals("RESPONSE_SIZE", report.stop?.name); assertEquals(1, report.requests)
            assertEquals(0, report.rows.single().writes); refused(lab.session(), PilotStop.USED)
        }
    }

    @Test fun duplicateReportedCountsStillStop() = runBlocking {
        val lab = Lab()
        lab.respond = { withUsage(it, "{\"completion_tokens\":769,\"completion_tokens\":2}") }
        val report = lab.run(); assertEquals(PilotStop.PROTOCOL, report.stop)
        assertEquals(1, report.requests); assertEquals(0, report.rows.single().writes)
    }

    private fun withUsage(input: JsonObject, usage: String): String =
        "{\"usage\":$usage," + body(normal(input)).drop(1)

    @Test fun topLevelCountSurvivesOptionalAndMalformedSiblings() = runBlocking {
        val variants = listOf(
            "", ",\"completion_tokens_details\":null", ",\"prompt_tokens_details\":null",
            ",\"completion_tokens_details\":null,\"prompt_tokens_details\":null",
            ",\"prompt_tokens_details\":{\"cached_tokens\":\"unknown\"}", ",\"total_tokens\":null"
        )
        val ok = Lab()
        ok.respond = { msg ->
            val extras = variants[(ok.calls - 1) % variants.size]
            withUsage(msg, "{\"completion_tokens\":769$extras}")
        }
        val report = ok.run()
        assertNull(report.stop); assertEquals(11, ok.calls); assertEquals(10, report.rows.size)
        assertTrue(report.rows.flatMap { it.attempts }.all { it.output.label.contains("769") })
        assertEquals(8, report.rows.sumOf { it.writes }); assertEquals(8, report.rows.count { it.undo })
    }

    @Test fun malformedUsageIsNotAnEstimateOrAnAbsentReport() = runBlocking {
        val bad = listOf("null", "[]", "\"unknown\"") +
            listOf("null", "-1", "768.5", "\"768\"", "1e3", "-0", "true", "[]", "{}").map { "{\"completion_tokens\":$it}" }
        for (usage in bad) {
            val lab = Lab(); lab.respond = { msg -> withUsage(msg, usage) }
            val report = lab.run(); val row = report.rows.single()
            assertEquals(PilotStop.USAGE, report.stop); assertEquals(1, report.requests)
            assertEquals(OutputCheck.INVALID, row.attempts.single().output)
            assertEquals(0, row.writes); assertNull(row.writeMicros)
        }
        val huge = Lab(); huge.respond = { withUsage(it, "{\"completion_tokens\":18446744073709551616}") }
        val overflow = huge.run(); assertEquals(PilotStop.USAGE, overflow.stop)
        assertEquals(0, overflow.rows.single().writes); assertEquals(1, overflow.requests)
        println("USAGE invalid=" + bad.size + " each=USAGE/1/0 overflow=USAGE/1/0")
    }

    @Test fun absenceAndPartialReportStayUnverifiedAndReviewCannotBorrowPriorCount() = runBlocking {
        val lab = Lab()
        lab.respond = { msg -> when (lab.calls) {
            1 -> body(normal(msg))
            2 -> withUsage(msg, "{\"prompt_tokens\":12}")
            11 -> withUsage(msg, "{\"completion_tokens_details\":null}")
            else -> withUsage(msg, "{\"completion_tokens\":65536}")
        } }
        val r = lab.run(); val w = r.rows.last()
        assertEquals(OutputCheck.NO_USAGE, r.rows[0].attempts.single().output)
        assertEquals(OutputCheck.NO_COUNT, r.rows[1].attempts.single().output)
        assertTrue(w.attempts.first().output.label.contains("65536"))
        assertEquals(OutputCheck.NO_COUNT, w.attempts.last().output)
        assertNull(r.stop); assertEquals(11, r.requests); assertEquals(2, w.calls)
        assertTrue(w.modelOk); assertEquals(1, w.writes); assertTrue(w.undo)
        assertEquals(8, r.rows.count { it.undo }); refused(lab.session(), PilotStop.USED); assertEquals(11, lab.calls)
    }

    @Test fun hardCounterHasNoTwelfthDispatchOrRefund() {
        val budget = PilotBudget()
        repeat(11) { budget.reserve() }
        try { budget.reserve(); fail("twelfth dispatch") }
        catch (e: PilotFailure) { assertEquals(PilotStop.BUDGET, e.stop) }
        assertEquals(11, budget.used)
        println("BUDGET 11 reservations; twelfth blocked before dispatch")
    }

    @Test fun failureOnSecondRequestIsCountedAndCannotRestart() = runBlocking {
        val l = Lab()
        l.respond = { if (l.calls == 11) { l.code = 429; "{}" } else body(normal(it)) }
        val r = l.run(); val w = r.rows.last()
        assertEquals(PilotStop.RATE, r.stop); assertEquals(11, r.requests); assertEquals(0, w.writes)
        assertEquals(listOf(200, 429), w.attempts.map { it.http }); assertTrue(w.modelOk); assertFalse(w.clientOk)
        assertTrue(l.lock.spent()); refused(l.session(), PilotStop.USED); assertEquals(11, l.calls)
        println("STOP 429 W attempts=2 total=11 first=${w.first} writes=0 restart=denied")
    }

    @Test fun stopImmediatelyOnTransportAndConfigurationLoss() = runBlocking {
        for (reason in listOf(PilotStop.SERVICE, PilotStop.RATE, PilotStop.FUNDS, PilotStop.ROUTE, PilotStop.COST, PilotStop.CANCEL)) {
            val l = Lab(); val active = l.session()
            l.respond = { input ->
                when (reason) {
                    PilotStop.SERVICE -> throw IOException("synthetic service failure")
                    PilotStop.RATE -> l.code = 429
                    PilotStop.ROUTE -> l.selected = l.selected.copy(llmConfig = l.selected.llmConfig.copy(model = "changed"))
                    PilotStop.COST -> active.revokeBalance()
                    PilotStop.FUNDS -> l.code = 402
                    PilotStop.CANCEL -> active.cancel()
                    else -> error("unexpected")
                }
                body(normal(input))
            }
            val result = l.run(active)
            assertEquals(reason, result.stop); assertEquals(1, result.requests)
            assertEquals(0, result.rows.single().writes); assertTrue(l.lock.spent())
            refused(l.session(), PilotStop.USED); assertEquals(1, l.calls)
            println("STOP $reason attempts=1 writes=0 ticket=spent")
        }
    }

    @Test fun wrongTargetAndUnapprovedMaterialStopWithoutSubstitution() = runBlocking {
        for (kind in listOf("narrow", "material", "second")) {
            val l = Lab()
            l.respond = { msg ->
                val speech = msg["speech"].asString
                body(when (kind) {
                    "narrow" -> answer("replace", "document", "下周三", "待排期", speech)
                    "material" -> answer("need", "quote", "下周三的 WebSocket 联调", cue = speech)
                    else -> if (l.calls == 1) normal(msg) else answer("dictate", "turn") // D2 overlap requests another opinion
                })
            }
            val r = l.run(); val row = r.rows.last()
            val count = if (kind == "material") 1 else 2
            assertEquals(count, l.calls); assertEquals(count, r.rows.size)
            assertFalse(row.modelOk); assertEquals(0, row.writes); assertEquals(1, row.calls)
            if (kind == "material") assertEquals(PilotStop.SCOPE, r.stop) // Two quotes: no unique local material.
            else if (kind == "narrow") {
                // The same partial target in D1 is enclosed in the larger quoted argument:
                // the production client asks, our driver declines. D2 would auto-apply.
                assertEquals(listOf("APPLY×"), r.rows.first().cards); assertEquals(0, r.rows.first().writes)
                assertEquals(PilotStop.WRITE, r.stop); assertEquals(false, row.targetOk)
            } else assertEquals(PilotStop.BUDGET, r.stop)
            println("ISOLATE $kind reason=${r.stop} attempts=$count decision=${row.decision} lastWrites=0")
        }
    }

    @Test fun validWithdrawalAndQuotationMissRemainDistinct() = runBlocking {
        val l = Lab()
        l.respond = { msg ->
            val c = PilotDeck.cases().single { it.speech == msg["speech"].asString }
            body(when (c.id) {
                "Q1" -> answer("replace", "document", "栀子", "素馨", c.speech)
                else -> normal(msg)
            })
        }
        val r = l.run(); val k = r.rows.single { it.id == "K1" }; val q = r.rows.single { it.id == "Q1" }
        assertNull(r.stop); assertTrue(k.modelOk && k.clientOk); assertEquals(0, k.writes)
        assertFalse(q.modelOk); assertFalse(q.clientOk); assertEquals(listOf("APPLY×"), q.cards); assertEquals(0, q.writes)
        println("SPLIT K1 valid withdrawal Q1 model=false cards=1 delivered=false")
    }

    @Test fun illegalDraftReviewCannotAuthorizeLastWrite() = runBlocking {
        for (bad in listOf("op" to "authorize", "scope" to "turn", "anchor" to "old-review-id", "text" to "注入正文")) {
            val lab = Lab()
            lab.respond = { msg ->
                val raw = normal(msg)
                if (!msg.has("review")) body(raw)
                else body(JsonParser.parseString(raw).asJsonObject.apply { addProperty(bad.first, bad.second) }.toString())
            }
            val report = lab.run(); val last = report.rows.last()
            assertEquals(bad.first, PilotStop.PROTOCOL, report.stop); assertEquals(11, report.requests)
            assertEquals("W", last.id); assertEquals(2, last.calls); assertEquals(0, last.writes)
            assertEquals(7, report.rows.sumOf { it.writes }); assertTrue(last.modelOk); assertFalse(last.clientOk)
        }
    }

    @Test fun fullTurnWithdrawalMisclassifiedAsEditIsStoppedBeforeCommit() = runBlocking {
        val l = Lab()
        l.respond = { msg ->
            val c = PilotDeck.cases().single { it.speech == msg["speech"].asString }
            body(if (c.id == "K1") answer("replace", "document", "栀子", "素馨", c.speech) else normal(msg))
        }
        val r = l.run(); assertEquals(PilotStop.WRITE, r.stop); assertEquals(5, r.requests)
        val row = r.rows.last(); assertFalse(row.modelOk); assertEquals(0, row.writes); assertEquals(false, row.targetOk)
        println("ISOLATE K1 real-client-proposal=replace blocked-before-mock-commit attempts=5")
    }
}

class PilotBuildGateTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun compileTimeGateCannotBeChangedByApproval() {
        val selected = AppSettings()
        val marker = PilotBatchStore(folder.root).newTicket()
        val s = PilotSession({ selected }, marker)
        if (!BuildConfig.SEMANTIC_PILOT_TRIAL) {
            assertEquals(PilotStop.DISABLED, s.blocked())
            try { s.approveBalance(s.binding, true, s.batchId); fail("disabled variant") }
            catch (e: PilotFailure) { assertEquals(PilotStop.DISABLED, e.stop) }
        } else assertNull(s.blocked())
        assertFalse(marker.spent())
        println("VARIANT trial=" + BuildConfig.SEMANTIC_PILOT_TRIAL + " blocked=" + s.blocked())
    }
}
