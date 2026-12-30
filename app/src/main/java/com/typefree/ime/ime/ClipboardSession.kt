package com.typefree.ime.ime

import android.content.ClipboardManager
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.HistoryRetention
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The clipboard history owns retained text. This controller only keeps a timestamp and entry ID. */
internal class ClipboardSession(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ImeUiState>,
    private val repository: AppRepository,
    private val visible: () -> Boolean,
    private val read: suspend () -> Sample?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis
) {
    class Sample(val text: String, val timestamp: Long)

    companion object {
        /** Automatic reads do not resolve URIs or intents, and check sensitive flags before text. */
        fun readPlainText(manager: ClipboardManager?): Sample? {
            val clip = manager?.primaryClip ?: return null
            val description = clip.description
            if (clip.itemCount == 0 || description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) return null
            val text = clip.getItemAt(0).text ?: return null
            if (text.length !in 1..16_384) return null
            return Sample(text.toString(), description.timestamp)
        }
    }

    private var sync: Job? = null
    private var expiry: Job? = null
    private var lastSuggestedTime = 0L
    private var observedTime = 0L
    private var observedId: String? = null

    private fun eligible(token: Int): Boolean {
        val current = state.value
        val settings = repository.settings.value
        return token == current.inputSessionToken && !current.isIncognitoMode && !settings.manualIncognitoMode &&
            !ImeLogic.isPasswordEditorInputType(current.currentInputType) && settings.clipboardEnabled &&
            settings.clipboardRetention != HistoryRetention.NEVER
    }

    fun onSettingsChanged(settings: AppSettings) {
        if (!settings.clipboardEnabled || settings.clipboardRetention == HistoryRetention.NEVER || settings.manualIncognitoMode) {
            clear()
        } else if (!settings.clipboardQuickPasteSuggestion) dismiss()
    }

    private fun dismiss() {
        expiry?.cancel()
        expiry = null
        state.update { if (it.freshClipboardBannerItem == null) it else it.copy(freshClipboardBannerItem = null) }
    }

    fun clear() {
        sync?.cancel()
        sync = null
        dismiss()
    }

    fun request(allowBanner: Boolean): Job? {
        val token = state.value.inputSessionToken
        if (!eligible(token)) {
            clear()
            return null
        }
        sync?.cancel()
        val previousId = observedId
        val previousTime = observedTime
        val task = scope.launch {
            val saved = withContext(io) {
                if (!eligible(token)) return@withContext null
                val sample = try { read() } catch (_: RuntimeException) { null } ?: return@withContext null
                ensureActive()
                val text = sample.text.trim()
                if (text.isEmpty() || text.length > 16_384 || QuickPastePolicy.sensitive(text)) return@withContext null
                ensureActive()
                if (!eligible(token)) return@withContext null
                val entry = if (previousId != null && previousTime == sample.timestamp) {
                    // Do not restore a deleted entry just because the IME was reopened.
                    val existing = repository.clipboardItems.value.firstOrNull { it.id == previousId } ?: return@withContext null
                    if (existing.text.trim() == text) existing else repository.recordClipboardText(sample.text)
                } else repository.recordClipboardText(sample.text)
                entry?.let { it to sample.timestamp }
            }
            ensureActive()
            if (saved == null || !eligible(token)) {
                dismiss()
                return@launch
            }
            val (entry, copiedAt) = saved
            observedTime = copiedAt
            observedId = entry.id
            if (copiedAt != lastSuggestedTime || copiedAt == 0L) dismiss()
            val remaining = QuickPastePolicy.remainingMs(copiedAt, clock())
            val current = state.value
            if (!allowBanner || remaining == 0L || copiedAt == lastSuggestedTime || !visible() ||
                current.isClipboardOpen || current.isAiInlineInputActive || !repository.settings.value.clipboardQuickPasteSuggestion) return@launch
            lastSuggestedTime = copiedAt
            expiry?.cancel()
            state.update { it.copy(freshClipboardBannerItem = entry) }
            expiry = scope.launch {
                delay(remaining)
                state.update { if (it.freshClipboardBannerItem?.id == entry.id) it.copy(freshClipboardBannerItem = null) else it }
            }
        }
        sync = task
        return task
    }
}
