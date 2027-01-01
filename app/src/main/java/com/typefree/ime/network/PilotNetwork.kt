package com.typefree.ime.network

import com.google.gson.JsonParser
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.UnifiedProviderCatalog
import com.typefree.ime.data.PipelineMode
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.ime.ModelClaim
import com.typefree.ime.ime.OutputCheck
import com.typefree.ime.ime.PilotDeck
import com.typefree.ime.ime.PilotFailure
import com.typefree.ime.ime.PilotFinish
import com.typefree.ime.ime.PilotPort
import com.typefree.ime.ime.PilotReport
import com.typefree.ime.ime.PilotStop
import com.typefree.ime.ime.SemanticTurn
import com.typefree.ime.ime.SyntheticPilot
import com.typefree.ime.ime.guardPilot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import com.typefree.ime.BuildConfig
import java.lang.ref.WeakReference
import java.util.UUID
import okio.Buffer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** No account identifier exists in the app schema. Use a process-local, opaque
 * revision for the exact immutable settings (including the account slot), never
 * a key-derived hash. Reopening the same revision does not restore consent. */
private object BindingRevision {
    private var snapshot = WeakReference<AppSettings>(null)
    private var label = ""
    @Synchronized fun of(settings: AppSettings): String {
        if (snapshot.get() !== settings) {
            snapshot = WeakReference(settings)
            label = UUID.randomUUID().toString().take(12)
        }
        return label
    }
}

/** Counts dispatch attempts, not just successful HTTP responses. Never refund a slot. */
internal class PilotBudget {
    private val count = AtomicInteger()
    val used get() = count.get()
    fun reserve() {
        val n = count.get()
        guardPilot(n < PilotDeck.LIMIT && count.compareAndSet(n, n + 1), PilotStop.BUDGET)
    }
}

internal class PilotTicket(directory: File) {
    // One explicitly named experiment, not a fresh allowance on every app upgrade.
    // The previous 195 ticket is never opened, migrated or reset.
    private val marker = File(directory, "synthetic-semantic-10-196.used")
    fun spent() = marker.exists()
    fun consume() {
        val created = try { marker.createNewFile() } catch (_: Exception) { throw PilotFailure(PilotStop.STORE) }
        guardPilot(created, PilotStop.USED)
    }
}

internal class PilotSession(
    private val current: () -> AppSettings,
    private val ticket: PilotTicket,
    client: OkHttpClient = AiPipelineEngine.defaultHttpClient()
) {
    private val selected = current() // identity only; never serialize, display or copy the settings
    val binding = BindingRevision.of(selected)
    private val approved = AtomicReference<String?>()
    private val port = PilotNetwork(selected, current, { approved.get() == binding }, client)
    private val pilot = SyntheticPilot(port)
    val model get() = port.model
    val origin get() = port.origin
    fun approveBalance(displayedBinding: String, prepaidOnly: Boolean) {
        approved.set(null)
        port.checkSelection()
        guardPilot(prepaidOnly && binding == displayedBinding, PilotStop.COST)
        approved.set(binding)
    }
    fun revokeBalance() { approved.set(null) }
    fun blocked(): PilotStop? = try {
        if (ticket.spent()) PilotStop.USED else { port.checkSelection(); null }
    } catch (e: PilotFailure) { e.stop } catch (_: Exception) { PilotStop.STORE }

    suspend fun start(consent: Boolean, progress: (PilotReport) -> Unit): PilotReport {
        if (!consent) { revokeBalance(); throw PilotFailure(PilotStop.CANCEL) }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        blocked()?.let { throw PilotFailure(it) }
        port.verifyRoute()
        ticket.consume() // atomic, permanent even after cancellation/failure/process death
        return try { pilot.run(progress) } finally { revokeBalance() }
    }
    fun cancel() { pilot.cancel(); revokeBalance() }
}

private const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024

/** A fresh isolated engine uses the normal app resolver and semanticFinal. Never touch the
 * shared IME client's dispatcher. The application interceptor counts attempts before I/O;
 * the exchange interceptor denies follow-ups even within the same logical OkHttp Call. */
private class PilotNetwork(
    private val pinned: AppSettings,
    private val current: () -> AppSettings,
    private val approved: () -> Boolean,
    client: OkHttpClient
) : PilotPort {
    private val budget = PilotBudget()
    override val sent get() = budget.used
    private val stopped = AtomicBoolean()
    private val inFlight = AtomicReference<Call?>()
    private val next = AtomicReference<String?>()
    private val exchangeAllowed = AtomicBoolean()
    @Volatile override var lastHttp = 0
        private set
    @Volatile override var output: OutputCheck = OutputCheck.UNKNOWN
        private set
    @Volatile override var claim = ModelClaim.UNKNOWN
        private set
    @Volatile override var finish = PilotFinish.NONE
        private set
    private val engine = AiPipelineEngine(client.newBuilder().apply {
        interceptors().add(0, Interceptor { chain -> attempt(chain) })
        addNetworkInterceptor { chain ->
            checkActive()
            guardPilot(chain.call() === inFlight.get() && exchangeAllowed.compareAndSet(true, false), PilotStop.BUDGET)
            // Never hand an automatic 408/421/503 follow-up to OkHttp, even for an
            // idempotent connection failure. Any non-success ends the batch here.
            val response = chain.proceed(chain.request())
            lastHttp = response.code
            if (response.code != 200) {
                response.close()
                throw PilotFailure(httpStop(lastHttp))
            }
            response
        }
        retryOnConnectionFailure(false); followRedirects(false); followSslRedirects(false)
    }.build())
    private val endpoint = EndpointResolver.resolveChatEndpoint(pinned.llmConfig.baseUrl).toHttpUrlOrNull()
    // Viewing the page does not invoke the credential resolver. A preset label is not
    // proof of the target. Do not rewrite a custom base URL, or display private paths.
    val origin = if (endpoint?.host == "api.deepseek.com") "api.deepseek.com" else "当前自定义 HTTPS 线路"
    val model = pinned.llmConfig.run {
        model.takeIf { enabled && presetId == UnifiedProviderCatalog.ID_DEEPSEEK &&
            baseUrl.isNotBlank() && UnifiedProviderCatalog.inferLlmProviderId(this) == UnifiedProviderCatalog.ID_DEEPSEEK &&
            it.matches(Regex("deepseek-[a-zA-Z0-9._-]{1,72}", RegexOption.IGNORE_CASE)) }
    }

    fun verifyRoute() {
        checkActive()
        guardPilot(engine.matchesPilotRoute(pinned), PilotStop.ROUTE)
    }

    fun checkSelection() {
        guardPilot(BuildConfig.SEMANTIC_PILOT_TRIAL, PilotStop.DISABLED)
        guardPilot(!stopped.get(), PilotStop.CANCEL)
        guardPilot(pinned === current() && model != null && !pinned.manualIncognitoMode && pinned.useSurroundingContext &&
            pinned.offlineConfig.mode == OfflineMode.OFF && pinned.pipelineMode == PipelineMode.DUAL_STAGE &&
            endpoint != null && endpoint.isHttps &&
            endpoint.username.isEmpty() && endpoint.password.isEmpty() && endpoint.query == null && endpoint.fragment == null &&
            endpoint.encodedPath.endsWith("/chat/completions"), PilotStop.ROUTE)
    }

    override fun checkActive() {
        checkSelection()
        guardPilot(approved(), PilotStop.COST)
    }

    private fun attempt(chain: Interceptor.Chain): Response {
        checkActive()
        val expected = next.getAndSet(null) ?: throw PilotFailure(PilotStop.BUDGET)
        val request = chain.request()
        guardPilot(request.method == "POST" && request.url == endpoint, PilotStop.ROUTE)
        // Check the generated public JSON body, never inspect or copy HTTP headers.
        val buffer = Buffer()
        request.body?.writeTo(buffer) ?: throw PilotFailure(PilotStop.OUTBOUND)
        val payload = JsonParser.parseString(buffer.readUtf8()).asJsonObject
        val messages = payload.getAsJsonArray("messages")
        guardPilot(payload["model"].asString == model && !payload["stream"].asBoolean &&
            payload.keySet().all { it in setOf("model", "stream", "temperature", "thinking", "reasoning_effort", "messages") } &&
            messages.size() == 2 && messages.all { it.asJsonObject.keySet() == setOf("role", "content") } &&
            messages[0].asJsonObject["role"].asString == "system" &&
            messages[0].asJsonObject["content"].asString == SemanticTurn.systemFor(expected) &&
            messages[1].asJsonObject["role"].asString == "user" &&
            messages[1].asJsonObject["content"].asString == expected, PilotStop.OUTBOUND)
        // The shared engine may supply provider hints. Only this trial sends the
        // service defaults, never a token cap, sampling override or thinking option.
        payload.remove("temperature")
        payload.remove("thinking")
        payload.remove("reasoning_effort")
        guardPilot(payload.keySet() == setOf("model", "messages", "stream"), PilotStop.OUTBOUND)
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        guardPilot(bytes.size <= PilotDeck.BODY_LIMIT, PilotStop.BUDGET)
        val outbound = request.newBuilder().post(bytes.toRequestBody(request.body?.contentType())).build()
        guardPilot(inFlight.compareAndSet(null, chain.call()), PilotStop.BUDGET)
        checkActive()
        budget.reserve()
        exchangeAllowed.set(true)
        val response = chain.proceed(outbound)
        lastHttp = response.code
        try {
            // Application interceptor: bound decoded bytes before the engine's string()
            // even for transparent gzip/chunked responses. Do not parse a prefix.
            if (lastHttp == 200) response.body?.let { body ->
                guardPilot(body.contentLength() <= MAX_RESPONSE_BYTES &&
                    !body.source().request(MAX_RESPONSE_BYTES + 1), PilotStop.RESPONSE_SIZE)
            }
            return response
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    override suspend fun send(input: String): String {
        verifyRoute()
        guardPilot(sent < PilotDeck.LIMIT && next.compareAndSet(null, input), PilotStop.BUDGET)
        lastHttp = 0; finish = PilotFinish.NONE; claim = ModelClaim.UNKNOWN; output = OutputCheck.UNKNOWN
        try {
            val answer = engine.semanticFinal(pinned, input, openAiTimeoutMs = PilotDeck.REQUEST_TIMEOUT_MS)
            guardPilot(lastHttp == 200 && answer.modelName == model, PilotStop.ROUTE)
            finish = PilotFinish.STOP
            // Exact requested aliases can be echoed. There is no verified cross-name
            // equivalence for arbitrary bound endpoints. Never match by family/prefix.
            claim = when (answer.reportedModel) {
                null -> ModelClaim.OMITTED
                model -> ModelClaim.SAME
                else -> ModelClaim.DIFFERENT
            }
            guardPilot(claim != ModelClaim.DIFFERENT, PilotStop.MODEL)
            // Only the strict, top-level reported completion count is evidence.
            // Never add reasoning details a second time or use estimated totals.
            output = when (val report = answer.reportedCompletion) {
                ReportedCompletion.NoUsage -> OutputCheck.NO_USAGE
                ReportedCompletion.NoCount -> OutputCheck.NO_COUNT
                ReportedCompletion.Invalid -> OutputCheck.INVALID
                is ReportedCompletion.Count -> if (report.tokens.bitLength() <= 63)
                    OutputCheck.Reported(report.tokens.toLong()) else OutputCheck.INVALID
            }
            guardPilot(output != OutputCheck.INVALID, PilotStop.USAGE)
            checkActive()
            return answer.text
        } catch (e: FinalFailure) {
            finish = PilotFinish.valueOf(e.finish.name)
            throw PilotFailure(when (e.problem) {
                FinalFailure.Problem.BLANK -> PilotStop.BLANK
                FinalFailure.Problem.MISSING -> PilotStop.MISSING
                FinalFailure.Problem.INCOMPLETE -> PilotStop.TRUNCATED
                FinalFailure.Problem.MALFORMED -> PilotStop.PROTOCOL
            })
        } catch (e: PilotFailure) { throw e }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            throw PilotFailure(when {
                stopped.get() -> PilotStop.CANCEL
                else -> httpStop(lastHttp)
            })
        } finally {
            next.set(null); exchangeAllowed.set(false); inFlight.set(null)
        }
    }
    private fun httpStop(code: Int) = when (code) {
        429 -> PilotStop.RATE
        402 -> PilotStop.FUNDS
        else -> PilotStop.SERVICE
    }
    override fun cancel() { stopped.set(true); inFlight.get()?.cancel() }
}
