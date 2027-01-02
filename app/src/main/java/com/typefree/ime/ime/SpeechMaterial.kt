package com.typefree.ime.ime

internal enum class PriorSpeechScope {
    NONE, UNRESOLVED, SENTENCE, PARAGRAPH, TURN,
    SINGLE // unspecified prior dictation: only if the sentence and turn coincide
}

/** Address resolution only. A selection or verified previous turn is an upper bound,
 * never evidence of an instruction or permission to disclose it. */
internal class SpeechMaterial(
    private val doc: VoiceDocument,
    private val previous: VoicePatch?,
    val recent: VoicePatch?,
    private val scope: PriorSpeechScope
) {
    private val selected = if (doc.selected && !doc.selectionOnly) VoicePatch(doc, doc.start,
        doc.text.substring(doc.start, doc.end), "") else null
    private val upper = if (doc.selected) selected else previous
    private val sentence = if (doc.selected) selected?.let(::lastSentence) else recent
    // Full readback proves an address, never the breadth of a grant. Only an explicit
    // turn (or the separate selection route) admits relative sub-addresses. Otherwise
    // both the capability list and the resolver use the same exact-span allowlist.
    private val relativeUnits = if (doc.selected) scope == PriorSpeechScope.NONE
        else scope == PriorSpeechScope.TURN && previous != null
    private val bound = when (scope) {
        PriorSpeechScope.SENTENCE -> sentence
        PriorSpeechScope.PARAGRAPH -> upper?.let { part(it, "paragraph", "last") }
        PriorSpeechScope.SINGLE -> sentence?.takeIf { it == previous }
        PriorSpeechScope.NONE, PriorSpeechScope.UNRESOLVED, PriorSpeechScope.TURN -> null
    }
    private val boundScopes = buildMap {
        val span = bound ?: return@buildMap
        if (scope == PriorSpeechScope.SENTENCE || span == sentence) put("sentence", span)
        if (scope == PriorSpeechScope.PARAGRAPH) put("paragraph:last", span)
        if (doc.selected && span == selected) put("selection", span)
        if (!doc.selected && span == previous) put("previous", span)
    }

    // Only capability names, not content, counts, offsets, or a model-supplied address.
    fun available(): List<String> = when {
        !relativeUnits -> boundScopes.keys.map { it.substringBefore(':') }
        selected != null -> listOf("selection", "line", "paragraph", "sentence")
        previous != null -> listOf("previous", "line", "paragraph", "sentence")
        else -> emptyList()
    }

    fun resolve(id: String): VoicePatch? {
        val patch = (if (!relativeUnits) boundScopes[id] else when (id) {
            "selection" -> selected
            "previous" -> if (!doc.selected) previous else null
            "sentence" -> sentence
            else -> {
                val unit = id.substringBefore(':')
                if (unit !in setOf("line", "paragraph")) return null
                part(upper ?: return null, unit, id.substringAfter(':', ""))
            }
        }) ?: return null
        return patch.takeIf { it.before == doc && it.old.isNotBlank() && it.old.length <= CORRECTION_LIMIT &&
            doc.text.startsWith(it.old, it.at) && (!doc.selected || (it.at >= doc.start && it.end <= doc.end)) }
    }

    fun whole(patch: VoicePatch) = patch == upper || (upper == null && patch == recent)

    // Every occurrence is local, relative to the verified window. Never walk out of a
    // selection to find a more convenient match, even if only one elsewhere exists.
    fun matches(old: String, value: String): List<VoicePatch> {
        if (doc.selectionOnly || (!doc.selected && !doc.complete) || old.isBlank() || old.length > CORRECTION_LIMIT) return emptyList()
        // A relative source names an address, not a literal old/new pair. Even an
        // exact occurrence of its name in that sentence is not a document command.
        if (scope != PriorSpeechScope.NONE) return emptyList()
        val text = selected?.old ?: doc.text
        val start = selected?.at ?: 0
        return generateSequence(text.indexOf(old)) { text.indexOf(old, it + 1) }.takeWhile { it >= 0 }.take(100)
            .map { VoicePatch(doc, start + it, old, value) }.toList()
    }

    private fun part(base: VoicePatch, unit: String, position: String): VoicePatch? {
        val spans = mutableListOf<IntRange>()
        var end = 0
        for (m in rows.findAll(base.old)) {
            val gap = base.old.substring(end, m.range.first).replace("\r\n", "\n")
            // Empty hard lines make ordinal numbering ambiguous; never count a wrapped row.
            if (unit == "line" && (m.value.isBlank() || gap.length != (if (spans.isEmpty()) 0 else 1))) return null
            if (m.value.isBlank()) continue
            if (unit == "paragraph" && spans.isNotEmpty() && gap.length == 1)
                spans[spans.lastIndex] = spans.last().first..m.range.last
            else spans += m.range
            end = m.range.last + 1
        }
        if (spans.isEmpty() || (unit == "line" && end != base.old.length)) return null
        val index = when (position) {
            "first" -> 0
            "last" -> spans.lastIndex
            "middle" -> if (spans.size > 1 && spans.size % 2 == 1) spans.size / 2 else return null
            else -> (position.toIntOrNull()?.takeIf { it > 0 && it.toString() == position } ?: return null) - 1
        }
        val span = spans.getOrNull(index) ?: return null
        return base.copy(at = base.at + span.first, old = base.old.substring(span))
    }

    companion object {
        private val rows = Regex("[^\\r\\n\\u2028\\u2029]+")
        fun lastSentence(patch: VoicePatch): VoicePatch? {
            val text = patch.old
            val end = text.trimEnd().length
            var i = end - 1
            while (i >= 0 && text[i] in "。！？!?.…”’」』\"") i--
            if (i < 0) return null
            while (i >= 0) {
                val decimal = text[i] == '.' && i > 0 && text[i - 1].isDigit() && text.getOrNull(i + 1)?.isDigit() == true
                if (text[i] in "。！？!?.\n\r\u2028\u2029" && !decimal) break
                i--
            }
            var start = i + 1
            while (start < end && text[start].isWhitespace()) start++
            if (end - start !in 1..CORRECTION_LIMIT) return null
            return patch.copy(at = patch.at + start, old = text.substring(start, end))
        }
    }
}
