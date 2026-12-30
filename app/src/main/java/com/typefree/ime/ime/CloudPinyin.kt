package com.typefree.ime.ime

import android.text.InputType
import com.google.gson.JsonParser
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DoublePinyinLayout
import com.typefree.ime.data.InputScheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

// Identity, not text equality, distinguishes a stale tap from a new editor session.
class CloudCandidate internal constructor(val code: String, val text: String)

internal object CloudPinyin {
    private val allowedVariations = setOf(
        InputType.TYPE_TEXT_VARIATION_NORMAL, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
        InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE
    )
    private val letters = Regex("[a-z]{5,40}")
    private val han = Regex("[\\p{IsHan}]{2,40}")
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(1500, TimeUnit.MILLISECONDS)
            .followRedirects(false).retryOnConnectionFailure(false).build()
    }

    fun query(state: ImeUiState, settings: AppSettings): String? {
        val flypy = settings.inputScheme == InputScheme.RIME_DOUBLE_PINYIN_FLYPY &&
            settings.doublePinyinLayout == DoublePinyinLayout.FLYPY && settings.googleFlypyEnabled
        val full = settings.inputScheme == InputScheme.RIME_PINYIN && settings.googlePinyinEnabled
        if ((!full && !flypy) || settings.offlineConfig.mode == OfflineMode.OFFLINE_ONLY ||
            state.activeInputScheme != settings.inputScheme ||
            !state.isFlypyComposing || state.isAiInlineInputActive || state.isToolPanelOpen ||
            state.isPhraseRecording || state.isIncognitoMode || state.isRimeDeploying ||
            state.isFlypyCandidateSheetExpanded || state.flypyCandidates.isEmpty()
        ) return null
        val type = state.currentInputType
        val options = state.currentImeOptions
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT ||
            (type and InputType.TYPE_MASK_VARIATION) !in allowedVariations ||
            type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0 ||
            ImeLogic.isIncognitoImeOptions(options, type, settings.manualIncognitoMode) ||
            ImeLogic.isAsciiPreferredEditor(type, options)
        ) return null
        // Do not replace a partially converted sentence or send surrounding editor content.
        if (state.preeditDisplay.any { it !in 'a'..'z' && it != ' ' && it != '\'' }) return null
        if (flypy) return FlypyCloudCode.decode(state.flypyComposingCode)
        return state.flypyComposingCode.takeIf(letters::matches)
    }

    fun parse(code: String, json: String): String? = runCatching {
        val root = JsonParser.parseString(json).asJsonArray
        if (root[0].asString != "SUCCESS") return null
        val row = root[1].asJsonArray[0].asJsonArray
        if (row[0].asString != code) return null
        val lengths = row[3].asJsonObject.getAsJsonArray("matched_length")
        val candidates = row[1].asJsonArray
        (0 until candidates.size()).firstNotNullOfOrNull { i ->
            candidates[i].asString.takeIf { lengths[i].asInt == code.length && han.matches(it) }
        }
    }.getOrNull()

    private suspend fun fetch(code: String): String? = suspendCancellableCoroutine { continuation ->
        val url = "https://inputtools.google.com/request".toHttpUrl().newBuilder()
            .addQueryParameter("itc", "zh-t-i0-pinyin").addQueryParameter("num", "2")
            .addQueryParameter("text", code).build()
        val call = client.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
            override fun onResponse(call: Call, response: Response) {
                val text = runCatching {
                    response.use { if (it.isSuccessful) parse(code, it.peekBody(16384).string()) else null }
                }.getOrNull()
                continuation.resume(text)
            }
        })
    }

    suspend fun observe(
        state: MutableStateFlow<ImeUiState>, settings: StateFlow<AppSettings>,
        lookup: suspend (String) -> String? = ::fetch
    ) {
        combine(state, settings, ::query).distinctUntilChanged().collectLatest { code ->
            state.update { it.copy(cloudCandidate = null) }
            if (code == null) return@collectLatest
            delay(320)
            if (query(state.value, settings.value) != code) return@collectLatest
            val text = lookup(code) ?: return@collectLatest
            state.update { current ->
                if (query(current, settings.value) == code && current.flypyCandidates.none { it.text == text }) {
                    current.copy(cloudCandidate = CloudCandidate(code, text))
                } else current
            }
        }
    }
}
