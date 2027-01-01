package com.typefree.ime.ime

import kotlinx.coroutines.CompletableDeferred

/** One card, one local decision. Only an index crosses this boundary; the model cannot
 * construct a card, provide an approval token or replace a proposed patch. Not saved. */
class VoiceReview internal constructor(
    internal val phase: Phase,
    internal val speech: String,
    internal val scope: String,
    patches: List<VoicePatch>
) {
    internal enum class Phase { SEND, SEND_AND_EDIT, APPLY, PICK }
    internal class Item(val old: String, val draft: String, val left: String, val right: String, val line: Int)
    internal val items = patches.map { patch ->
        val doc = patch.before
        val from = if (doc.selected) doc.start else 0
        val to = if (doc.selected) doc.end else doc.text.length
        // Context is local display only, never part of the request or the patch.
        Item(patch.old, patch.value,
            doc.text.substring(maxOf(from, patch.at - 14), patch.at).dropWhile(Char::isLowSurrogate),
            doc.text.substring(patch.end, minOf(to, patch.end + 14)).dropLastWhile(Char::isHighSurrogate),
            1 + doc.text.substring(from, patch.at).replace("\r\n", "\n").count { it in "\r\n\u2028\u2029" })
    }
    private val answer = CompletableDeferred<Int>()
    internal fun choose(index: Int): Boolean = index in items.indices && answer.complete(index)
    internal fun dismiss() = answer.complete(-1)
    internal suspend fun await() = answer.await()
}
