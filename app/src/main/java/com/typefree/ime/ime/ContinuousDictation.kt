package com.typefree.ime.ime

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** Consumes 200 ms little-endian mono frames from WavAudioRecorder, not ASR partials. */
internal class PauseSegmenter(private val threshold: Double) {
    private val pcm = ByteArrayOutputStream()
    private var lead: ByteArray? = null
    private var voiced = 0
    private var quiet = 0
    var idleFrames = 0
        private set

    fun accept(frame: ByteArray): ByteArray? {
        if (frame.size < 2) return null
        var energy = 0.0
        for (i in 0 until frame.size - 1 step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            energy += sample.toDouble() * sample
        }
        val speech = sqrt(energy / (frame.size / 2)) >= threshold
        idleFrames = if (speech) 0 else idleFrames + 1
        if (speech) {
            if (voiced == 0) lead?.let { pcm.write(it) }
            lead = null
            voiced++
            quiet = 0
        } else if (voiced == 0) {
            lead = frame
            return null
        } else quiet++
        pcm.write(frame)
        return if (quiet >= 4 || pcm.size() >= 16000 * 2 * 20) finish() else null
    }

    fun finish(): ByteArray? {
        val segment = if (voiced >= 2) pcm.toByteArray() else null
        pcm.reset()
        voiced = 0
        quiet = 0
        lead = null
        return segment
    }
}

/** Selected by the transport, never inferred from repeated words. Each consumer owns a
 * new recording generation. A cumulative stream may extend, not revise, published finals. */
internal enum class FinalDelivery { INDEPENDENT, CUMULATIVE }

/** A single consumer owns both recognition and editing. Even a non-cooperative recognizer
 * returning after cancellation cannot publish its late result. */
internal suspend fun consumeUtterances(
    segments: ReceiveChannel<ByteArray>,
    recognize: suspend (ByteArray) -> String,
    delivery: FinalDelivery = FinalDelivery.INDEPENDENT,
    publish: suspend (String) -> Unit
) {
    var published = ""
    for (pcm in segments) {
        currentCoroutineContext().ensureActive()
        val final = recognize(pcm)
        currentCoroutineContext().ensureActive()
        if (delivery == FinalDelivery.INDEPENDENT) {
            publish(final)
        } else {
            check(final.startsWith(published)) { "Provider revised an already published final" }
            val suffix = final.substring(published.length)
            if (suffix.isNotBlank()) {
                publish(suffix)
                published = final
            }
        }
    }
}

/** State is advanced only after a fresh post-write echo. False means stop, never retry a write. */
internal class DictationTurn(initial: CorrectionTarget) {
    var target = initial
        private set
    private var current = Revision(initial.text, operations = emptyList())
    // Never authorize sending an editor selection (even after local edits) as draft context.
    private var fromSpeech = false
    private var prefix = ""
    private var truncated = false
    private fun sessionTarget() = CorrectionTarget(target.start - prefix.length, prefix + target.text)
    var pending: Revision? = null
        private set
    var status = if (initial.selected) "请说选区修改指令" else "请说话，停顿后自动上屏"
        private set

    // Both existing APIs return prose. Never interpret a structured response as editor
    // instructions, or render a JSON envelope/code fence as the draft.
    private fun plainOutput(value: String): Boolean {
        val text = value.trim().removePrefix("\uFEFF").trimStart()
        val array = text.startsWith('[') && text.drop(1).trimStart().firstOrNull() in listOf('{', '[', '"', ']')
        return value.length in 1..CORRECTION_LIMIT && text.isNotEmpty() &&
            CorrectionGrammar.validUtf16(value) && !text.startsWith('{') && !array &&
            !text.startsWith("```") && !text.startsWith("~~~")
    }

    suspend fun accept(
        finalText: String,
        editor: CorrectionEditor,
        classify: (suspend (VoiceIntentQuery) -> String?)? = null,
        generate: suspend (String) -> String
    ): Boolean {
        if (!editor.matches(target) || !plainOutput(finalText)) return false
        val line = finalText.trim()
        val query = VoiceIntentQuery(line, fromSpeech && !truncated && sessionTarget().text.isNotBlank(), current.undo != null)
        val direct = pending != null || VoiceSemantics.literal(line) ||
            CorrectionGrammar.clean(line) in setOf("撤销", "撤销修改", "撤销纠错", "撤消", "取消")
        val response = if (direct) null else classify?.invoke(query)
        currentCoroutineContext().ensureActive()
        if (!editor.matches(target)) return false
        val decision = if (response != null) VoiceSemantics.decide(query, response, current) else null
        val fallback = if (!direct && decision == null && !target.selected) WritingIntent.request(line) else null
        val request = decision as? VoiceDecision.Write ?: fallback?.let { VoiceDecision.Write(it.replace) }
        val proposal = when {
            request != null -> {
                if (target.selected || (request.session && !query.hasSession)) {
                    status = "未取得完整口述素材，请缩小范围或重新口述"
                    return true
                }
                val material = if (request.session) sessionTarget() else target
                if (!editor.matches(material)) return false
                val instructions = if (request.session) "此前口述：${material.text}\n要求：$line" else line
                val output = generate(instructions).trim()
                currentCoroutineContext().ensureActive()
                if (!plainOutput(output) || output == instructions || output == line || !editor.matches(material)) return false
                val numbers = Regex("[0-9]+")
                val supplied = numbers.findAll(instructions).map { it.value }.toSet()
                val drafted = numbers.findAll(output).map { it.value }.toSet()
                Revision(
                    text = output, undo = if (request.session) material.text else "", append = !request.session,
                    preview = if (supplied != drafted) "草稿中的数字与口述不同，请核对" else null,
                    label = "已起草，请核对事实", operations = listOf(VoiceOperation.DRAFT), wholeSession = request.session
                )
            }
            decision == VoiceDecision.Unclear -> null
            decision is VoiceDecision.Change -> decision.revision.takeUnless { target.selected && it.append }
            else -> SpokenDraft.next(pending ?: current, line, target.selected)
        }
        if (proposal == null) {
            val cancelled = CorrectionGrammar.clean(finalText) == "取消"
            if (cancelled) pending = null
            status = if (cancelled) "已取消" else "意图或目标不明确，未写入。请重说或说「听写，…」保留原话"
            return true
        }
        if (proposal.preview != null) {
            pending = proposal
            status = "请说确认或取消"
            return true
        }
        pending = null
        // A mixed edit may append only when it starts with newly dictated text. An edit
        // starting on the current segment, or undo, may never append a copy of that segment.
        when (proposal.operations.firstOrNull()) {
            VoiceOperation.TEXT -> if (!proposal.append || target.selected) return false
            VoiceOperation.EDIT, VoiceOperation.UNDO -> if (proposal.append) return false
            VoiceOperation.DRAFT -> if (target.selected || (!proposal.append && !fromSpeech)) return false
            null -> return false
        }
        val scope = if (proposal.wholeSession) sessionTarget() else target
        if (!editor.matches(scope)) return false
        val start = if (proposal.append) scope.end else scope.start
        val join = if (proposal.append && fromSpeech) SegmentJoin.between(scope.text, proposal.text) else ""
        val next = proposal.copy(text = join + proposal.text, undo = proposal.undo?.let { if (it.isEmpty()) it else join + it })
        if (next.text.length > CORRECTION_LIMIT || (next.undo?.length ?: 0) > CORRECTION_LIMIT) return false
        if (!proposal.append && !scope.selected) {
            if (scope.text.isEmpty() || !editor.select(scope.start, scope.end)) return false
            if (!editor.matches(scope.copy(selected = true))) return false
        }
        if (!editor.commit(next.text)) return false
        val after = CorrectionTarget(start, next.text)
        if (!editor.matches(after)) return false
        if (proposal.wholeSession) prefix = ""
        if (proposal.append) {
            if (fromSpeech && !truncated) prefix += target.text
            fromSpeech = true
        }
        if (prefix.length + after.text.length > CORRECTION_LIMIT) {
            // Never present the remaining suffix as if it were the complete session.
            truncated = true
            prefix = ""
        }
        current = next
        target = after
        status = proposal.label
        return true
    }
}
