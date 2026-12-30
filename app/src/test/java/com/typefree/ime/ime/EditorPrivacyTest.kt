package com.typefree.ime.ime

import org.junit.Assert.*
import org.junit.Test

class EditorPrivacyTest {
    @Test fun privacyTransitionDropsContextWithoutDiscardingActiveCode() {
        val state = ImeUiState(currentEditorText = "sample", rawSelectedText = "sam", textEditSelectedCharCount = 3,
            flypyComposingCode = "nihc", cloudCandidate = CloudCandidate("nihao", "你好"),
            englishSuggestions = listOf("Sample"), aiCompletionSuggestion = "test", l2PhraseSuggestionWord = "示例")
        assertSame(state, state.withInputPrivacy(false))
        val privateState = state.withInputPrivacy(true)
        assertTrue(privateState.isIncognitoMode)
        assertEquals("nihc", privateState.flypyComposingCode)
        assertEquals("", privateState.currentEditorText)
        assertEquals("", privateState.rawSelectedText)
        assertEquals(0, privateState.textEditSelectedCharCount)
        assertTrue(privateState.englishSuggestions.isEmpty())
        assertNull(privateState.cloudCandidate)
        assertNull(privateState.aiCompletionSuggestion)
        assertNull(privateState.l2PhraseSuggestionWord)
        val normal = privateState.copy(currentEditorText = "private draft", askAiAnswer = "reply",
            aiInlineInputBuffer = "instruction", quickActionToast = "preview").withInputPrivacy(false)
        assertEquals("", normal.currentEditorText)
        assertEquals("", normal.askAiAnswer)
        assertEquals("", normal.aiInlineInputBuffer)
        assertNull(normal.quickActionToast)
    }
}
