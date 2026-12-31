package com.typefree.ime.reading

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.network.AiPipelineEngine
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Same fixed, non-personalized transform for button and speech. */
internal suspend fun ReadingRequest.generate(engine: AiPipelineEngine, settings: AppSettings): String? {
    val output = engine.runTextTransform(
        settings = settings.copy(dictionary = emptyList()),
        activeStyle = ToneStyle(name = "摘要", emoji = "", summary = "", promptInstruction = SUMMARY_TASK),
        rawOrSelectedText = input, explicitInstruction = SUMMARY_TASK, includePersonalSlots = false
    ).getOrThrow().finalOutput
    currentCoroutineContext().ensureActive()
    return accept(output)
}

/** Local grammar on final ASR only. No substring-based copy, inference from the article,
 * interim transcript or model. Everything outside the grammar remains ordinary voice input. */
internal object ReadingSpeech {
    private const val REQUEST = "(?:请|麻烦|帮我|给我|请帮我|麻烦帮我|请你|请你帮我)?"
    private const val OBJECT = "(?:(?:这|该|当前|分享的|选中的|刚才分享的)?(?:一)?(?:篇|段|份|个)?(?:文章|材料|内容|正文|文本|选文|文档|资料|网页|PDF)(?:的内容)?)"
    private const val TASK = "(?:总结|整理|概括|归纳|摘要|提炼)(?:一下|下|成摘要|成一份摘要|要点|摘要)?"
    // Only a first-person description of the reading context may precede a request.
    // Never search arbitrary dictation for the last actionable-looking substring.
    private const val MEDIUM = "(?:PDF|网页|文章|文档)"
    private val context = Regex(
        "我(?:刚刚|刚|已经)?打开了?(?:一?[个份篇])?$MEDIUM(?:[/／]$MEDIUM)?[，,。]?",
        RegexOption.IGNORE_CASE
    )
    private val summary = Regex(
        "(?:我想让你|我希望你|我想请你)?" + REQUEST +
            "(?:(?:把|将)?" + OBJECT + TASK + "|" + TASK + OBJECT + "?)",
        RegexOption.IGNORE_CASE
    )
    private val space = Regex("[ \\t　]+")
    private val delivery = Regex(
        "[，,。]?(?:并且|并|然后|再|顺便|但是|但)?(?:请|帮我)?(不要|不用|别|无需|不需要)?" +
            "(?:把(?:整理好的)?(?:摘要|结果))?" +
            "(?:复制(?:摘要|结果)?(?:到剪[贴切]板)?|(?:存储|放|保存|写入|拷贝)(?:到|至)?剪[贴切]板)"
    )

    fun operation(final: String): ReadingIntent? {
        if (final.length !in 1..100) return null
        val line = final.trim().trimEnd('。', '.', '！', '!').replace(space, "")
        val start = context.matchAt(line, 0)?.value?.length ?: 0
        val request = summary.matchAt(line, start) ?: return null
        val tail = line.substring(request.range.last + 1)
        if (tail.isEmpty()) return ReadingIntent.SUMMARIZE
        // Only a complete, explicit result destination can authorize a clipboard write.
        // Questions, quotes, corrections and other unconsumed text stay with dictation.
        val destination = delivery.matchEntire(tail) ?: return null
        return if (destination.groups[1] == null) ReadingIntent.SUMMARIZE_AND_COPY
        else ReadingIntent.SUMMARIZE
    }
}

/** The Activity and IME run on the same application main thread. EditorInfo carries only an
 * opaque field hint. The actual one-shot capability is an object, never an Intent extra. */
internal class ReadingPreview(
    private val material: Snapshot,
    private val focused: () -> Boolean,
    private val pending: () -> Snapshot?,
    private val submit: (Snapshot, ReadingIntent) -> Unit
) {
    val editorHint = PREFIX + UUID.randomUUID()
    private var turn: Marker? = null
    class Marker internal constructor()

    fun bind() {
        if (!focused() || pending() !== material || current === this) return
        current?.close()
        current = this
    }

    fun close() {
        turn = null
        if (current === this) current = null
    }

    private fun ready() = current === this && focused() && pending() === material

    companion object {
        private const val PREFIX = "com.typefree.ime.reading:"
        private var current: ReadingPreview? = null

        fun hint(ownPackage: String, editorPackage: String?, options: String?): String? =
            options?.takeIf { ownPackage == editorPackage && it.startsWith(PREFIX) }

        fun begin(hint: String): Marker? {
            val preview = current ?: return null
            if (preview.editorHint != hint || !preview.ready()) return null
            return Marker().also { preview.turn = it }
        }

        fun cancel(marker: Marker?) {
            val preview = current ?: return
            if (preview.turn === marker) preview.turn = null
        }

        fun valid(marker: Marker): Boolean {
            val preview = current ?: return false
            return preview.turn === marker && preview.ready()
        }

        fun finish(marker: Marker, operation: ReadingIntent?): Boolean {
            val preview = current ?: return false
            if (preview.turn !== marker) return false
            preview.turn = null // consume before any reentrant callback
            if (!preview.ready()) return false
            if (operation != null) {
                preview.close()
                preview.submit(preview.material, operation)
            }
            return true
        }
    }
}
