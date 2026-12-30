package com.typefree.ime.ime

import com.typefree.ime.data.AppSettings

/** Values captured on the service thread. No EditorInfo, InputConnection or service reference escapes. */
internal class EditorSession(
    val target: EditorTarget,
    val appName: String,
    val inputType: Int,
    val imeOptions: Int,
    selection: String,
    val hasMicPermission: Boolean,
    val hasRetryAudio: Boolean
) {
    private val selected = if (target.password) "" else selection

    /** Android can call both onStartInput and onStartInputView for the same new target. */
    fun applyTo(previous: ImeUiState, settings: AppSettings, restarting: Boolean, openingInput: Boolean): ImeUiState {
        val mode = ImeLogic.resolveSessionKeyboardMode(
            previousTabMode = previous.tabMode,
            previousFlypyChineseMode = previous.isFlypyChineseMode,
            settings = settings,
            isPasswordField = ImeLogic.isAsciiPreferredEditor(inputType, imeOptions),
            restarting = restarting
        )
        val phase = previous.voicePhase
        val base = if (restarting) previous else previous.withoutEditorContext()
        return base.withInputPrivacy(target.privateMode).copy(
            voicePhase = if (phase is VoicePhase.Error && phase.needsMicPermission && hasMicPermission) VoicePhase.Idle else phase,
            tabMode = mode.tabMode,
            inputSessionToken = previous.inputSessionToken + if (openingInput && !restarting) 1 else 0,
            targetPackage = target.pkg, targetAppName = appName,
            currentInputType = inputType, currentImeOptions = imeOptions,
            activeInputScheme = settings.inputScheme,
            rawSelectedText = selected, textEditSelectedCharCount = selected.length,
            isTextEditSelectionMode = restarting && previous.isTextEditSelectionMode,
            ignoreSelectionForThisTurn = restarting && selected.isNotBlank() && previous.ignoreSelectionForThisTurn,
            hasCachedAudioForRetry = hasRetryAudio && !target.privateMode && !target.password,
            isFlypyChineseMode = mode.isFlypyChineseMode,
            flypyComposingCode = if (restarting) previous.flypyComposingCode else "",
            preeditDisplay = if (restarting) previous.preeditDisplay else "",
            isInlinePreeditActiveInHost = restarting && previous.isInlinePreeditActiveInHost,
            flypyCandidates = if (restarting) previous.flypyCandidates else emptyList(),
            isFlypyCandidateSheetExpanded = restarting && previous.isFlypyCandidateSheetExpanded,
            undoSnapshot = if (restarting && !target.privateMode) previous.undoSnapshot else null
        )
    }
}
