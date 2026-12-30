package com.typefree.ime.ime.engine

import com.typefree.ime.ime.flypy.FlypyCandidate

/** Small in-memory tie breaker. Rime owns durable learning and the first choice. */
internal class RecentSelections(private val now: () -> Long = System::nanoTime) {
    // This short-lived boost is separate from Rime's durable frequency model.
    private data class Score(val count: Int, val lastPick: Long) {
        fun at(time: Long): Int {
            val hours = (time - lastPick).coerceAtLeast(0L) / 3_600_000_000_000L
            return count shr hours.coerceAtMost(4L).toInt()
        }
    }
    private val scores = object : LinkedHashMap<Pair<String, String>, Score>(128, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Score>?) = size > 128
    }

    fun record(code: String, word: String) {
        if (word.length !in 1..16 || !word.all { it in '\u3400'..'\u9fff' }) return
        val key = code to word
        val time = now()
        scores[key] = Score(((scores.remove(key)?.at(time) ?: 0) + 1).coerceAtMost(8), time)
    }

    fun rank(code: String, items: List<FlypyCandidate>): List<FlypyCandidate> {
        if (items.size < 2) return items
        val seen = HashSet<String>(items.size * 4 / 3 + 1)
        var filtered: ArrayList<FlypyCandidate>? = null
        for (i in items.indices) {
            if (seen.add(items[i].text)) filtered?.add(items[i])
            else if (filtered == null) filtered = ArrayList(items.subList(0, i))
        }
        val unique = filtered ?: items
        if (unique.size < 3 || scores.isEmpty()) return unique
        val end = minOf(12, unique.size)
        val time = now()
        // Stable insertion into a bounded window; copy the page only for a real move.
        val weights = IntArray(end)
        var ordered: MutableList<FlypyCandidate>? = null
        for (i in 1 until end) {
            val score = scores[code to unique[i].text]?.at(time) ?: continue
            if (score < 2) continue
            var position = i
            while (position > 1 && weights[position - 1] < score) {
                weights[position] = weights[position - 1]
                position--
            }
            weights[position] = score
            if (position == i) continue
            val result = ordered ?: unique.toMutableList().also { ordered = it }
            for (j in i downTo position + 1) result[j] = result[j - 1]
            result[position] = unique[i]
        }
        return ordered ?: unique
    }

    fun clear() = scores.clear()
}
