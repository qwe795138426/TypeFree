package com.typefree.ime.ime

/** All positions are UTF-16 offsets, as in InputConnection. No editor text goes to ASR. */
internal const val CORRECTION_LIMIT = 512

internal data class CorrectionTarget(val start: Int, val text: String, val selected: Boolean = false) {
    val end get() = start + text.length
}

internal data class CorrectionPlan(val result: String, val preview: Boolean, val label: String)

internal object CorrectionGrammar {
    private val replace = Regex("(?:把|将)?(.+?)(?:改成|改为|换成|替换为|替换成)(.+)")
    private val delete = Regex("(?:删掉|删除|去掉)(.+)")
    private val insert = Regex("在(.+?)(?:之后|后面|后)(?:插入|加上|加)(.+)")
    private val sentenceEnd = "。！？!?\n"
    private val special = Regex("[\\p{Cc}\\p{Cf}]")

    fun clean(raw: String) = raw.trim().trimEnd('。', '！', '!', '.', '，', ',').trim()

    fun plan(source: String, raw: String): CorrectionPlan? {
        if (raw.length !in 1..160 || source.length !in 1..CORRECTION_LIMIT) return null
        var command = clean(raw).removePrefix("请").removePrefix("帮我").trim()
        val sentence = command.startsWith("上一句") || command.startsWith("把上一句") ||
            command.startsWith("删除上一句里") || command.startsWith("在上一句里")
        command = command.removePrefix("刚才").removePrefix("上一句里的").trimStart('，', ',', ' ')
        val insertion = insert.matchEntire(command)
        val removal = delete.matchEntire(command)
        val match = insertion ?: removal ?: replace.matchEntire(command) ?: return null
        var word = match.groupValues[1].trim().removePrefix("刚才的").removePrefix("上一句里的")
            .removePrefix("上一句中").trim()
        val last = listOf("最后一次出现的", "最后一次匹配的", "最后一个", "最后一次的").firstOrNull { word.startsWith(it) }
        if (last != null) word = word.removePrefix(last)
        word = word.trim().removeSurrounding("“", "”").removeSurrounding("\"")
        val spoken = match.groupValues.getOrNull(2).orEmpty().trim().removeSurrounding("“", "”").removeSurrounding("\"")
        val value = spoken
        if (word.isBlank() || word.length > 64 || value.length > 64 || (removal == null && value.isBlank())) return null
        if (special.containsMatchIn(value) || replace.matches(value) || value.contains("然后")) return null
        val end = if (sentence) source.indexOfLast { it !in sentenceEnd && !it.isWhitespace() } + 1 else source.length
        val start = if (sentence) source.take(end).indexOfLast { it in sentenceEnd } + 1 else 0
        val at = source.lastIndexOf(word, end - word.length)
        if (at < start) return null
        val repeated = last == null && source.indexOf(word, start) != at
        val from = if (insertion != null) at + word.length else at
        val result = source.replaceRange(from, at + word.length, value)
        if (result == source || result.isBlank() || result.length > CORRECTION_LIMIT || !validUtf16(result)) return null
        val label = when {
            insertion != null -> "在「$word」后插入「$value」"
            removal != null -> "删除「$word」"
            else -> "「$word」→「$value」"
        }
        val risky = word.length > 12 || value.length > 20 || (removal != null && word.length > 4)
        return CorrectionPlan(result, repeated || risky, if (repeated) "有多处，拟修改最后一处：$label" else label)
    }

    fun validUtf16(text: String) = text.indices.all { i ->
        when {
            text[i].isHighSurrogate() -> text.getOrNull(i + 1)?.isLowSurrogate() == true
            text[i].isLowSurrogate() -> text.getOrNull(i - 1)?.isHighSurrogate() == true
            else -> true
        }
    }
}

/** Internal operations, never a model response format. Reduce each final utterance in order
 * into one revision so a mixed turn cannot leave half an edit in the editor. */
internal enum class VoiceOperation { TEXT, EDIT, DRAFT, UNDO }

internal data class Revision(
    val text: String,
    val undo: String? = null,
    val append: Boolean = false,
    val preview: String? = null,
    val label: String = "已听写",
    val operations: List<VoiceOperation> = listOf(VoiceOperation.TEXT),
    val wholeSession: Boolean = false
)

internal object SpokenDraft {
    private val boundary = Regex("[，,。！!?？；;]\\s*|(?=啊把|不对把|然后)")
    private val cue = Regex("^(?:啊|呃|不对|纠错|更正|然后)[，, ]*")
    private val action = Regex("^(?:把|将|删除|删掉|去掉|上一句|刚才|在.+(?:后|后面|之后)(?:加|插入))")
    private val editVerb = Regex("改成|改为|换成|替换为|替换成|^删|^去掉|插入|后(?:面)?加")
    private val quote = Regex("[：:‘’“”\"「」？?]|(?:他说|她说|原话|例如|比如|假如|如果|要不要|能否|怎么把|别把|不要把)")
    private val undo = setOf("撤销", "撤消", "撤销修改", "撤销纠错", "撤回上一步")
    private val separators = "，,。！!?？；; "

    fun next(current: Revision, raw: String, selection: Boolean = false): Revision? {
        val line = raw.trim()
        if (line.length !in 1..CORRECTION_LIMIT || !CorrectionGrammar.validUtf16(line)) return null
        val clean = CorrectionGrammar.clean(line)
        if (current.preview != null) return when (clean) {
            "确认", "确定", "确认修改" -> current.copy(preview = null)
            else -> null
        }
        fun literal(value: String) = if (selection || value.isBlank()) null else Revision(value, append = true)
        if (line.startsWith("听写，") || line.startsWith("听写,")) return literal(line.drop(3).trimStart())
        if (quote.containsMatchIn(line)) return literal(line)
        val explicit = clean.startsWith("纠错") || clean.startsWith("更正")
        if (clean.replaceFirst(cue, "") in undo) return current.undo?.let { Revision(it, label = "已撤销纠错", operations = listOf(VoiceOperation.UNDO)) }
        var draft = ""
        var original: String? = null
        var append = true
        var preview: String? = null
        var label = "已听写"
        val operations = mutableListOf<VoiceOperation>()
        var editing = false
        var prompted = false
        var offset = 0
        // Only collapse an explanatory homophone gloss if all three written characters agree.
        val parsed = line.replace(Regex("((?:改成|改为|换成).{0,3}?([一-龥]))[，, ]?\\2[一-龥]的\\2(?=[，,。！!?？；;]|$)"), "$1")
        val spans = boundary.findAll(parsed).map { it.range.last + 1 }.filter { it > 0 }.toList() + parsed.length
        for (end in spans.distinct()) {
            val part = parsed.substring(offset, end)
            offset = end
            val clause = part.trim().trimEnd { it in separators }
            val body = clause.replaceFirst(cue, "").trim().removePrefix("请").removePrefix("帮我").trim()
            if (body.isEmpty() && clause.isNotEmpty() && end < parsed.length) {
                prompted = true
                continue
            }
            val command = action.containsMatchIn(body) && editVerb.containsMatchIn(body)
            if (command || (selection && !editing) || (explicit && !editing)) {
                if (draft.isEmpty()) {
                    draft = current.text
                    append = false
                }
                val plan = CorrectionGrammar.plan(draft, body) ?: return if (append) literal(line) else null
                if (original == null) original = draft
                operations += VoiceOperation.EDIT
                draft = plan.result
                label = plan.label
                if (plan.preview || (append && !prompted && body == clause)) preview = plan.label
                editing = true
            } else {
                val addition = if (editing && clause.startsWith("然后")) {
                    (if (draft.isNotEmpty() && draft.last() in separators) "" else "，") + part.trimStart().removePrefix("然后")
                } else part
                if (addition.isNotEmpty() && operations.lastOrNull() != VoiceOperation.TEXT) operations += VoiceOperation.TEXT
                draft += addition
                original = original?.plus(addition)
            }
            prompted = false
        }
        if (!editing) return literal(line)
        if (draft.length > CORRECTION_LIMIT || (original?.length ?: 0) > CORRECTION_LIMIT) return null
        return Revision(draft, original, append, preview, label, operations)
    }
}

/** Conservative fallback only when no text model is available. */
internal enum class WritingIntent {
    NEW, SENTENCE, LAST_TURN, SESSION;
    val replace get() = this != NEW

    companion object {
        private val write = Regex("(?:^|[，。！,;； ])(?:请|麻烦)?(?:帮我|替我|给我|请)(?:写|起草|拟|草拟|撰写)(?:一[份封篇个则条])?[^，。！？]{0,18}(?:通知|邮件|稿子|文案|公告|邀请函|申请书|发言稿|信)")
        private val organize = Regex("(?:请|麻烦|帮我|替我|给我|把刚才|把上面|把这些|把这段).{0,14}(?:整理成|改写成|润色成|排版成)(?:一[份封篇个则条])?(?:正式的?)?(?:通知|邮件|稿子|文案|公告|邀请函|申请书|发言稿|信|文章)")
        private val reported = Regex("^[‘“\"「]|(?:他说|她说|有人说|原话|例如|比如|能不能|会不会|怎么写|要不要|不用|不要|如果|假如|听写|让他|让她|转述|转告)|[？?]")

        private val prior = Regex("刚才|刚刚|前面|以上|上面|之前|上述|前文|这几段|前几段|刚说|把这些|把这段|prior|previous|above|these notes", RegexOption.IGNORE_CASE)
        // Only an explicit source clause can turn a following brief into a back-reference.
        private val sourceClause = Regex("^[，,。；; ]*(?:内容|素材|正文)?(?:就|请)?(?:用|使用|根据|采用|按照|参考)" +
            "(?:刚才|刚刚|上面|之前|前面)(?:说的|的)?(?:这|那)?(一?段|几段|几句|一?句)?(?:口述|内容|材料|素材|话|文字)[。！! ]*$")
        fun refersBack(raw: String): Boolean {
            val command = organize.find(raw)
            if (command != null && command.range.first < 3) {
                // A standalone transformation needs prior material. A following brief belongs
                // to this turn, even when earlier speech is available in the same session.
                return prior.containsMatchIn(command.value) || raw.drop(command.range.last + 1)
                    .trim { it.isWhitespace() || it in "，。！,;；：:.!" }.isEmpty()
            }
            return prior.containsMatchIn(raw)
        }
        fun request(raw: String): WritingIntent? {
            if (reported.containsMatchIn(raw)) return null
            val organization = organize.find(raw)
            val request = organization ?: write.find(raw) ?: return null
            if (request.range.first > 0 && raw[request.range.first - 1] in "说问让") return null
            // In “帮我写个通知，刚才的会议取消了”, 刚才 belongs to the brief,
            // not to the source of the writing task.
            if (request.range.first >= 3) return NEW
            if (organization == null) {
                val clause = sourceClause.matchEntire(raw.drop(request.range.last + 1))
                if (clause != null) return when (clause.groupValues[1]) {
                    "句", "一句" -> SENTENCE
                    "几段", "几句" -> SESSION
                    else -> LAST_TURN
                }
                if (!prior.containsMatchIn(request.value)) return NEW
            } else if (!refersBack(raw)) return NEW
            return when {
                request.value.contains("几段") || request.value.contains("这些") -> SESSION
                request.value.contains('句') -> SENTENCE
                request.value.contains('段') -> LAST_TURN
                else -> SESSION
            }
        }
    }
}

internal interface CorrectionEditor {
    fun matches(target: CorrectionTarget): Boolean
    fun withTemporarySelection(target: CorrectionTarget, write: () -> Boolean): Boolean
    fun commit(text: String): Boolean
}
