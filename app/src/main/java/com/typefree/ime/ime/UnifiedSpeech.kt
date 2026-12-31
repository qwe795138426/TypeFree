package com.typefree.ime.ime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** One field, not one recording. Only material we ourselves inserted and verified may be
 * supplied as prior speech. A new recording never inherits a recognizer's cumulative prefix. */
internal class UnifiedSpeech {
    private var undo: VoicePatch? = null
    private var speech: VoicePatch? = null
    private data class Pending(val doc: VoiceDocument, val command: String, val action: VoiceResult.FollowUp)
    private var clarification: Pending? = null

    fun recorded(p: VoicePatch, spoken: Boolean, undoText: String? = null) {
        val previous = speech
        undo = if (p.before.selectionOnly) null else p.inverse().copy(value = undoText ?: p.old)
        speech = when {
            !spoken && previous != null && previous.after == p.before && p.at >= previous.at &&
                p.end <= previous.at + previous.value.length -> {
                val revised = previous.value.replaceRange(p.at - previous.at, p.end - previous.at, p.value)
                previous.copy(value = revised).takeIf { it.after == p.after }
            }
            !spoken -> null
            previous != null && previous.after == p.before && previous.after.start == p.at && p.old.isEmpty() ->
                previous.copy(value = previous.value + p.value)
            else -> p
        }
    }

    fun undoFor(doc: VoiceDocument?) = undo?.takeIf { it.before == doc }
    fun forget() { undo = null; speech = null; clarification = null }

    suspend fun route(
        raw: String, normal: String, doc: VoiceDocument?,
        classify: suspend (VoiceIntentQuery) -> String? = { null },
        rewrite: suspend (String, String) -> String? = { _, _ -> null },
        generate: suspend (String) -> String = { "" }
    ): VoiceResult {
        val line = CorrectionGrammar.clean(raw)
        val prior = speech?.takeIf { it.after == doc && it.value.length <= CORRECTION_LIMIT }
        val pending = clarification?.takeIf { it.doc == doc }
        val hadPending = clarification != null
        clarification = null
        fun hold(reason: String) = VoiceResult.Hold(reason, raw)
        if (line in undoWords) return undoFor(doc)?.let { VoiceResult.Edit(it, true) }
            ?: hold("没有可核对的上一步，原文未动")
        if (VoiceSemantics.literal(raw)) return VoiceResult.Insert(raw.removePrefix("听写，").removePrefix("听写,"))
        if (hadPending && line in setOf("确认", "确定", "确认修改")) {
            if (pending == null) return hold("原文已变化，请重新说明修改")
            if (pending.action == VoiceResult.FollowUp.ORDINAL) {
                clarification = pending
                return hold("请说第几处或第几段")
            }
            return DocumentSpeech.resolve(pending.command, doc, confirmedWindow = true) ?: hold("请说完整的修改要求")
        }
        if (pending?.action == VoiceResult.FollowUp.ORDINAL && Regex("第[一二三四五六七八九十0-9]+[段个处次]").matches(line)) {
            val rest = pending.command.removePrefix("把").removePrefix("将")
            return DocumentSpeech.resolve("把" + line + "的" + rest, doc) ?: hold("请说完整的修改要求")
        }
        val writing = WritingIntent.request(raw)
        if (writing == null) {
            DocumentSpeech.resolve(raw, doc)?.let {
                if (it is VoiceResult.Hold && doc != null && it.followUp != null) clarification = Pending(doc, line, it.followUp)
                return it
            }
            if (doc?.selected == true && selectionRequest.containsMatchIn(line)) {
                val selected = doc.text.substring(doc.start, doc.end)
                if (selected.length > CORRECTION_LIMIT) return hold("请缩小选区再改写")
                val result = safely { withTimeoutOrNull(30_000) { rewrite(selected, raw) } }?.trim()
                if (result.isNullOrBlank() || result == selected || result.length > CORRECTION_LIMIT ||
                    !CorrectionGrammar.validUtf16(result) || result.startsWith('{') || result.startsWith('[')) {
                    return hold("暂时无法改写，选区未动")
                }
                return VoiceResult.Edit(VoicePatch(doc, doc.start, selected, result))
            }
            // A pause before a self-correction need not contain a filler like “啊”.
            val corrected = raw.replace(Regex("([，,。])(?=把[^，。]{1,32}(?:改为|改成|换成))"), "$1更正，")
            val mixed = SpokenDraft.next(Revision(""), corrected)
            if (mixed != null && mixed.append && VoiceOperation.EDIT in mixed.operations) {
                if (mixed.preview != null) return VoiceResult.Hold(mixed.preview, mixed.text)
                fun cleanTail(text: String) = if (mixed.operations.last() == VoiceOperation.EDIT) text.trimEnd('，', ',') else text
                return VoiceResult.Insert(cleanTail(mixed.text), mixed.undo?.let(::cleanTail))
            }
            if (prior != null && Regex("^(?:上一句|在.+后|纠错|更正|刚才)").containsMatchIn(line)) {
                val change = SpokenDraft.next(Revision(prior.value), raw)
                if (change != null && !change.append && change.preview == null) return VoiceResult.Edit(prior.inverse().copy(value = change.text))
            }
        }
        val query = VoiceIntentQuery(raw, prior != null, undoFor(doc) != null)
        val intent = if (writing == null && hints.containsMatchIn(line)) {
            val plan = safely { withTimeoutOrNull(15_000) { classify(query) } }
            plan?.let { VoiceSemantics.decide(query, it, Revision(prior?.value.orEmpty(), undoFor(doc)?.value)) }
        } else null
        if (writing != null || intent is VoiceDecision.Write) {
            val usePrior = writing?.replace ?: (intent as VoiceDecision.Write).session
            if (usePrior && prior == null) return hold("没有可核对的前段口述，请连同素材一起说")
            val prompt = if (usePrior) "此前口述：" + prior!!.value + "\n要求：" + raw else raw
            val draft = safely { withTimeoutOrNull(30_000) { generate(prompt) } }?.trim().orEmpty()
            if (draft.isBlank() || draft == raw || draft == prompt || draft.startsWith("{") || draft.startsWith("[") ||
                draft.startsWith("~~~") || draft.startsWith("\u0060\u0060\u0060") || !CorrectionGrammar.validUtf16(draft))
                return hold("暂时无法起草，已保留口述")
            fun numbers(value: String) = Regex("[0-9]+").findAll(value).map { it.value }.toSet()
            if (numbers(prompt) != numbers(draft)) return VoiceResult.Hold("草稿数字有变化，请核对", draft)
            return if (usePrior) VoiceResult.Edit(prior!!.inverse().copy(value = draft)) else VoiceResult.Insert(draft)
        }
        if (intent is VoiceDecision.Change) {
            val r = intent.revision
            if (r.preview != null) return VoiceResult.Hold(r.preview, r.text)
            if (r.append) return VoiceResult.Insert(r.text, r.undo)
            if (r.operations == listOf(VoiceOperation.UNDO)) return undoFor(doc)?.let { VoiceResult.Edit(it, true) } ?: hold("原文已变化")
            if (prior != null) return VoiceResult.Edit(prior.inverse().copy(value = r.text))
        }
        if (explicitEdit.containsMatchIn(line) && !reported.containsMatchIn(raw)) return hold("请补充原词或段落，也可以继续听写")
        return VoiceResult.Insert(if (repeated.containsMatchIn(raw) || intent == VoiceDecision.Unclear) raw else normal)
    }

    private suspend fun safely(block: suspend () -> String?): String? = try { block() } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    companion object {
        private val undoWords = setOf("撤销", "撤消", "撤销修改", "撤销纠错", "撤回上一步", "撤回刚刚的修改")
        private val selectionRequest = Regex("^(?:请|帮我|麻烦|把选中(?:的文字)?|把这段)*(?:润色|精简|缩短|扩写|改写|翻译|改得|纠正|调整语气)")
        private val hints = Regex("通知|稿子|公告|邮件|起草|整理成|开头写|润色|换成|改成|替换|删除|插入|更正|不对|撤回|改一下")
        private val explicitEdit = Regex("^(?:请|帮我|麻烦)?(?:把.+(?:改成|改为|换成|替换)|我要改|删除|删掉|纠错|更正|修改第|在.+后(?:面)?(?:加|插入))")
        private val reported = Regex("如果|例如|比如|假如|他说|她说|[？?]")
        private val repeated = Regex("(.{1,12})[，,。！! ]*\\1")
        fun preserveRaw(raw: String) = CorrectionGrammar.clean(raw) in undoWords || VoiceSemantics.literal(raw) ||
            selectionRequest.containsMatchIn(raw) || raw.contains("点改") ||
            hints.containsMatchIn(raw) || explicitEdit.containsMatchIn(raw) || repeated.containsMatchIn(raw) || WritingIntent.request(raw) != null
    }
}
