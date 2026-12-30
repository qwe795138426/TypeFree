package com.typefree.ime.ime

/** Bound to the input session that rendered the button, not the next focused field. */
internal fun continuousStartClick(token: Int, dispatch: (ImeUiAction) -> Unit): () -> Unit = {
    dispatch(ImeUiAction.Continuous(ContinuousControl.START, token))
}

internal fun verifiedTarget(before: Int, offset: Int, selectionStart: Int, selectionEnd: Int, text: String): CorrectionTarget? {
    if (offset < 0 || selectionStart != before || selectionEnd != text.length ||
        text.length > CORRECTION_LIMIT || offset > Int.MAX_VALUE - text.length ||
        !CorrectionGrammar.validUtf16(text)) return null
    return CorrectionTarget(offset, text, selectionEnd > selectionStart)
}

/** START never discards an active turn. Only publish ownership after two matching safe reads. */
internal fun <C : Any> startContinuous(
    action: ImeUiAction.Continuous,
    state: ImeUiState,
    sdk: Int,
    busy: Boolean,
    composing: Boolean,
    hasPermission: () -> Boolean,
    connection: () -> C?,
    snapshot: (C) -> CorrectionTarget?,
    reject: (String) -> Unit,
    begin: (C, DictationTurn) -> Unit
) {
    require(action.control == ContinuousControl.START)
    if (sdk < 31) return reject("智能连说需要 Android 12 或更高版本")
    if (action.inputSessionToken != state.inputSessionToken) return reject("输入框已切换，请重新点击")
    if (busy || state.continuous != null || state.voicePhase is VoicePhase.Recording ||
        state.voicePhase is VoicePhase.Processing) return reject("上一段语音尚未结束，请稍后重试")
    if (state.tabMode != KeyboardTabMode.VOICE || state.isAiInlineInputActive || state.isIncognitoMode ||
        ImeLogic.isIncognitoImeOptions(state.currentImeOptions, state.currentInputType)) {
        return reject("当前输入框不支持智能连说")
    }
    if (state.currentInputType and android.text.InputType.TYPE_MASK_CLASS != android.text.InputType.TYPE_CLASS_TEXT) {
        return reject("请先点按普通文本框，再开始连说")
    }
    if (composing) return reject("请先完成选词，再开始连说")
    if (!hasPermission()) return reject("请先授予 TypeFree 麦克风权限")
    val owner = connection() ?: return reject("请先点按可编辑的文本框")
    val selected = state.effectiveSelectedText
    if (selected.length > CORRECTION_LIMIT || state.textEditSelectedCharCount > CORRECTION_LIMIT) {
        return reject("请选择不超过 512 字符的文字")
    }
    val target = runCatching { snapshot(owner) }.getOrNull()
        ?: return reject("无法安全定位光标，请换用普通文本框")
    if (target.text != selected || connection() !== owner ||
        runCatching { snapshot(owner) }.getOrNull() != target || connection() !== owner) {
        return reject("光标或选区已变化，请重新点击")
    }
    begin(owner, DictationTurn(target))
}
