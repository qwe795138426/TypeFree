package com.typefree.ime.ime

import android.text.InputType
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DoublePinyinLayout
import com.typefree.ime.data.InputScheme
import com.typefree.ime.ime.flypy.FlypyCandidate
import org.junit.Assert.*
import org.junit.Test

class FlypyHintsTest {
    private val scheme = InputScheme.RIME_DOUBLE_PINYIN_FLYPY
    private val settings = AppSettings(inputScheme = scheme)
    private val empty = ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true,
        activeInputScheme = scheme, flypyComposingCode = "vsgi", currentInputType = InputType.TYPE_CLASS_TEXT)

    @Test fun onlyTheLastKeyOfAnInvalidPairCanChange() {
        val choices = FlypyHints.forEditor(empty, settings)
        assertTrue(choices.any { it.replacement == "vsgo" && it.reading == "guo" })
        assertTrue(choices.all { it.original == "vsgi" && it.replacement in setOf("vsgu", "vsgo") })
        assertFalse(choices.first() in FlypyHints.forEditor(empty.copy(inputSessionToken = 9), settings))
        listOf("", "nihc", "vsgo", "vs", "vsg", "vsg'i", "gg1i", "gigi", "a".repeat(42)).forEach {
            assertTrue(it, FlypyHints.neighbors(it, 0).isEmpty())
        }
    }

    @Test fun onlyRightEdgeOfTheLastKeyCanReorderTwoValidChoices() {
        for (width in listOf(36f, 98f, 128f, 200f)) {
            assertFalse(FlypyHints.preferNextKey(0.69f * width, width))
            assertTrue(FlypyHints.preferNextKey(0.71f * width, width))
            assertFalse(FlypyHints.preferNextKey(width + 1f, width))
        }
        assertFalse(FlypyHints.preferNextKey(0f, 0f))
        val right = empty.copy(preferNextFlypyKey = true)
        assertEquals(listOf("vsgu", "vsgo"), FlypyHints.forEditor(empty, settings).map { it.replacement })
        assertEquals(listOf("vsgo", "vsgu"), FlypyHints.forEditor(right, settings).map { it.replacement })
        assertFalse(right.withInputPrivacy(true).preferNextFlypyKey)
        assertFalse(right.withoutEditorContext().preferNextFlypyKey)
        assertTrue(FlypyHints.forEditor(right.copy(hasMoreCandidates = true), settings).isEmpty())
        assertTrue(FlypyHints.forEditor(right.copy(flypyComposingCode = "vsgo"), settings).isEmpty())
        assertTrue(FlypyHints.forEditor(right.copy(isIncognitoMode = true), settings).isEmpty())
    }

    @Test fun noHintsForExistingCandidatesOtherLayoutsOrPrivateFields() {
        listOf(empty.copy(flypyCandidates = listOf(FlypyCandidate("实际候选"))), empty.copy(preeditDisplay = "中gi"),
            empty.copy(currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD),
            empty.copy(isIncognitoMode = true), empty.copy(isRimeDeploying = true),
            empty.copy(activeInputScheme = InputScheme.RIME_PINYIN), empty.copy(isFlypyChineseMode = false)
        ).forEach { assertTrue(FlypyHints.forEditor(it, settings).isEmpty()) }
        for (layout in DoublePinyinLayout.entries.filterNot { it == DoublePinyinLayout.FLYPY }) {
            assertTrue(FlypyHints.forEditor(empty, settings.copy(doublePinyinLayout = layout)).isEmpty())
        }
    }
}
