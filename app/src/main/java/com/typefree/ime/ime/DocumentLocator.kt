package com.typefree.ime.ime

/** Local, literal coordinates only. The subject narrows the search to a non-blank line;
 * a neighbour must touch the word (apart from horizontal spacing and field separators).
 * Neither the document nor the search results go through the intent classifier. */
internal object DocumentLocator {
    private const val POLITE = "(?:请|麻烦)?(?:帮我|替我)?(?:请)?"
    private val polite = Regex("^$POLITE")
    private val trailingSelection = Regex("^(?:把|将)(.{1,120}?)(?:选中|选取)$")
    private val change = Regex("^(?:把|将)([^，,。；;！？!?\\r\\n]{1,120}?)(?:改成|改为|换成|替换成|替换为)(.+)$")
    private val paragraph = Regex("^(?:关于|提到|包含|写着|写到|说到)?(.{1,48}?)(?:的)?(?:那|这)一?段(?:(?:里面的|里的|中的|里面|里|中|的)(.+))?$")
    private val adjacent = Regex("^(.{1,48}?)(后面|前面|之后|之前|后|前)的(.{1,64})$")
    private val ordinal = Regex("^第([一二三四五六七八九十]|[1-9][0-9]?)(段|处|个)(?:的|里的|中的)?(.*)$")
    private val rows = Regex("[^\\r\\n]+")
    private val boundary = Regex("[。！？!，,；;\\n]\\s*(?=$POLITE(?:把|将|选中|选取))")
    private val reported = Regex("(?:原话|引用|转述|例如|比如|假如|如果|他说|她说|有人说|说过|写道|告诉我|提问|例句|不要|别把|能否|是否|怎么|应该|需要|听写[，,])|说[：:，,]|[？?『』]")
    private val compound = Regex("再把|再将|改成|改为|替换成|替换为|换成|选中|选取")
    private val moreText = Regex("[。！？!；;\\r\\n]")
    // A comma can also be part of ordinary replacement text (“周五，上午九点”).
    private val nextEdit = Regex(
        "(?:[，,、]\\s*|并且|并|再|接着|随后|顺便)" +
            "(?:(?:请|麻烦|帮我|替我|并且|并|再|接着|随后|顺便)\\s*){0,4}" +
            "(?:删|移除|清空|去掉|插入|添加|加上|追加|改写|修改|替换|撤销|移动|换行|复制|剪切|粘贴|把|将)"
    )
    private val separators = " \t　：:、，,"
    private fun literal(s: String) = s.trim().removeSurrounding("“", "”").removeSurrounding("「", "」").removeSurrounding("\"")
    fun preserve(raw: String) = raw.contains("选中") || raw.contains("选取") || raw.contains("那段") ||
        raw.contains("那一段") || raw.contains("这段") || raw.contains("这一段") || adjacentCue.containsMatchIn(raw)
    private val adjacentCue = Regex("(?:前|后|之前|之后|前面|后面)的.{1,64}(?:改成|改为|换成|替换)")

    private data class Target(val phrase: String, val replacement: String?, val spoken: String)

    private fun parse(line: String, spoken: String): Target? {
        val command = line.trim().replaceFirst(polite, "")
        if (command.startsWith("选中") || command.startsWith("选取")) {
            val phrase = command.drop(2).trim()
            if (phrase.startsWith("的") || phrase.startsWith("后，") || phrase.startsWith("时，")) return null
            return Target(phrase, null, spoken)
        }
        trailingSelection.matchEntire(command)?.let { return Target(it.groupValues[1], null, spoken) }
        val match = change.matchEntire(command) ?: return null
        val phrase = match.groupValues[1]
        if (!paragraph.matches(phrase) && !adjacent.matches(phrase)) return null
        return Target(phrase, literal(match.groupValues[2]), spoken)
    }

    fun resolve(raw: String, doc: VoiceDocument?): VoiceResult? {
        if (!preserve(raw)) return null
        val line = CorrectionGrammar.clean(raw)
        if (reported.containsMatchIn(raw) || VoiceSemantics.literal(raw)) return VoiceResult.Insert(raw)
        // Do not mistake a second action (“，请删除…”) for the start of a command.
        val target = parse(line, "") ?: boundary.findAll(line).lastOrNull()?.let { split ->
            val spoken = line.take(split.range.last + 1).trimEnd(' ', '，', ',', '；', ';')
            parse(line.drop(split.range.last + 1), spoken.takeUnless { it in setOf("请", "麻烦", "帮我") }.orEmpty())
        } ?: return null
        if (compound.containsMatchIn(target.spoken) || compound.containsMatchIn(target.phrase) ||
            moreText.containsMatchIn(target.replacement.orEmpty()) || target.replacement.orEmpty().contains("然后") ||
            nextEdit.containsMatchIn(target.replacement.orEmpty()))
            return VoiceResult.Hold("请分开说，每次操作一个位置", "")
        fun hold(message: String) = VoiceResult.Hold(message, target.spoken)
        if (target.phrase.isBlank() || target.phrase.length > 120 || target.replacement?.isBlank() == true ||
            (target.replacement?.length ?: 0) > CORRECTION_LIMIT || compound.containsMatchIn(target.replacement.orEmpty()) ||
            !CorrectionGrammar.validUtf16(raw)) return hold("请一次指定一个位置和原词")
        if (doc == null || !doc.valid()) return hold("读不到原文，请选中目标再说")
        if (target.spoken.isEmpty()) return locate(doc, target)
        // The dictation and command arrived in one final. Resolve against the projected
        // document, not whatever happens to be under the caret after recognition.
        if (doc.selected || doc.start < 0 || !doc.complete) return hold("无法核对插入位置，可复制本次口述")
        val insertion = VoicePatch(doc, doc.start, "", target.spoken)
        if (!insertion.after.valid()) return hold("正文过长，请分段口述")
        val action = locate(insertion.after, target)
        // Validate the whole set BEFORE routing: an ordinal answer must never unlock a
        // range we would reject as a direct edit. Do not drop or renumber dubious hits.
        val candidates = action.ranges()
        val spokenEnd = doc.start + target.spoken.length
        val spoken by lazy { locate(VoiceDocument(target.spoken), target).ranges() }
        val existing by lazy { locate(doc, target).ranges() }
        fun grounded(p: VoicePatch): Boolean {
            val (source, at) = when {
                p.at >= doc.start && p.end <= spokenEnd -> spoken to p.at - doc.start
                p.end <= doc.start -> existing to p.at
                p.at >= spokenEnd -> existing to p.at - target.spoken.length
                else -> return false
            }
            if (candidates.size == 1 && source.size != 1) return false
            return source.any { it.at == at && it.old == p.old }
        }
        if (!candidates.all(::grounded))
            return VoiceResult.Prefaced(insertion, VoiceResult.Hold("已保留口述，请另说要操作的原词和段落", ""))
        if (action is VoiceResult.Edit && action.patch.at >= doc.start && action.patch.end <= spokenEnd) {
            val p = action.patch
            val revised = target.spoken.replaceRange(p.at - doc.start, p.end - doc.start, p.value)
            return VoiceResult.Edit(insertion.copy(value = revised), spokenUndo = target.spoken)
        }
        return VoiceResult.Prefaced(insertion, action)
    }

    private fun VoiceResult.ranges() = when (this) {
        is VoiceResult.Edit -> listOf(patch)
        is VoiceResult.Select -> listOf(range)
        is VoiceResult.Hold -> choices
        else -> error("Unexpected locator result")
    }

    private fun locate(doc: VoiceDocument, target: Target): VoiceResult {
        fun hold(message: String) = VoiceResult.Hold(message, "")
        val selecting = target.replacement == null
        val phrase = target.phrase
        val topic = paragraph.matchEntire(phrase)
        val index = if (topic == null) ordinal.matchEntire(phrase) else null
        val number = index?.groupValues?.get(1)?.let { it.toIntOrNull() ?: ("一二三四五六七八九十".indexOf(it) + 1) }
        val byRow = index?.groupValues?.get(2) == "段"
        val subject = topic?.groupValues?.get(1)?.let(::literal)
        val detail = topic?.groupValues?.get(2) ?: index?.groupValues?.get(3) ?: phrase
        val neighbour = adjacent.matchEntire(detail)
        val anchor = neighbour?.groupValues?.get(1)?.let(::literal)
        val follows = neighbour?.groupValues?.get(2)?.contains('后') == true
        val word = literal(neighbour?.groupValues?.get(3) ?: detail)
        val entireRow = (topic != null || byRow) && detail.isEmpty()
        if ((word.isBlank() && !entireRow) || subject?.isBlank() == true || anchor?.isBlank() == true)
            return hold("请说出完整的定位词")
        if (doc.selectionOnly) return hold("无法确定选区位置，请直接选中原词")
        val partial = !doc.complete && !doc.selected
        if (partial && (topic != null || index != null)) return hold("仅能读取局部，无法核对整段或顺序，请指定相邻原词")
        val from = if (doc.selected) doc.start else 0
        val until = if (doc.selected) doc.end else doc.text.length
        val body = doc.text.substring(from, until)
        val matches = mutableListOf<VoicePatch>()
        fun add(at: Int, old: String) {
            matches += VoicePatch(doc, from + at, old, target.replacement ?: old)
        }
        val lines = rows.findAll(body).filterNot { it.value.isBlank() }
        for ((row, match) in lines.withIndex()) {
            if (byRow && number != row + 1) continue
            val text = match.value
            if (subject != null && !text.contains(subject)) continue
            if (entireRow) {
                add(match.range.first, text)
            } else {
                var at = text.indexOf(word)
                while (at >= 0) {
                    if (anchor == null || adjacentTo(text, at, word.length, anchor, follows)) {
                        add(match.range.first + at, word)
                        if (matches.size > 99) break
                    }
                    at = text.indexOf(word, at + 1)
                }
            }
            if (matches.size > 99) return hold("匹配太多，请补充段落或相邻原词")
        }
        val choices = if (number != null && !byRow) listOfNotNull(matches.getOrNull(number - 1)) else matches
        if (choices.isEmpty()) return hold("没找到相符的位置，请核对段落和相邻原词")
        if (!selecting && choices.any { it.old.length > CORRECTION_LIMIT || (!doc.selected && it.old.length == doc.text.length) })
            return hold("请指定更小的修改范围")
        if (choices.size > 1 || partial) {
            val scope = if (partial) "可见范围" else if (doc.selected) "选区内" else "原文"
            val reason = if (choices.size == 1) "仅可见局部，确认这个位置？请说确认" else "$scope 有 ${choices.size} 处，请说第几处"
            return VoiceResult.Hold(reason, "", choices, selecting = selecting)
        }
        val patch = choices.single()
        if (selecting) return VoiceResult.Select(patch)
        if (patch.old == patch.value) return hold("原文已是这个内容")
        return VoiceResult.Edit(patch)
    }

    private fun adjacentTo(text: String, at: Int, length: Int, anchor: String, follows: Boolean): Boolean {
        if (follows) {
            var end = at
            while (end > 0 && text[end - 1] in separators) end--
            return text.startsWith(anchor, end - anchor.length)
        }
        var start = at + length
        while (start < text.length && text[start] in separators) start++
        return text.startsWith(anchor, start)
    }
}
