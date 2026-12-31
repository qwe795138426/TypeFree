package com.typefree.ime.ime

/** Local punctuation edits: insert between verified literal anchors or remove a named mark
 * within the current sentence. Neither operation delegates document edits to a model. */
internal object BoundarySpeech {
    private val marks = mapOf("逗号" to "，", "句号" to "。", "顿号" to "、", "分号" to "；", "冒号" to "：")
    private const val WORD = "[\\p{L}\\p{N}]{1,24}"
    private val suffix = Regex("(?:请|麻烦)?(?:帮我)?在($WORD)(?:和|与|跟)($WORD)之间(?:添加|加上|加|插入|补上|补)(?:一个|个)?(${marks.keys.joinToString("|")})$")
    private val reported = Regex("(?:说|原话|引用|例句|举例|例如|比如|假如|如果|转述|听写|不要|不能|能否|怎么|是不是|要不要|写着)[^。！？!?\\n]*$|[：:‘“「『\"]\\s*$")
    private val gap = Regex("[吧啊呀嘛呢哦啦吗]?[ \\t]*([，,。；;：:、]?)")

    private val markNames = marks.keys.joinToString("|")
    private const val REMOVE = "(?:(?:删掉|删除|去掉|删去)(?:一下)?|删一下)"
    private const val DEMONSTRATIVE = "[这那][个处]"
    private const val MARK_REFERENCE = "(?:(?:刚才|刚刚)(?:的(?:$DEMONSTRATIVE)?|$DEMONSTRATIVE)|$DEMONSTRATIVE)?"
    // A request softener is allowed only after a whole, named-mark imperative.
    // In particular this does not accept questions (吗/？) or trailing prose.
    private val removal = Regex("(?:请|麻烦)?(?:帮我)?(?:(?:把|将)$MARK_REFERENCE($markNames)$REMOVE|$REMOVE$MARK_REFERENCE($markNames))吧?$")
    // Perfective 了 alone is not a boundary (e.g. 商量了把逗号删掉). An independent
    // acknowledgement or a sentence-final particle can close a clause without ASR punctuation.
    private val acknowledgement = Regex("(?:知道|明白|收到|了解|听懂|记住)了$")
    private val quotes = mapOf('“' to '”', '‘' to '’', '「' to '」', '『' to '』', '"' to '"')
    private val alternates = mapOf("逗号" to ',', "句号" to '.', "分号" to ';', "冒号" to ':')
    private data class Removal(val name: String, val spoken: String)

    private fun openQuote(text: String): Boolean {
        val closes = ArrayDeque<Char>()
        for (ch in text) {
            if (closes.lastOrNull() == ch) closes.removeLast()
            else quotes[ch]?.let(closes::addLast)
        }
        return closes.isNotEmpty()
    }

    private fun isSentenceEnd(text: String, index: Int): Boolean = text[index] in "。！？!?；;\r\n" ||
        (text[index] == '.' && text.getOrNull(index + 1)?.isWhitespace() != false)

    /** The caret immediately after a terminator still refers to the sentence just entered. */
    private fun sentence(text: String, caret: Int): IntRange {
        var pivot = caret
        while (pivot > 0 && (text[pivot - 1].isWhitespace() || isSentenceEnd(text, pivot - 1))) pivot--
        var start = pivot
        while (start > 0 && !isSentenceEnd(text, start - 1)) start--
        var end = pivot
        while (end < text.length && !isSentenceEnd(text, end)) end++
        if (end < text.length) end++
        return start until end
    }

    private fun matchesMark(text: String, index: Int, name: String): Boolean {
        val ch = text[index]
        if (ch == marks.getValue(name).single()) return true
        if (ch != alternates[name]) return false
        // Do not interpret the punctuation inside a decimal or abbreviation as a sentence stop.
        return name != "句号" || isSentenceEnd(text, index)
    }

    private fun parseRemoval(raw: String): Removal? {
        val line = CorrectionGrammar.clean(raw)
        val command = removal.find(line) ?: return null
        val name = command.groupValues[1].ifEmpty { command.groupValues[2] }
        val prefix = line.take(command.range.first).trimEnd(' ', '\t')
        if (prefix.isEmpty()) return Removal(name, "")
        if (reported.containsMatchIn(prefix) || openQuote(prefix)) return null
        val spoken = prefix.trimEnd(' ', '\t', '，', ',')
        if (spoken.none { it.isLetterOrDigit() }) return null
        if (removal.matches(CorrectionGrammar.clean(spoken))) return null // two instructions, not a dictated prefix
        if (!isSentenceEnd(prefix, prefix.lastIndex)) {
            // A comma or no separator is not enough on its own: require both a
            // recognizably closed clause and a target in that same clause.
            val closed = spoken.last() in "吧啊呀嘛呢哦啦" || acknowledgement.containsMatchIn(spoken)
            if (!closed || sentence(spoken, spoken.length).none { matchesMark(spoken, it, name) }) return null
        }
        return Removal(name, spoken)
    }

    private fun remove(command: Removal, doc: VoiceDocument?, recent: VoicePatch?): VoiceResult {
        val (name, spoken) = command
        val mixed = spoken.isNotEmpty()
        fun hold(reason: String) = VoiceResult.Hold(reason, spoken)
        val text = if (mixed) spoken else doc?.text ?: return hold("未能核对原文，标点未改动")
        val scope = when {
            mixed -> sentence(text, text.length)
            doc?.selected == true -> doc.start until doc.end
            recent != null -> recent.at until recent.end
            doc != null && doc.start >= 0 -> sentence(text, doc.start)
            else -> return hold("未能核对当前句，标点未改动")
        }
        val points = scope.filter { matchesMark(text, it, name) }
        if (points.isEmpty()) return if (mixed) VoiceResult.Insert(spoken) else hold("当前范围没有$name")
        fun corrected(at: Int) = text.removeRange(at, at + 1)
        if (mixed && points.size == 1) return VoiceResult.Insert(corrected(points.single()), spoken)
        if (doc == null || doc.selectionOnly || (mixed && (doc.start < 0 || doc.selected || text.length > CORRECTION_LIMIT)))
            return hold("未能核对修改位置，标点未改动")
        if (points.size > 9) return hold("当前范围内${name}太多，请说清要改的位置")
        val patches = points.map { at ->
            if (mixed) VoicePatch(doc, doc.start, "", corrected(at)) else VoicePatch(doc, at, text[at].toString(), "")
        }
        if (patches.size > 1) return VoiceResult.Hold("有 ${patches.size} 个$name，请说第几处", spoken, patches, mixedSpeech = mixed)
        if (!doc.complete && !doc.selected && recent == null && (scope.first == 0 || scope.last == text.lastIndex))
            return VoiceResult.Hold("只读到部分原文，删除可见的$name？请说确认", "", patches)
        return VoiceResult.Edit(patches.single())
    }

    private fun preservesInsertion(raw: String) = raw.contains("之间") && marks.keys.any { raw.contains(it) }
    fun preserve(raw: String) = preservesInsertion(raw) || parseRemoval(raw) != null

    /** Null is ordinary speech; empty means the final contains only the command. */
    fun dictatedBeforeRemoval(raw: String): String? = if (VoiceSemantics.literal(raw)) null else parseRemoval(raw)?.spoken

    fun resolve(raw: String, doc: VoiceDocument?, recent: () -> VoicePatch? = { null }): VoiceResult? {
        parseRemoval(raw)?.let { return remove(it, doc, if (it.spoken.isEmpty()) recent() else null) }
        if (!preservesInsertion(raw)) return null
        val line = CorrectionGrammar.clean(raw)
        val command = suffix.find(line) ?: return VoiceResult.Insert(raw)
        val prefix = line.take(command.range.first).trimEnd()
        if (reported.containsMatchIn(prefix)) return VoiceResult.Insert(raw)
        val (left, right, name) = command.destructured
        val mark = marks.getValue(name)
        val spoken = prefix.trimEnd('，', ',', ' ', '；', ';')
        val mixed = spoken.isNotEmpty()
        if (mixed && prefix.last() !in "。，,！!？?；;" && !spoken.contains(left)) return VoiceResult.Insert(raw)
        fun hold(reason: String) = VoiceResult.Hold(reason, spoken)
        val from = if (!mixed && doc?.selected == true) doc.start else 0
        val text = when {
            mixed -> spoken
            doc == null -> return hold("读不到原文，请选中两侧文字再说")
            doc.selected -> doc.text.substring(doc.start, doc.end)
            else -> doc.text
        }
        val points = mutableListOf<Pair<Int, String>>()
        for (i in text.indices) {
            if (!text.startsWith(left, i)) continue
            val end = i + left.length
            // Prefer direct adjacency if the right anchor itself begins with a particle.
            val between = if (text.startsWith(right, end)) "" else gap.matchAt(text, end)?.value ?: continue
            if (!text.startsWith(right, end + between.length)) continue
            val existing = between.takeLastWhile { it in "，,。；;：:、" }
            points += (end + between.length - existing.length) to existing
            if (points.size > 99) return hold("匹配太多，请说更长的两侧原词")
        }
        if (points.isEmpty()) return hold("没找到相邻的「$left」和「$right」，请核对原词")
        if (points.any { it.second.isNotEmpty() && it.second != mark && !(mark == "，" && it.second == ",") })
            return hold("两处原词间已有其他标点，请说明要替换的标点")
        fun corrected(at: Int) = text.replaceRange(at, at, mark)
        if (mixed && points.size == 1) {
            val (at, existing) = points.single()
            return if (existing.isEmpty()) VoiceResult.Insert(corrected(at), spoken) else VoiceResult.Insert(spoken)
        }
        if (doc == null || (mixed && (doc.start < 0 || doc.selected))) return hold("有多处匹配，请指明位置")
        if (doc.selectionOnly) return hold("读不到选区位置，请将光标移到正文后重试")
        if (mixed && text.length > CORRECTION_LIMIT) return hold("请缩短口述或分别说出两侧原词")
        val choices = points.map { (at, existing) ->
            if (mixed) VoicePatch(doc, doc.start, "", if (existing.isEmpty()) corrected(at) else spoken)
            else VoicePatch(doc, from + at, "", if (existing.isEmpty()) mark else "")
        }
        if (choices.size > 1) {
            val scope = if (mixed) "本次口述" else if (!doc.complete && !doc.selected) "可见范围" else "原文"
            return VoiceResult.Hold("$scope 有 ${choices.size} 处，请说第几处", spoken, choices, mixedSpeech = mixed)
        }
        val patch = choices.single()
        if (patch.value.isEmpty()) return hold("这里已有$name")
        if (!doc.complete && !doc.selected) return VoiceResult.Hold("仅可见局部，在「$right」前加$name？请说确认", "", choices)
        return VoiceResult.Edit(patch)
    }
}
