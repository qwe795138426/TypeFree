package com.typefree.ime.ime

import android.os.Build
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/** Field-local UTF-16 window. Never serialize or give this to a prompt builder. */
internal data class VoiceDocument(
    val text: String, val offset: Int = 0, val start: Int = -1, val end: Int = start,
    val complete: Boolean = true, val selectionOnly: Boolean = false
) {
    val selected get() = start >= 0 && end > start
    fun valid() = offset >= 0 && offset <= Int.MAX_VALUE - text.length && text.length <= LIMIT &&
        ((start == -1 && end == -1) || (start in 0..text.length && end in start..text.length)) &&
        CorrectionGrammar.validUtf16(text)

    companion object {
        const val LIMIT = 32768
        private fun window(text: String, offset: Int, a: Int, b: Int, full: Boolean) =
            VoiceDocument(text, offset, minOf(a, b), maxOf(a, b), full).takeIf { it.valid() }

        fun read(ic: InputConnection) = read(ic) { true }

        fun read(ic: InputConnection, current: () -> Boolean): VoiceDocument? {
            if (!current()) return null
            val extracted = runCatching {
                val e = ic.getExtractedText(ExtractedTextRequest().apply { hintMaxChars = LIMIT }, 0)
                if (e?.text == null || e.partialStartOffset != -1) null else {
                    val value = e.text.toString()
                    window(value, e.startOffset, e.selectionStart, e.selectionEnd,
                        e.startOffset == 0 && value.length < LIMIT)
                }
            }.getOrNull()
            if (!current()) return null
            val selected = runCatching { ic.getSelectedText(0)?.toString() }.getOrNull()
            if (!current()) return null
            val surrounding = if (Build.VERSION.SDK_INT >= 31 && (extracted == null || extracted.selected || !selected.isNullOrEmpty())) runCatching {
                val w = ic.getSurroundingText(LIMIT / 2, LIMIT / 2, 0) ?: return@runCatching null
                window(w.text.toString(), w.offset, w.selectionStart, w.selectionEnd, false)
            }.getOrNull() else null
            val doc = extracted ?: surrounding
            if (doc != null) {
                // null means unsupported, not proof of a collapsed cursor. A contradictory
                // second view is different: never choose whichever would authorize a write.
                val body = if (doc.selected) doc.text.substring(doc.start, doc.end) else ""
                if (selected != null && selected != body) return null
                if (doc.selected && selected == null) {
                    // A stale, still-highlighted snapshot may actually be a caret now. Check
                    // the adjacent characters where supported; null is not an empty boundary.
                    if (!current()) return null
                    val left = runCatching { ic.getTextBeforeCursor(1, 0)?.toString() }.getOrNull()
                    if (!current()) return null
                    val right = runCatching { ic.getTextAfterCursor(1, 0)?.toString() }.getOrNull()
                    if (left != null && (doc.start > 0 || doc.offset == 0) && left != doc.text.take(doc.start).takeLast(1)) return null
                    if (right != null && (doc.end < doc.text.length || doc.complete) && right != doc.text.drop(doc.end).take(1)) return null
                }
                if (surrounding != null && extracted != null && (surrounding.offset + surrounding.start != doc.offset + doc.start ||
                        surrounding.end - surrounding.start != doc.end - doc.start ||
                        (surrounding.selected && surrounding.text.substring(surrounding.start, surrounding.end) != body))) return null
                return doc
            }
            // Do not manufacture an absolute offset. Only an existing exact selection may be committed.
            if (selected.isNullOrEmpty()) return null
            return VoiceDocument(selected, 0, 0, selected.length, false, selectionOnly = true).takeIf { it.valid() }
        }
    }
}

internal data class VoicePatch(val before: VoiceDocument, val at: Int, val old: String, val value: String) {
    val end get() = at + old.length
    val after get() = before.copy(text = before.text.replaceRange(at, end, value),
        start = at + value.length, end = at + value.length)
    fun inverse() = VoicePatch(after, at, value, old)
}

/** Android offers no compare-and-swap. Re-read inside the batch, including after setSelection;
 * a successful IPC alone is not proof that the host selected or changed anything. */
internal class VoiceEditor(
    val read: () -> VoiceDocument?, private val bound: () -> Boolean,
    private val select: (Int, Int) -> Boolean, private val commit: (String) -> Boolean,
    private val batch: (() -> Boolean) -> Boolean = { it() },
    private val verifyTail: (String) -> Boolean = { false },
    private val selectionEnd: () -> Int? = { null }
) {
    fun replace(p: VoicePatch) = apply(p, highlight = false)

    /** An explicit selection is not an edit: never send an identity commitText. */
    fun highlight(p: VoicePatch) = (p.old.isNotEmpty() || p.before.selected) && p.old == p.value &&
        !p.before.selectionOnly && apply(p, highlight = true)

    private fun apply(p: VoicePatch, highlight: Boolean): Boolean = runCatching {
        val d = p.before
        if (!d.valid() || p.at !in 0..d.text.length || !d.text.startsWith(p.old, p.at) ||
            !p.after.valid() || !bound()) return false
        val chosen = d.copy(start = p.at, end = p.end)
        batch {
            if (!bound() || read() != d || !bound()) return@batch false
            if (d.selectionOnly && chosen != d) return@batch false
            var verified = false
            var accepted = false
            try {
                if (chosen != d && !select(d.offset + p.at, d.offset + p.end)) return@batch false
                if (!bound() || read() != chosen || !bound()) return@batch false
                if (highlight) {
                    verified = true
                    return@batch true
                }
                accepted = commit(p.value)
                if (!bound()) return@batch false
                // Some hosts apply a write despite reporting false, or acknowledge a no-op.
                // Never retry commitText. A selection-only editor cannot support range undo.
                verified = if (d.selectionOnly) accepted && verifyTail(p.value) else read() == p.after
                verified && bound()
            } finally {
                if (!verified && (chosen.selected || chosen != d) && bound()) {
                    val live = runCatching { read() }.getOrNull()
                    // Undo only our transient selection when readback disappears. Restoring
                    // a caret cannot delete text. Never chase a different visible selection.
                    val lostWindow = (!accepted && live == null) || (live?.selectionOnly == true && live.text == p.old)
                    // A concurrent change outside our exact range invalidates the operation
                    // but must not leave our temporary highlight armed for the next keystroke.
                    val sameRange = chosen != d && live != null && !live.selectionOnly && live.selected &&
                        live.offset + live.start == d.offset + p.at && live.offset + live.end == d.offset + p.end &&
                        live.text.substring(live.start, live.end) == p.old
                    if ((live == chosen || sameRange || (lostWindow && (chosen != d || selectionEnd() != null))) && bound()) {
                        val caret = when {
                            d.selectionOnly -> selectionEnd()
                            d.start < 0 -> d.offset + p.end
                            else -> d.offset + d.end
                        }
                        if (caret != null && bound()) select(caret, caret)
                    }
                }
            }
        }
    }.getOrDefault(false)

    companion object {
        fun android(ic: InputConnection, selectionEnd: () -> Int? = { null }, bound: () -> Boolean) = VoiceEditor(
            { VoiceDocument.read(ic, bound) }, bound, ic::setSelection,
            { ic.commitText(it, 1) }, { work -> ic.tryBatch { work() } },
            { value -> value.isNotEmpty() && ic.getSelectedText(0).isNullOrEmpty() &&
                ic.getTextBeforeCursor(value.length, 0)?.toString() == value }, selectionEnd
        )
    }
}

internal sealed interface VoiceResult {
    data class Insert(val text: String, val undoText: String? = null) : VoiceResult
    data class Select(val range: VoicePatch, val restoring: Boolean = false) : VoiceResult
    data class Prefaced(val insertion: VoicePatch, val action: VoiceResult) : VoiceResult
    data class Edit(val patch: VoicePatch, val undo: Boolean = false, val generated: Boolean = false,
        val spokenUndo: String? = null) : VoiceResult
    data class Hold(val reason: String, val draft: String, val choices: List<VoicePatch> = emptyList(),
        val mixedSpeech: Boolean = false, val selecting: Boolean = false) : VoiceResult
}

/** Ground explicit commands locally. Ordinals count non-blank paragraphs or literal matches,
 * never UTF-16 indices supplied by a model. */
internal object DocumentSpeech {
    private val ordinal = Regex("^第([一二三四五六七八九十]|[1-9][0-9]?)(段|处|个|次)(?:出现)?(?:里面的|里的|中的|里面|里|中|的)?[，, ]*")
    private val verb = Regex("改成|改为|改到|换成|替换为|替换成|(?<=点)改(?=[一二三四五六七八九十两0-9])")
    private val prefix = Regex("^(?:请|麻烦|帮我|我要|我想|修改|改一下|改中间的|改中间|改(?=第)|把|将|文档中间的|中间的|文中|原文中|刚才的|不对)+(?:[，, ]*把)?")
    private val reported = Regex("他说|她说|有人说|例如|比如|如果|假如|不要|别把|是否|听写[，,]|[？?]")
    private val time = Regex("(?:上午|下午|晚上|中午|早上)?[0-9零一二三四五六七八九十两]{1,3}(?:点(?:半|[0-9一二三四五六七八九十]+分)?|[:：][0-9]{2})")
    private val fields = mapOf("地点" to "地点|地址|场地", "地址" to "地点|地址", "联系人" to "联系人|负责人", "负责人" to "联系人|负责人")
    private fun unquote(s: String) = s.trim(' ', '，', ',').removeSurrounding("“", "”").removeSurrounding("「", "」").removeSurrounding("\"")

    fun resolve(raw: String, doc: VoiceDocument?): VoiceResult? {
        val line = CorrectionGrammar.clean(raw)
        if (VoiceSemantics.literal(raw) || reported.containsMatchIn(line)) return null
        val normalized = line.replaceFirst(prefix, "").removePrefix("那个").removePrefix("那句").removePrefix("那处")
        val deletion = normalized.startsWith("删除") || normalized.startsWith("删掉")
        val parts = if (deletion) listOf(normalized.drop(2), "") else verb.split(normalized, 2)
        if (parts.size != 2 || (!deletion && parts[1].isBlank())) return null
        var anchor = unquote(parts[0])
        val value = unquote(parts[1])
        if (anchor.any { it in "，,。；！\n" } || value.contains("然后") || value.contains("再把") || verb.containsMatchIn(value)) return null
        val position = ordinal.find(anchor)
        val index = position?.groupValues?.get(1)?.let { it.toIntOrNull() ?: ("一二三四五六七八九十".indexOf(it) + 1) }
        val paragraph = position?.groupValues?.get(2) == "段"
        val last = anchor.startsWith("最后一处") || anchor.startsWith("最后一个")
        if (position != null) anchor = unquote(anchor.drop(position.value.length))
        if (last) anchor = unquote(anchor.drop(4).removePrefix("的"))
        val explicit = normalized != line || deletion || position != null || last || time.matches(anchor)
        if (!explicit && (anchor.isBlank() || doc?.text?.contains(anchor) != true)) return null
        fun hold(reason: String) = VoiceResult.Hold(reason, raw)
        val d = doc ?: return hold("读不到原文，可选中目标重说，或继续听写")
        if (!d.complete && !d.selected && (paragraph || index != null || last)) return hold("未读到完整文档，无法核对顺序，请说原词")
        var from = if (d.selected) d.start else 0
        var until = if (d.selected) d.end else d.text.length
        if (paragraph) {
            val row = Regex("[^\r\n]+").findAll(d.text.substring(from, until)).filterNot { it.value.isBlank() }
                .elementAtOrNull(index!! - 1) ?: return hold("可读范围内没有这一段")
            from += row.range.first
            until = from + row.value.length
        }
        val body = d.text.substring(from, until)
        val ranges = when {
            anchor.isBlank() && paragraph -> listOf(body.indices)
            anchor.isBlank() -> return hold("请说出要改的原词")
            anchor.removeSuffix("时间").removeSuffix("的") in setOf("", "会议", "开会", "集合", "出发") &&
                anchor.endsWith("时间") -> time.findAll(body).filter { match ->
                val cue = anchor.removeSuffix("时间").removeSuffix("的")
                val left = body.lastIndexOfAny(charArrayOf('。', '！', '；', '，', '\n'), match.range.first) + 1
                val right = body.indexOfAny(charArrayOf('。', '！', '；', '，', '\n'), match.range.last)
                val clause = body.substring(left, if (right < 0) body.length else right)
                cue.isEmpty() || clause.contains(cue) || (cue in listOf("会议", "开会") &&
                    (clause.contains("会议") || clause.contains("开会")))
            }.map { match ->
                val skip = if (value.startsWith("中午") || value.firstOrNull() in "上下午早晚".toList()) 0 else match.value.takeWhile { it in "上下午早晚中" }.length
                match.range.first + skip..match.range.last
            }.toList()
            anchor in fields -> Regex("(?:" + fields.getValue(anchor) + ")[：:是 ]+([^，。；\\s]+)").findAll(body).map { it.groups[1]!!.range }.toList()
            else -> body.indices.filter { body.startsWith(anchor, it) }.map { it until it + anchor.length }
        }
        val candidates = when {
            last -> ranges.takeLast(1)
            !paragraph && index != null -> listOfNotNull(ranges.getOrNull(index - 1))
            else -> ranges
        }
        if (candidates.isEmpty()) return hold(if (d.complete) "没找到对应原文，请补充原词或段落" else "只能读取部分原文，未找到目标，可选中原词重说")
        if (candidates.size > 99) return hold("匹配太多，请多说几个原字")
        val patches = candidates.map { range ->
            val old = body.substring(range)
            if (d.selectionOnly && old != body) return hold("只能读取选区，请直接选中原词")
            if (old.length > CORRECTION_LIMIT || value.length > CORRECTION_LIMIT ||
                (!d.selected && old.length == d.text.length)) return hold("请指定更小的修改范围")
            VoicePatch(d, from + range.first, old, value)
        }
        val local = !d.complete && !d.selected
        if (patches.size > 1) {
            if (local) {
                // Number only the alternatives actually shown, never guess a document ordinal.
                if (patches.size > 3) return hold("可见范围有多处，请补充原词前后文")
                val preview = patches.mapIndexed { i, p ->
                    val left = d.text.take(p.at).takeLast(3)
                    val right = d.text.drop(p.end).take(3)
                    (i + 1).toString() + left + "「" + p.old.take(8) + "」" + right
                }.joinToString(" ").replace('\n', ' ')
                return VoiceResult.Hold("可见片段：" + preview + "，请说第几处或补充原词", raw, patches)
            }
            val how = if (paragraph || d.selected) "请说第几处" else "请说第几处或第几段"
            return VoiceResult.Hold("找到" + patches.size + " 处「" + anchor.take(20) + "」，" + how, raw, patches)
        }
        val patch = patches.single()
        if (patch.old == patch.value) return hold("原文已是这个内容")
        if (local) return VoiceResult.Hold("仅可见局部，修改「" + patch.old.take(20) + "」？说确认或继续听写", raw, patches)
        return VoiceResult.Edit(patch)
    }
}
