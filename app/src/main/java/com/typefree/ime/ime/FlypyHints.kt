package com.typefree.ime.ime

import android.text.InputType
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DoublePinyinLayout
import com.typefree.ime.data.InputScheme

/** Explicit edits to an unconverted code only, not candidates and never auto-committed. */
data class FlypyHint internal constructor(
    val original: String, val replacement: String, val reading: String, val session: Int
)

internal object FlypyHints {
    private val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    // Neighbors are normally left then right. Only the outer 30% on the right
    // changes that order. Coordinates never leave the key's pointer handler.
    fun preferNextKey(x: Float, width: Float): Boolean =
        width.isFinite() && width > 0f && x >= .70f * width && x <= width

    fun forEditor(state: ImeUiState, settings: AppSettings): List<FlypyHint> {
        if (state.flypyCandidates.isNotEmpty() || !state.isFlypyComposing || state.hasMoreCandidates ||
            settings.inputScheme != InputScheme.RIME_DOUBLE_PINYIN_FLYPY ||
            state.activeInputScheme != settings.inputScheme || settings.doublePinyinLayout != DoublePinyinLayout.FLYPY ||
            state.isIncognitoMode || settings.manualIncognitoMode || state.isAiInlineInputActive ||
            state.isRimeDeploying || state.isPhraseRecording || state.isToolPanelOpen ||
            state.currentInputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT ||
            state.currentInputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0 ||
            ImeLogic.isIncognitoImeOptions(state.currentImeOptions, state.currentInputType, false) ||
            ImeLogic.isAsciiPreferredEditor(state.currentInputType, state.currentImeOptions) ||
            state.preeditDisplay.any { it !in 'a'..'z' && it != '\'' && it != ' ' }
        ) return emptyList()
        val choices = neighbors(state.flypyComposingCode, state.inputSessionToken)
        return if (state.preferNextFlypyKey && choices.size == 2) choices.asReversed() else choices
    }

    // Only consider a mistap on the final vowel key. Leave initials, fuzzy matches,
    // partial syllables, valid pairs and a user-entered separator completely alone.
    fun neighbors(code: String, session: Int): List<FlypyHint> {
        if (code.length !in 2..40 || code.length % 2 != 0 || code.any { it !in 'a'..'z' }) return emptyList()
        if (FlypySyllables.reading(code.takeLast(2)) != null) return emptyList()
        for (i in 0 until code.length - 2 step 2) {
            if (FlypySyllables.reading(code.substring(i, i + 2)) == null) return emptyList()
        }
        val row = rows.first { code.last() in it }
        val index = row.indexOf(code.last())
        val prefix = code.dropLast(1)
        return listOf(index - 1, index + 1).mapNotNull { next ->
            val key = row.getOrNull(next) ?: return@mapNotNull null
            val replacement = prefix + key
            val reading = FlypySyllables.reading(replacement.takeLast(2)) ?: return@mapNotNull null
            FlypyHint(code, replacement, reading, session)
        }
    }
}
