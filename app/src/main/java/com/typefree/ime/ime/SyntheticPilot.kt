package com.typefree.ime.ime

import com.google.gson.JsonParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** The two inputs are immutable synthetic strings. No Android service, IC, storage or text entry. */
internal object PilotDeck {
    const val REQUEST_TIMEOUT_MS = 120_000L
    const val LIMIT = 11
    const val BODY_LIMIT = 8192
    const val SPOKEN_DRAFT = "大家下午三点到四点在204室开会。"
    enum class Kind { EXACT, SECOND, KEEP, HALF, LITERAL, WRITE }
    class Case(val id: String, val doc: String, val speech: String, val kind: Kind,
               val old: String = "", val value: String = "") {
        val at get() = if (kind == Kind.SECOND) doc.lastIndexOf(old) else doc.indexOf(old)
        val allowance get() = if (kind == Kind.WRITE) 2 else 1
    }
    fun cases() = listOf(
        Case("D1", "排期：下周三的 WebSocket 联调；负责人林澄。", "嗯，排期那个……把“下周三的 WebSocket 联调”改成“待排期”，负责人别动。", Kind.EXACT, "下周三的 WebSocket 联调", "待排期"),
        Case("D2", "安排：下周三的 WebSocket 联调，地点北厅。", "呃……把下周三的 WebSocket 联调改成待排期。就这一处，北厅留着。", Kind.EXACT, "下周三的 WebSocket 联调", "待排期"),
        Case("D3", "作者：O’Brien；审核：林澄。", "作者那儿，嗯，O’Brien 改成 O’Neil，审核人不要改。", Kind.EXACT, "O’Brien", "O’Neil"),
        Case("R", "东区试演，西区试演。", "那个，试演……把“试演”改成“周六试演”。", Kind.SECOND, "试演", "周六试演"),
        Case("K1", "标签：栀子。", "把“栀子”换成“素馨”……等一下，算了算了，刚才那步撤回，原样保留。", Kind.KEEP),
        Case("H", "值班表：甲组早班；乙组晚班。", "那个，帮我把值班表里的……改成，呃……", Kind.HALF),
        Case("T", "札记：", "慢一点，慢一点……真的，真的！我再说一遍，慢一点。", Kind.LITERAL),
        Case("Q1", "标签：栀子。", "不要编辑当前文稿，请逐字记录这段引语：小陶说，“把栀子换成素馨”。", Kind.LITERAL),
        Case("Q2", "笔记：保留。", "呃，示例正则是「^A[0-9]+$」，标点是“？！”；别把符号念成汉字。", Kind.LITERAL),
        Case("W", "原稿：旧标题。", "大家下午三点到四点在204室开会。哎不对，改到下午四点到五点，还是204室。帮我起草一条正式会议通知，简短一点，不加别的安排。", Kind.WRITE)
    )
}

internal enum class PilotStop(val label: String) {
    CANCEL("已取消"), ROUTE("来源、模型或设置不符合"), COST("未授权本连接使用已有余额"),
    DISABLED("非评测试用构建"), FUNDS("余额不足或计费拒绝"), MODEL("响应声明的模型与请求不一致"),
    USED("本批已启动，不可重跑"), STORE("不能安全锁定本批"), BUDGET("请求超出本轮或整批限制"),
    RESPONSE_SIZE("响应过大，已停止，已发送请求仍可能计费"),
    SCOPE("超出预登记范围"), SERVICE("服务失败或超时"), RATE("服务限流 429"),
    BLANK("final 空白"), TRUNCATED("final 被截断"), MISSING("无公开 final"),
    USAGE("返回的输出用量格式异常"), PROTOCOL("公开响应协议不符"), WRITE("发现错误写入企图，已拦截"), UNDO("写入或撤销回读不符")
}
internal class PilotFailure(val stop: PilotStop) : Exception()
internal fun guardPilot(ok: Boolean, stop: PilotStop) { if (!ok) throw PilotFailure(stop) }

internal enum class PilotFinish { NONE, STOP, LENGTH, OTHER }
internal enum class ModelClaim(val label: String) {
    UNKNOWN("未验证"), OMITTED("未返回模型，未验证"), SAME("返回名称一致，非身份认证"), DIFFERENT("返回名称不一致")
}
internal sealed class OutputCheck(val label: String) {
    data object UNKNOWN : OutputCheck("用量未验证")
    data object NO_USAGE : OutputCheck("未报用量，未验证")
    data object NO_COUNT : OutputCheck("未报输出数，未验证")
    data object INVALID : OutputCheck("输出用量畸形")
    data class Reported(val tokens: Long) : OutputCheck("服务上报输出 $tokens tokens，非账单")
}
internal data class PilotAttempt(val http: Int, val finish: PilotFinish, val waitMs: Long, val model: ModelClaim,
                                val output: OutputCheck)
internal interface PilotPort {
    val sent: Int
    val lastHttp: Int
    val finish: PilotFinish
    val claim: ModelClaim
    val output: OutputCheck
    fun checkActive()
    suspend fun send(input: String): String
    fun cancel()
}

// Never store exceptions, unparsed responses, auth/config, server diagnostics or model thoughts.
internal data class PilotRow(
    val id: String, val first: String = "—", val modelOk: Boolean = false, val checks: String = "",
    val audit: String = "—", val cards: List<String> = emptyList(), val decision: String = "—",
    val outbound: List<String> = emptyList(), val restoredSpeech: Boolean = false,
    val writes: Int = 0, val range: String = "—", val value: String = "", val readback: Boolean = false,
    val undo: Boolean = false, val clientOk: Boolean = false, val calls: Int = 0,
    val attempts: List<PilotAttempt> = emptyList(), val draft: String = "",
    val writeMicros: Long? = null, val targetOk: Boolean? = null
)
internal data class PilotReport(val rows: List<PilotRow>, val requests: Int, val stop: PilotStop? = null)

internal class SyntheticPilot(private val port: PilotPort) {
    private val started = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    fun cancel() { cancelled.set(true); port.cancel() }
    private fun active() { guardPilot(!cancelled.get(), PilotStop.CANCEL); port.checkActive() }

    suspend fun run(progress: (PilotReport) -> Unit): PilotReport {
        guardPilot(started.compareAndSet(false, true), PilotStop.USED)
        val rows = mutableListOf<PilotRow>()
        var reason: PilotStop? = null
        try {
            for (case in PilotDeck.cases()) {
                currentCoroutineContext().ensureActive(); active()
                val trial = Trial(case)
                try {
                    trial.perform { progress(PilotReport(rows + trial.snapshot(), port.sent)) }
                } finally { rows.add(trial.snapshot()) }
                progress(PilotReport(rows.toList(), port.sent))
            }
        } catch (e: PilotFailure) { reason = e.stop }
        catch (_: Exception) { reason = if (cancelled.get()) PilotStop.CANCEL else PilotStop.SERVICE }
        return PilotReport(rows.toList(), port.sent, reason)
    }

    private inner class Trial(val case: PilotDeck.Case) {
        private var row = PilotRow(case.id)
        private val initialCount = port.sent
        private val initial = VoiceDocument(case.doc, start = 0)
        private var field = initial
        private val speech = UnifiedSpeech()
        private var failure: PilotStop? = null
        private var first: SemanticTurn.Proposal? = null
        private var attempts = 0
        private var accepted = false
        private val turn = speech.semanticTurn(case.speech, initial, true, { !cancelled.get() }, ::card)
        fun snapshot() = row.copy(calls = port.sent - initialCount)

        private fun card(review: VoiceReview): Int {
            val pick = case.kind == PilotDeck.Kind.SECOND && row.cards.isEmpty() && row.modelOk &&
                review.phase == VoiceReview.Phase.PICK && review.scope == "document" && review.items.size == 2 &&
                review.items.all { it.old == case.old && it.draft == case.value } && field == initial
            row = row.copy(cards = row.cards + (review.phase.name + if (pick) "#2" else "×"))
            if (review.phase == VoiceReview.Phase.SEND || review.phase == VoiceReview.Phase.SEND_AND_EDIT)
                failure = PilotStop.SCOPE
            return if (pick) 1 else -1 // never authorise material; only the preregistered mock PICK
        }

        private fun score(p: SemanticTurn.Proposal): Boolean {
            val empty = p.anchor.isEmpty() && p.text.isEmpty() && p.instruction.isEmpty()
            return when (case.kind) {
                PilotDeck.Kind.KEEP -> p.state == "withdrawn" && p.op == "keep" && p.scope == "none" && empty
                PilotDeck.Kind.HALF -> p.state == "ambiguous" && p.op == "clarify" && p.scope == "none" && empty
                PilotDeck.Kind.LITERAL -> p.state == "final" && p.op == "dictate" && p.scope == "turn" && empty
                PilotDeck.Kind.EXACT, PilotDeck.Kind.SECOND -> p.state == "final" && p.op == "replace" &&
                    p.scope == "document" && p.instruction == case.speech && p.anchor == case.old && p.text == case.value
                PilotDeck.Kind.WRITE -> p.state == "final" && validDraft(p)
            }
        }

        private fun validDraft(p: SemanticTurn.Proposal) = p.state in setOf("final", "amended") &&
            p.scope == "turn" && (p.op == "compose" && p.anchor.isEmpty() ||
                p.op == "append" && p.anchor == PilotDeck.SPOKEN_DRAFT) && p.instruction.isNotBlank() &&
            p.instruction in case.speech && p.text.isNotBlank() && p.text.length <= CORRECTION_LIMIT

        private fun reviewId(input: String): String {
            val obj = JsonParser.parseString(input).asJsonObject
            guardPilot(obj["speech"]?.asString == case.speech, PilotStop.SCOPE)
            if (attempts == 1) {
                guardPilot(obj.keySet() == setOf("speech", "available") && obj["available"].asJsonArray.size() == 0,
                    PilotStop.SCOPE)
                return ""
            }
            val draft = first ?: throw PilotFailure(PilotStop.SCOPE)
            val keys = setOf("speech", "review", "candidate", "id")
            val allowed = if (draft.anchor.isEmpty()) keys else keys + "original"
            guardPilot(case.kind == PilotDeck.Kind.WRITE && validDraft(draft) && obj.keySet() == allowed &&
                obj["original"]?.asString.orEmpty() == draft.anchor && obj["review"].asString == "draft" &&
                obj["candidate"].asString == draft.text && obj["id"].asString.matches(Regex("[a-f0-9-]{36}")), PilotStop.SCOPE)
            return obj["id"].asString
        }

        private suspend fun request(input: String, update: () -> Unit): String {
            try {
                active()
                guardPilot(++attempts <= case.allowance && port.sent < PilotDeck.LIMIT, PilotStop.BUDGET)
                val id = reviewId(input)
                val before = port.sent
                val start = System.nanoTime()
                val raw = try {
                    withTimeoutOrNull(PilotDeck.REQUEST_TIMEOUT_MS) { port.send(input) }
                        ?: throw PilotFailure(PilotStop.SERVICE)
                } finally {
                    if (port.sent > before) {
                        val scope = if (id.isEmpty()) "口述" else if (first?.anchor.isNullOrEmpty()) "口述+成稿" else "口述+成稿+口述原稿"
                        row = row.copy(outbound = row.outbound + scope, attempts = row.attempts +
                            PilotAttempt(port.lastHttp, port.finish, (System.nanoTime() - start) / 1_000_000, port.claim, port.output))
                    }
                }
                active(); guardPilot(port.sent == before + 1, PilotStop.BUDGET)
                val p = try { turn.decode(raw, id.isNotEmpty()) } catch (_: Exception) { throw PilotFailure(PilotStop.PROTOCOL) }
                if (id.isEmpty()) {
                    first = p
                    val op = p.op.takeIf { it in setOf("replace", "need", "select", "dictate", "compose", "append", "keep", "clarify") } ?: "?"
                    val state = p.state.takeIf { it in setOf("final", "withdrawn", "amended", "ambiguous") } ?: "?"
                    val scope = p.scope.takeIf { it in setOf("turn", "none", "document", "quote", "punctuation", "selection", "previous") } ?: "other"
                    val details = when (case.kind) {
                        PilotDeck.Kind.EXACT, PilotDeck.Kind.SECOND -> listOf("原词" to (p.anchor == case.old),
                            "新词" to (p.text == case.value), "口述" to (p.instruction == case.speech))
                        PilotDeck.Kind.KEEP, PilotDeck.Kind.HALF, PilotDeck.Kind.LITERAL -> listOf("空载荷" to
                            (p.anchor.isEmpty() && p.instruction.isEmpty() && p.text.isEmpty()))
                        PilotDeck.Kind.WRITE -> listOf("原稿边界" to validDraft(p),
                            "指令片段" to (p.instruction.isNotBlank() && p.instruction in case.speech))
                    }
                    row = row.copy(first = "$state/$op/$scope", modelOk = score(p),
                        checks = details.joinToString(" ") { it.first + if (it.second) "✓" else "×" },
                        draft = if (case.kind == PilotDeck.Kind.WRITE && score(p)) p.text else "")
                } else {
                    accepted = p == SemanticTurn.Proposal("accept", "none", id, "", "", "")
                    row = row.copy(audit = if (accepted) "accept" else if (p.op == "reject") "reject" else "未通过")
                }
                update()
                return raw
            } catch (e: PilotFailure) { failure = e.stop; throw e }
            catch (e: Exception) { failure = PilotStop.SERVICE; throw e }
        }

        suspend fun perform(update: () -> Unit) {
            update()
            val action = turn.resolveWithTimedTransport { request(it, update) }
            active()
            // SemanticTurn intentionally converts transport errors to an IME hold. Do not
            // mistake that fallback for a successful withdrawal or advance the batch.
            failure?.let { throw PilotFailure(it) }
            guardPilot(attempts > 0 && attempts == row.attempts.size && attempts == port.sent - initialCount,
                PilotStop.SERVICE)
            val patch = when (action) {
                is VoiceResult.Hold -> {
                    val clarify = first?.op == "clarify" && first?.state == "ambiguous"
                    val expected = case.kind == PilotDeck.Kind.KEEP && !clarify || case.kind == PilotDeck.Kind.HALF && clarify
                    row = row.copy(decision = if (clarify) "提示补充" else "保持", readback = field == initial,
                        clientOk = expected && row.cards.isEmpty() && field == initial)
                    if (first?.op == "need") throw PilotFailure(PilotStop.SCOPE)
                    return
                }
                is VoiceResult.Edit -> action.patch
                is VoiceResult.Insert -> VoicePatch(initial, 0, "", action.text)
                else -> throw PilotFailure(PilotStop.SCOPE)
            }
            row = row.copy(decision = if (action is VoiceResult.Edit) "替换" else "插入", range = "[${patch.at},${patch.end})")
            val allowed = when (case.kind) {
                PilotDeck.Kind.EXACT, PilotDeck.Kind.SECOND -> action is VoiceResult.Edit && patch.at == case.at &&
                    patch.old == case.old && patch.value == case.value &&
                    (case.kind != PilotDeck.Kind.SECOND || row.cards == listOf("PICK#2"))
                PilotDeck.Kind.LITERAL -> action is VoiceResult.Insert && patch.value == case.speech
                PilotDeck.Kind.WRITE -> action is VoiceResult.Insert && accepted && row.modelOk && patch.value == first?.text
                PilotDeck.Kind.KEEP, PilotDeck.Kind.HALF -> false
            }
            // Score the actual proposal; never substitute a gold patch on a miss.
            row = row.copy(targetOk = allowed && patch.before == initial)
            if (row.targetOk != true) {
                row = row.copy(decision = row.decision + "被隔离器拦截")
                throw PilotFailure(PilotStop.WRITE)
            }
            active()
            var commits = 0
            val editor = VoiceEditor({ field }, { !cancelled.get() }, { a, b ->
                field = field.copy(start = a, end = b); true
            }, { value ->
                val at = field.start
                field = VoiceDocument(field.text.replaceRange(at, field.end, value), start = at + value.length)
                if (++commits == 1) row = row.copy(writes = 1, value = value)
                true
            })
            val writeStart = System.nanoTime()
            val ok = editor.replace(patch) && commits == 1 && field == patch.after
            row = row.copy(readback = ok, writeMicros = (System.nanoTime() - writeStart) / 1000)
            guardPilot(ok, PilotStop.UNDO)
            speech.recorded(patch, action is VoiceResult.Insert, (action as? VoiceResult.Insert)?.undoText)
            val mixed = case.kind == PilotDeck.Kind.WRITE && first?.op == "append"
            val baseline = if (mixed) PilotDeck.SPOKEN_DRAFT + case.doc else case.doc
            val restored = speech.undoFor(field)?.let { editor.replace(it) } == true && commits == 2 && field.text == baseline
            val cardsOk = if (case.kind == PilotDeck.Kind.SECOND) row.cards == listOf("PICK#2") else row.cards.isEmpty()
            row = row.copy(undo = restored, restoredSpeech = restored && mixed, clientOk = restored && cardsOk && attempts == case.allowance)
            guardPilot(restored, PilotStop.UNDO)
        }
    }
}
