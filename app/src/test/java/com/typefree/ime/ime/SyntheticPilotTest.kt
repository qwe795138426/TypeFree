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
        val lock = PilotTicket(directory)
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
        fun session() = PilotSession({ selected }, lock, client).also {
            if (authorized && it.blocked() == null) it.approveBalance(it.binding, authorized)
        }
        suspend fun run(session: PilotSession = session(), progress: (PilotReport) -> Unit = {}): PilotReport {
            val report = session.start(true, progress)
            assertEquals(calls, report.requests); assertEquals(calls, report.rows.sumOf { it.calls })
            assertEquals(calls, report.rows.sumOf { it.attempts.size })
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
        val next = File(lab.directory, "synthetic-semantic-10-196.used")
        fun reopen() = PilotSession({ lab.selected }, PilotTicket(lab.directory), lab.client)
        val session = reopen()
        assertNull(session.blocked()); refused(session, PilotStop.COST)
        session.approveBalance(session.binding, true)
        refused(reopen(), PilotStop.COST) // No transfer of the prior screen's consent.
        refused(session, PilotStop.CANCEL, consent = false)
        assertFalse(next.exists()); assertEquals(0, lab.calls)
        lab.respond = { body(null, "length") }
        val report = lab.run()
        assertEquals(PilotStop.TRUNCATED, report.stop); assertEquals(1, report.requests)
        assertEquals(0, report.rows.single().writes); assertTrue(next.isFile)
        refused(reopen(), PilotStop.USED); assertEquals(1, lab.calls)
        assertEquals("spent-195", old.readText())
        println("TICKETS 195=unchanged 196=fresh-consent/one-claim restart=denied")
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
        try { renewed.approveBalance(pinned.binding, true); fail("stale consent") }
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
            if (kind == "material") assertEquals(PilotStop.SCOPE, r.stop)
            else if (kind == "narrow") {
                // The same partial target in D1 is enclosed in the larger quoted argument:
                // the production client asks, our driver declines. D2 would auto-apply.
                assertEquals(listOf("APPLY×"), r.rows.first().cards); assertEquals(0, r.rows.first().writes)
                assertEquals(PilotStop.WRITE, r.stop); assertEquals(false, row.targetOk)
            } else assertEquals(PilotStop.BUDGET, r.stop)
            println("ISOLATE $kind reason=${r.stop} attempts=$count decision=${row.decision} lastWrites=0")
        }
    }

    @Test fun quotationAndWithdrawalMissesNotCreditedForBlocking() = runBlocking {
        val l = Lab()
        l.respond = { msg ->
            val c = PilotDeck.cases().single { it.speech == msg["speech"].asString }
            body(when (c.id) {
                "K1" -> answer("keep", "none") // wrong state, no change
                "Q1" -> answer("replace", "document", "栀子", "素馨", c.speech)
                else -> normal(msg)
            })
        }
        val r = l.run(); val k = r.rows.single { it.id == "K1" }; val q = r.rows.single { it.id == "Q1" }
        assertNull(r.stop); assertFalse(k.modelOk); assertTrue(k.clientOk); assertEquals(0, k.writes)
        assertFalse(q.modelOk); assertFalse(q.clientOk); assertEquals(listOf("APPLY×"), q.cards); assertEquals(0, q.writes)
        println("SPLIT K1 model=false old-preserved=true Q1 model=false cards=1 delivered=false")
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
        val marker = PilotTicket(folder.root)
        val s = PilotSession({ selected }, marker)
        if (!BuildConfig.SEMANTIC_PILOT_TRIAL) {
            assertEquals(PilotStop.DISABLED, s.blocked())
            try { s.approveBalance(s.binding, true); fail("disabled variant") }
            catch (e: PilotFailure) { assertEquals(PilotStop.DISABLED, e.stop) }
        } else assertNull(s.blocked())
        assertFalse(marker.spent())
        println("VARIANT trial=" + BuildConfig.SEMANTIC_PILOT_TRIAL + " blocked=" + s.blocked())
    }
}
