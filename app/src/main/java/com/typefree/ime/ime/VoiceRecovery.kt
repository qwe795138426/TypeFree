package com.typefree.ime.ime

import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.VoiceIntentMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile

/** A file's existence alone is never permission to replay it. Only failed IME requests get a ticket. */
internal class VoiceRecovery {
    class Ticket(
        val file: File, val token: Int, val intent: VoiceIntentMode, val language: String?,
        val selection: String, val draft: String, val bytes: Long, val modified: Long
    )

    private var pending: Ticket? = null

    fun clear() {
        val old = pending
        pending = null
        old?.file?.let { runCatching { it.delete() } }
    }

    private fun allowed(state: ImeUiState, manualPrivate: Boolean) =
        !manualPrivate && !state.isIncognitoMode && !ImeLogic.isPasswordEditorInputType(state.currentInputType)

    fun rememberFailure(
        file: File, state: ImeUiState, manualPrivate: Boolean, intent: VoiceIntentMode,
        language: String?, selection: String, draft: String
    ): Boolean {
        if (pending?.file != file) clear()
        pending = null
        if (!allowed(state, manualPrivate) || !completeWav(file)) {
            runCatching { file.delete() }
            return false
        }
        pending = Ticket(file, state.inputSessionToken, intent, language, selection,
            if (intent == VoiceIntentMode.HELP_ME_WRITE) draft else "", file.length(), file.lastModified())
        return true
    }

    fun current(state: ImeUiState, manualPrivate: Boolean): Ticket? {
        val ticket = pending ?: return null
        if (!allowed(state, manualPrivate) || ticket.token != state.inputSessionToken ||
            ticket.file.length() != ticket.bytes || ticket.file.lastModified() != ticket.modified) {
            clear()
            return null
        }
        return ticket
    }

    fun forRetry(state: ImeUiState, manualPrivate: Boolean, selection: String, draft: String): Ticket? {
        val ticket = current(state, manualPrivate) ?: return null
        if (ticket.selection != selection ||
            (ticket.intent == VoiceIntentMode.HELP_ME_WRITE && ticket.draft != draft) || !completeWav(ticket.file)) {
            clear()
            return null
        }
        // The pipeline now owns the file. Another retry needs a new failure.
        pending = null
        return ticket
    }

    /** The recorder writes a canonical mono PCM16 header only after a sufficiently long capture. */
    private fun completeWav(file: File): Boolean = try {
        val length = file.length() - 44L
        length in (WavAudioRecorder.SAMPLE_RATE * 2L / 5)..Int.MAX_VALUE.toLong() && length % 2L == 0L &&
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(44)
                input.readFully(header)
                header.contentEquals(WavAudioRecorder.buildWavHeader(length.toInt(), WavAudioRecorder.SAMPLE_RATE, 1, 16))
            }
    } catch (_: Exception) { false }
}

/** External providers may throw instead of returning Result.failure. Never swallow owner cancellation. */
internal suspend fun <T> voiceStep(block: suspend () -> Result<T>): Result<T> {
    val result = try { block() } catch (e: Exception) { Result.failure(e) }
    currentCoroutineContext().ensureActive()
    return result
}
