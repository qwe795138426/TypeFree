package com.typefree.ime.ime

/** A two-sided punctuation command is not an open-ended rewrite. Resolve both literal
 * anchors locally. Only a short sentence particle may intervene; never consume it. */
internal object BoundarySpeech {
    private val marks = mapOf("逗号" to "，", "句号" to "。", "顿号" to "、", "分号" to "；", "冒号" to "：")
    private const val WORD = "[\\p{L}\\p{N}]{1,24}"
    private val suffix = Regex("(?:请|麻烦)?(?:帮我)?在($WORD)(?:和|与|跟)($WORD)之间(?:添加|加上|加|插入|补上|补)(?:一个|个)?(${marks.keys.joinToString("|")})$")
    private val reported = Regex("(?:说|原话|引用|例句|举例|例如|比如|假如|如果|转述|听写|不要|不能|能否|怎么|是不是|要不要|写着)[^。！？!?\\n]*$|[：:‘“「『\"]\\s*$")
    private val gap = Regex("[吧啊呀嘛呢哦啦吗]?[ \\t]*([，,。；;：:、]?)")

    fun preserve(raw: String) = raw.contains("之间") && marks.keys.any { raw.contains(it) }

    fun resolve(raw: String, doc: VoiceDocument?): VoiceResult? {
        if (!preserve(raw)) return null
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
