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

/** A single consumer owns both recognition and editing. Even a non-cooperative recognizer
 * returning after cancellation cannot publish its late result. */
internal suspend fun consumeUtterances(
    segments: ReceiveChannel<ByteArray>,
    recognize: suspend (ByteArray) -> String,
    publish: suspend (String) -> Unit
) {
    for (pcm in segments) {
        currentCoroutineContext().ensureActive()
        val final = recognize(pcm)
        currentCoroutineContext().ensureActive()
        publish(final)
    }
}

/** State is advanced only after a fresh post-write echo. False means stop, never retry a write. */
internal class DictationTurn(initial: CorrectionTarget) {
    var target = initial
        private set
    private var current = Revision(initial.text)
    // Never authorize sending an editor selection (even after local edits) as draft context.
    private var fromSpeech = false
    var pending: Revision? = null
        private set
    var status = if (initial.selected) "请说选区修改指令" else "请说话，停顿后自动上屏"
        private set

    suspend fun accept(
        finalText: String,
        editor: CorrectionEditor,
        generate: suspend (String) -> String
    ): Boolean {
        if (!editor.matches(target) || finalText.length !in 1..CORRECTION_LIMIT) return false
        val request = if (pending == null && !target.selected) WritingIntent.request(finalText, current.text.takeIf { fromSpeech }) else null
        if (request?.replace == true && (!fromSpeech || current.text.isBlank())) {
            status = "没有可整理的口述，请先说出内容"
            return true
        }
        val proposal = if (request != null) {
            val output = generate(request.instructions).trim()
            if (output.length !in 1..CORRECTION_LIMIT || !CorrectionGrammar.validUtf16(output) ||
                output == request.instructions || !editor.matches(target)) return false
            val numbers = Regex("[0-9]+")
            val supplied = numbers.findAll(request.instructions).map { it.value }.toSet()
            val drafted = numbers.findAll(output).map { it.value }.toSet()
            Revision(
                text = output,
                undo = if (request.replace) current.text else "",
                append = !request.replace,
                preview = if (supplied != drafted) "草稿中的数字与口述不同，请核对" else null,
                label = "已起草，请核对事实"
            )
        } else SpokenDraft.next(pending ?: current, finalText, target.selected)
        if (proposal == null) {
            val cancelled = CorrectionGrammar.clean(finalText) == "取消"
            if (cancelled) pending = null
            status = if (cancelled) "已取消" else "未匹配，未写入；请重说或说「取消」"
            return true
        }
        if (proposal.preview != null) {
            pending = proposal
            status = "请说确认或取消"
            return true
        }
        pending = null
        val start = if (proposal.append) target.end else target.start
        if (!proposal.append && !target.selected) {
            if (target.text.isEmpty() || !editor.select(target.start, target.end)) return false
            if (!editor.matches(target.copy(selected = true))) return false
        }
        if (!editor.commit(proposal.text)) return false
        val after = CorrectionTarget(start, proposal.text)
        if (!editor.matches(after)) return false
        if (proposal.append) fromSpeech = true
        current = proposal
        target = after
        status = proposal.label
        return true
    }
}
