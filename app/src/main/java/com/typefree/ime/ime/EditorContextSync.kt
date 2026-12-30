package com.typefree.ime.ime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Distinguish an in-place Android restart from a new target, even if the window stays open. */
internal data class EditorTarget(val pkg: String, val field: Int, val privateMode: Boolean, val password: Boolean) {
    fun continues(previous: EditorTarget?, restarting: Boolean) = restarting && pkg.isNotBlank() && this == previous
}

/** Throttle only the optional toolbar draft preview. Actual edits and explicit reads remain synchronous. */
internal class EditorContextSync(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val refresh: () -> Unit
) {
    private var pending: Job? = null
    private var lastRead: Long? = null

    fun cancel() {
        pending?.cancel()
        pending = null
        lastRead = null
    }

    fun immediate() {
        cancel()
        lastRead = nowMs()
        refresh()
    }

    fun request() {
        if (pending != null) return
        val previous = lastRead ?: return immediate()
        val remaining = 180L - (nowMs() - previous)
        if (remaining <= 0L) return immediate()
        pending = scope.launch {
            delay(remaining)
            pending = null
            lastRead = nowMs()
            refresh()
        }
    }
}
