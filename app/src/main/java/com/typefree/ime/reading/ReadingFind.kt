package com.typefree.ime.reading

/** Literal search within the current, explicitly shared text. Not a command on the source app. */
internal object ReadingFind {
    fun supports(source: Source) = source == Source.SHARE || source == Source.SELECTION

    private val prefix = Regex(
        "(?:请帮我|麻烦帮我|请|帮我|麻烦)?在(?:当前|这篇|这段|分享的|选中的)?" +
            "(?:材料|正文|文章|选文|文字)(?:里|中)[，,]?[ \\t　]*" +
            "(找一下|找找|查找|搜索|定位到|找)([：:]?)[ \\t　]*"
    )
    private val quotes = mapOf('“' to '”', '‘' to '’', '「' to '」', '『' to '』', '"' to '"', '\'' to '\'')
    private val bare = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N} _　-]*")
    // After unseparated 找, these are verbal complements, not the start of a term.
    // Require a whole complement so terms like 到期日 and 出货日期 stay usable.
    private val findComplement = Regex("^(?:[不得][到着出]|[到着][了过]|出(?:来|了|过))")
    private val otherIntent = Regex(
        "然后|并且|顺便|再帮我|(?:再|并|不要|不用|别)(?:复制|总结|整理|删|改|替换|选中)|" +
            "(?:再|并)(?:帮我)?(?:告诉我|解释|分析)|" +
            "(?:吗|呢|吧|是不是|在哪里|在哪|什么|哪些|哪个|哪儿|怎么找|好不好|行不行)$"
    )
    private const val QUERY_LIMIT = 64

    fun query(final: String): String? {
        if (final.length !in 1..120) return null
        val line = final.trim().trimEnd('。', '！', '!', '.').trimEnd()
        val request = prefix.matchAt(line, 0) ?: return null
        val tail = line.substring(request.range.last + 1).trim()
        if (tail.isEmpty()) return null
        val closing = quotes[tail.first()]
        val term = if (closing != null) {
            if (tail.length < 3 || tail.last() != closing) return null
            tail.substring(1, tail.lastIndex).trim().takeUnless { closing in it } ?: return null
        } else {
            val (verb, separator) = request.destructured
            if (verb == "找" && separator.isEmpty() && findComplement.containsMatchIn(tail)) return null
            tail.takeIf { bare.matches(it) && !otherIntent.containsMatchIn(it) } ?: return null
        }
        return term.takeIf { it.length in 1..QUERY_LIMIT && it.none { ch -> ch.isISOControl() || ch == '\u2028' || ch == '\u2029' } }
    }

    /** Non-overlapping matches in reading order, using the original UTF-16 offsets. */
    fun matches(text: String, term: String): List<IntRange> {
        if (term.isEmpty()) return emptyList()
        return buildList {
            var from = 0
            while (from < text.length) {
                val start = text.indexOf(term, startIndex = from, ignoreCase = true)
                if (start < 0) break
                from = start + term.length
                add(start until from)
            }
        }
    }

    /** Enough original context to review a hit without scrolling the navigation away. */
    fun excerpt(text: String, hit: IntRange): IntRange {
        val breaks = "。！？!?；;\r\n"
        var first = hit.first
        var end = hit.last + 1
        while (first > 0 && hit.first - first < 80 && text[first - 1] !in breaks) first--
        while (end < text.length && end - hit.last <= 80) {
            if (text[end] == '\r' || text[end] == '\n') break
            if (text[end++] in breaks) break
        }
        if (first > 0 && text[first].isLowSurrogate() && text[first - 1].isHighSurrogate()) first--
        if (end < text.length && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end++
        return first until end
    }
}

internal class ReadingFindSelection(private val hits: List<IntRange>) {
    var index = 0
        private set
    val count get() = hits.size
    val hit get() = hits.getOrNull(index)
    val hasPrevious get() = index > 0
    val hasNext get() = index < hits.lastIndex

    fun previous(): Boolean {
        if (!hasPrevious) return false
        index--
        return true
    }

    fun next(): Boolean {
        if (!hasNext) return false
        index++
        return true
    }
}
