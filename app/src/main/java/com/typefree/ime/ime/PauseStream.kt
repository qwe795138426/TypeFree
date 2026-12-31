package com.typefree.ime.ime

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** A tap reuses the normal recorder's PCM tap and complete retry WAV. For non-streaming
 * ASR, recognize paused clauses in order. Only the recording owner publishes one final.
 * A hold, no pause, overload or failure falls back to the untouched full WAV. */
internal class PauseStream(
    private val threshold: Double,
    private val recognize: suspend (ByteArray) -> String,
    private val preview: (String) -> Unit
) {
    private val vad = PauseSegmenter(threshold, minimumFrames = 1)
    private val queue = Channel<ByteArray>(2)
    private var consumer: Deferred<String?>? = null
    @Volatile private var failed = false
    private var emitted = false

    // Called only by the recorder worker, until stopRecording has joined it.
    fun frame(pcm: ByteArray) {
        if (failed) return
        val segment = vad.accept(pcm) ?: return
        emitted = true
        if (!queue.trySend(segment).isSuccess) failed = true
    }

    fun handsFree(scope: CoroutineScope) {
        if (failed || consumer != null) return
        consumer = scope.async {
            var result = ""
            try {
                consumeUtterances(queue, recognize = { pcm ->
                    check(!failed)
                    withTimeoutOrNull(30_000) { recognize(pcm) }?.trim()?.takeIf { it.isNotBlank() }
                        ?: error("ASR segment unavailable")
                }) { text ->
                    check(!failed)
                    result += SegmentJoin.between(result, text) + text
                    preview(result)
                }
                result.takeIf { !failed && it.isNotBlank() }
            } catch (_: Exception) {
                failed = true
                currentCoroutineContext().ensureActive()
                null
            }
        }
    }

    suspend fun finish(): String? {
        if (!emitted || failed || consumer == null) { cancel(); return null }
        vad.finish()?.let { if (!queue.trySend(it).isSuccess) failed = true }
        queue.close()
        return try { consumer?.await() } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    fun cancel() {
        failed = true
        queue.cancel()
        consumer?.cancel()
    }
}
