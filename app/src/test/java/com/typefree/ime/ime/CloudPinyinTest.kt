package com.typefree.ime.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudPinyinTest {
    private val enabled = AppSettings(inputScheme = InputScheme.RIME_PINYIN, googlePinyinEnabled = true)
    private val composing = ImeUiState(
        tabMode = KeyboardTabMode.QWERTY,
        currentInputType = InputType.TYPE_CLASS_TEXT,
        activeInputScheme = InputScheme.RIME_PINYIN,
        flypyComposingCode = "nihaoshijie",
        flypyCandidates = listOf(FlypyCandidate("你好"))
    )

    @Test fun onlyOptedInFullPinyinIsEligible() {
        assertEquals("nihaoshijie", CloudPinyin.query(composing, enabled))
        assertNull(CloudPinyin.query(composing, AppSettings(inputScheme = InputScheme.RIME_PINYIN)))
        assertNull(CloudPinyin.query(composing, enabled.copy(manualIncognitoMode = true)))
        assertNull(CloudPinyin.query(composing, enabled.copy(offlineConfig = enabled.offlineConfig.copy(mode = OfflineMode.OFFLINE_ONLY))))
        listOf(
            composing.copy(isIncognitoMode = true),
            composing.copy(currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD),
            composing.copy(currentInputType = InputType.TYPE_CLASS_NUMBER),
            composing.copy(currentImeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING),
            composing.copy(currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS),
            composing.copy(activeInputScheme = InputScheme.RIME_T9_PINYIN),
            composing.copy(isFlypyChineseMode = false),
            composing.copy(preeditDisplay = "你好 shi jie"),
            composing.copy(flypyComposingCode = "abc"),
            composing.copy(flypyComposingCode = "123456"),
            composing.copy(flypyComposingCode = "a@b.com")
        ).forEach { assertNull(CloudPinyin.query(it, enabled)) }
    }

    @Test fun flypyRequiresSeparateConsentAndCompleteCodes() {
        val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY
        val state = composing.copy(activeInputScheme = scheme, flypyComposingCode = "nihcuijp")
        val settings = enabled.copy(inputScheme = scheme, googleFlypyEnabled = true)
        assertNull(CloudPinyin.query(state, enabled.copy(inputScheme = scheme)))
        assertEquals("nihaoshijie", CloudPinyin.query(state, settings))
        assertEquals("zhongguo", FlypyCloudCode.decode("vsgo"))
        assertNull(CloudPinyin.query(state.copy(isIncognitoMode = true), settings))
        assertNull(CloudPinyin.query(state.copy(flypyComposingCode = "nihcu"), settings))
        assertNull(CloudPinyin.query(state.copy(flypyComposingCode = "ni!!"), settings))
        assertNull(CloudPinyin.query(state.copy(preeditDisplay = "你好 shi jie"), settings))
    }

    @Test fun rejectIncompleteOrUnrelatedResults() {
        val response = """["SUCCESS",[["nihaoshijie",["你好世界","你好"],[],{"matched_length":[11,5]}]]]"""
        assertEquals("你好世界", CloudPinyin.parse("nihaoshijie", response))
        assertNull(CloudPinyin.parse("nihao", response))
        assertNull(CloudPinyin.parse("nihaoshijie", response.replace("11,5", "5,5")))
        assertNull(CloudPinyin.parse("nihaoshijie", response.replace("你好世界", "not text")))
        assertNull(CloudPinyin.parse("nihaoshijie", "invalid"))
    }

    @Test fun cancelOldRequestAndRemoveSuggestionOnOptOut() = runBlocking<Unit> {
        val state = MutableStateFlow(composing)
        val settings = MutableStateFlow(enabled)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val job = launch {
            CloudPinyin.observe(state, settings) { code ->
                if (code == "nihaoshijie") {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                "中国"
            }
        }
        try {
            withTimeout(5000) {
                started.await()
                state.value = composing.copy(flypyComposingCode = "zhongguo")
                cancelled.await()
                assertEquals("中国", state.first { it.cloudCandidate != null }.cloudCandidate?.text)
                settings.value = enabled.copy(googlePinyinEnabled = false)
                state.first { it.cloudCandidate == null }
            }
        } finally { job.cancelAndJoin() }
    }
}
