package com.typefree.ime.ime

import android.text.InputType
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InMemoryKeyValueStore
import com.typefree.ime.data.JvmAesGcmCipher
import com.typefree.ime.data.SecretVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ClipboardSessionTest {
    private val state = MutableStateFlow(ImeUiState(currentInputType = InputType.TYPE_CLASS_TEXT))
    private val repo = AppRepository(
        appContext = null, publicStore = InMemoryKeyValueStore(),
        secretVault = SecretVault(store = InMemoryKeyValueStore(), cipher = JvmAesGcmCipher())
    )

    @Test fun privateAndDisabledEditorsNeverStartReading() = runBlocking {
        var reads = 0
        val sync = ClipboardSession(this, state, repo, { true }, { reads++; null }, Dispatchers.Unconfined)
        state.value = state.value.copy(isIncognitoMode = true)
        assertNull(sync.request(true))
        state.value = state.value.copy(isIncognitoMode = false,
            currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        assertNull(sync.request(true))
        state.value = ImeUiState(currentInputType = InputType.TYPE_CLASS_TEXT)
        repo.updateSettings { it.copy(clipboardRetention = HistoryRetention.NEVER) }
        assertNull(sync.request(true))
        repo.updateSettings { it.copy(clipboardRetention = HistoryRetention.FOREVER, clipboardEnabled = false) }
        assertNull(sync.request(true))
        assertEquals(0, reads)
    }

    @Test fun changedSessionRejectsLateTextEvenWithoutExplicitCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = CompletableDeferred<ClipboardSession.Sample>()
        val sync = ClipboardSession(this, state, repo, { true }, {
            started.complete(Unit)
            result.await()
        }, Dispatchers.Unconfined)
        val job = checkNotNull(sync.request(true))
        started.await()
        state.value = state.value.copy(inputSessionToken = 9)
        result.complete(ClipboardSession.Sample("offline sample", System.currentTimeMillis()))
        job.join()
        assertTrue(repo.clipboardItems.value.isEmpty())
        assertNull(state.value.freshClipboardBannerItem)
    }

    @Test fun bannerDoesNotFollowAnEditorOrRestoreDeletedHistory() = runBlocking {
        var sample = ClipboardSession.Sample("offline sample", 9000)
        val sync = ClipboardSession(this, state, repo, { true }, { sample }, Dispatchers.Unconfined) { 10000L }
        try {
            sync.request(true)?.join()
            val entry = checkNotNull(state.value.freshClipboardBannerItem)
            assertEquals("offline sample", entry.text)
            sync.clear()
            state.value = state.value.copy(inputSessionToken = 3)
            sync.request(true)?.join()
            assertNull(state.value.freshClipboardBannerItem)
            repo.deleteClipboardItem(entry.id)
            sync.request(true)?.join()
            assertTrue(repo.clipboardItems.value.isEmpty())
            sample = ClipboardSession.Sample("验证码 123456", 9200)
            sync.request(true)?.join()
            assertTrue(repo.clipboardItems.value.isEmpty())
            sample = ClipboardSession.Sample("second offline sample", 9400)
            sync.request(true)?.join()
            assertNotNull(state.value.freshClipboardBannerItem)
            sync.onSettingsChanged(repo.settings.value.copy(clipboardQuickPasteSuggestion = false))
            assertNull(state.value.freshClipboardBannerItem)
        } finally { sync.clear() }
    }
}
