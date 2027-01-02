package com.typefree.ime.ime

import android.view.inputmethod.InputConnection

/** Field-local negative evidence only. A collision may withhold attribution, never grant it.
 * No text/connection survives here. Keep the four most recent unresolved insert signatures. */
internal class UnresolvedInserts {
    private val pending = ArrayDeque<Int>()
    fun reserve(patch: VoicePatch): Boolean {
        val key = patch.hashCode()
        val overlap = pending.remove(key)
        pending.addLast(key)
        if (pending.size > 4) pending.removeFirst()
        return overlap
    }
    fun confirmed(patch: VoicePatch) { pending.remove(patch.hashCode()) }
    fun clear() = pending.clear()
}

/** Remove stale voice capabilities, not user history. Never expose a length-only undo
 * through a removed voice marker: it could delete the still-present spoken text. */
internal class VoiceUndoFence {
    private var blocked = java.lang.ref.WeakReference<UndoSnapshot?>(null)
    fun retire(newestFirst: MutableList<UndoSnapshot>) {
        val first = newestFirst.indexOfFirst { it.verifiedVoiceOnly }
        if (first < 0) return
        blocked = java.lang.ref.WeakReference<UndoSnapshot?>(newestFirst.drop(first).firstOrNull { !it.verifiedVoiceOnly })
        newestFirst.removeAll { it.verifiedVoiceOnly }
    }
    fun top(newestFirst: List<UndoSnapshot>) = newestFirst.firstOrNull()?.takeUnless { it === blocked.get() }
}

/** One recording's collapsed, absolute caret. IME thread only. No retained connection. */
internal class VoiceInsert(private val before: VoiceDocument, private val history: UnresolvedInserts) {
    enum class Result { NOT_ATTEMPTED, ATTEMPTED_UNKNOWN, VERIFIED_APPLIED }

    private var result = Result.NOT_ATTEMPTED
    private var caret = before.offset + before.start
    private var expectedCaret: Int? = null
    private var deadline = 0L
    private var retired = false
    private var ambiguous = false
    fun retire() { retired = true }

    // Moving away and back must not resurrect this revision. Allow only the expected
    // advance from our own IPC; a selection callback alone is never proof of a write.
    fun selection(range: IntRange?, composing: Boolean) {
        if (composing || range == null || range.first != range.last ||
            (range.first != caret && range.first != expectedCaret)) retire()
        else caret = range.first
    }

    fun attempt(ic: InputConnection, patch: VoicePatch, current: () -> Boolean): Result {
        if (retired || result != Result.NOT_ATTEMPTED || patch.before != before ||
            !before.valid() || before.selectionOnly || before.start < 0 || before.selected ||
            patch.at != before.start || patch.old.isNotEmpty() || patch.value.isEmpty() ||
            !patch.after.valid() || !current()) return result
        fun valid() = !retired && current()
        if (VoiceDocument.read(ic, ::valid) != before || !valid()) return result
        ic.tryBatch {
            // Preserve both in-batch preconditions. No setSelection or rollback for insertion.
            if (VoiceDocument.read(ic, ::valid) != before || VoiceDocument.read(ic, ::valid) != before ||
                !valid()) return@tryBatch false
            expectedCaret = caret + patch.value.length
            ambiguous = history.reserve(patch)
            result = Result.ATTEMPTED_UNKNOWN // before IPC, including false/throw/throw-on-end
            commitText(patch.value, 1)
        }
        if (result == Result.NOT_ATTEMPTED) return result
        deadline = System.nanoTime() + 220_000_000L
        return reconcile(ic, patch, current)
    }

    fun canObserve() = !retired && result == Result.ATTEMPTED_UNKNOWN && System.nanoTime() - deadline < 0

    /** Read only after endBatchEdit. A stale original or unavailable window may settle;
     * a different revision, offset or caret ends observation permanently. */
    fun reconcile(ic: InputConnection, patch: VoicePatch, current: () -> Boolean): Result {
        fun valid() = canObserve() && current()
        if (!valid()) return result
        val live = VoiceDocument.read(ic, ::valid)
        // A late earlier write and this attempt could produce the very same document.
        if (!valid() || ambiguous) retire()
        else if (live == patch.after) {
            history.confirmed(patch)
            result = Result.VERIFIED_APPLIED
        } else if (live != null && live != before) retire()
        return result
    }
}
