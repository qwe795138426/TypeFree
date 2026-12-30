package com.typefree.ime.ime

/** Transient editor data must not follow the user into a private field or a new app. */
internal fun ImeUiState.withoutEditorContext() = copy(
    preferNextFlypyKey = false,
    currentEditorText = "", rawSelectedText = "", textEditSelectedCharCount = 0,
    quickActionToast = null, autoLearnedToastTerm = null, undoSnapshot = null,
    aiInlineInputTarget = null, aiInlineInputBuffer = "", aiInlineInputCursor = 0,
    askAiQuery = "", askAiAnswer = "", askAiErrorMessage = null, askAiFromSelection = false, isAskAiLoading = false,
    freshClipboardBannerItem = null, cloudCandidate = null, aiCompletionSuggestion = null,
    predictionCandidates = emptyList(), englishSuggestions = emptyList(), englishSuggestionReplaceLength = 0,
    composingEmojiSuggestions = emptyList(), postCommitEmojiSuggestions = emptyList(),
    l2PhraseSuggestionWord = null, l2PhraseSuggestionCode = null,
    passiveMathResult = null, passiveMathExpression = null, passiveMathEndsWithEquals = false
)

internal fun ImeUiState.withInputPrivacy(privateMode: Boolean): ImeUiState {
    if (privateMode == isIncognitoMode) return this
    return withoutEditorContext().copy(isIncognitoMode = privateMode)
}
