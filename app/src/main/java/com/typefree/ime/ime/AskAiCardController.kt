package com.typefree.ime.ime

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.data.stats.TokenFeatureKeys
import com.typefree.ime.data.stats.TokenUsage
import com.typefree.ime.i18n.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Owns the card request only. Cancelling a card must not cancel a dictation. */
internal class AskAiCardController(
    private val host: ImeHostCallbacks,
    private val onResetComposing: () -> Unit,
    private val edits: EditorReplacements,
    private val countUsage: (TokenUsage?, String, String, AppSettings) -> Unit
) {
    private var askAiJob: Job? = null

    fun cancel() {
        askAiJob?.cancel()
        askAiJob = null
    }

    fun openAskAiCardPanel() {
        host.performKeyFeedback(strong = false)
        onResetComposing()
        val stateSnap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        val selectedText = if (isPassword) {
            ""
        } else {
            host.readSelectedTextSafely().trim()
                .ifBlank { stateSnap.effectiveSelectedText.trim() }
                .ifBlank { stateSnap.rawSelectedText.trim() }
        }
        val fromSelection = selectedText.isNotBlank()
        val queryText = if (fromSelection) {
            selectedText
        } else if (isPassword) {
            ""
        } else {
            host.readFullEditorTextSafely().trim().ifBlank { stateSnap.currentEditorText.trim() }
        }
        if (queryText.isBlank()) return

        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.VOICE,
                voiceSubPanel = VoiceSubPanel.ASK_AI_CARD,
                activeIntentMode = VoiceIntentMode.DICTATE,
                askAiQuery = queryText,
                askAiAnswer = "",
                isAskAiLoading = true,
                askAiErrorMessage = null,
                askAiFromSelection = fromSelection,
                isClipboardOpen = false,
                isExpressionPanelOpen = false,
                isToolPanelOpen = false,
                selectedHelpWritePreset = null
            )
        }
        triggerAskAiInference(queryText)
    }

    private fun triggerAskAiInference(query: String) {
        cancel()
        askAiJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val result = host.aiEngine.runAskAiCardQuery(
                settings = settings,
                query = query,
                targetAppName = snapshot.targetAppName
            )
            currentCoroutineContext().ensureActive()
            val current = host.stateFlow.value
            if (current.inputSessionToken != snapshot.inputSessionToken ||
                current.voiceSubPanel != VoiceSubPanel.ASK_AI_CARD || current.askAiQuery != query) return@launch
            result.fold(
                onSuccess = { exec ->
                    countUsage(exec.tokenUsage, exec.modelName, TokenFeatureKeys.ASK_AI, settings)
                    host.stateFlow.update {
                        it.copy(
                            isAskAiLoading = false,
                            askAiAnswer = exec.finalOutput,
                            askAiErrorMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.stateFlow.update {
                        it.copy(
                            isAskAiLoading = false,
                            askAiErrorMessage = err.message ?: AppStrings.pick(
                                settings.appLanguage,
                                "解答失败，请检查网络或 API 配置",
                                "Failed to answer — check network or API settings",
                                "解答失敗，請檢查網路或 API 設定"
                            )
                        )
                    }
                }
            )
        }
    }

    fun retryAskAiCard() {
        val q = host.stateFlow.value.askAiQuery
        if (q.isBlank()) return
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(
                isAskAiLoading = true,
                askAiErrorMessage = null
            )
        }
        triggerAskAiInference(q)
    }

    fun returnFromAskAiToQwerty() {
        host.performKeyFeedback(strong = false)
        cancel()
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiFromSelection = false
            )
        }
    }

    fun dismissAskAiAndClearEditor() {
        if (host.stateFlow.value.askAiFromSelection) {
            returnFromAskAiToQwerty()
            return
        }
        host.performKeyFeedback(strong = false)
        cancel()
        val q = host.stateFlow.value.askAiQuery
        if (q.isBlank() || !edits.replace("", q)) return
        host.stateFlow.update {
            it.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = VoiceSubPanel.NONE,
                currentEditorText = "",
                undoSnapshot = host.peekTopUndoSnapshot(),
                isAskAiLoading = false,
                askAiErrorMessage = null,
                askAiFromSelection = false
            )
        }
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已清空，可点 ↶ 撤回找回",
                "✓ Cleared · Tap ↶ to undo",
                "✓ 已清空，可點 ↶ 復原找回"
            )
        )
    }

    fun copyAskAiAnswer() {
        val answer = host.stateFlow.value.askAiAnswer
        if (answer.isBlank()) return
        host.performKeyFeedback(strong = false)
        host.copyTextToClipboard(answer)
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已复制 AI 解答",
                "✓ Copied AI answer",
                "✓ 已複製 AI 解答"
            )
        )
    }

    fun commitAskAiAnswerToEditor() {
        val snap = host.stateFlow.value
        val answer = snap.askAiAnswer
        if (answer.isBlank()) return
        host.performKeyFeedback(strong = false)
        cancel()
        val q = snap.askAiQuery
        if (q.isBlank() || !edits.replace(answer, q, selectionOnly = snap.askAiFromSelection)) return
        if (snap.askAiFromSelection) {
            val updatedFull = host.readFullEditorTextSafely().ifBlank { answer }
            host.stateFlow.update {
                it.copy(
                    tabMode = KeyboardTabMode.QWERTY,
                    voiceSubPanel = VoiceSubPanel.NONE,
                    currentEditorText = updatedFull,
                    rawSelectedText = "",
                    ignoreSelectionForThisTurn = false,
                    undoSnapshot = host.peekTopUndoSnapshot(),
                    isAskAiLoading = false,
                    askAiErrorMessage = null,
                    askAiFromSelection = false
                )
            }
        } else {
            host.stateFlow.update {
                it.copy(
                    tabMode = KeyboardTabMode.QWERTY,
                    voiceSubPanel = VoiceSubPanel.NONE,
                    currentEditorText = answer,
                    undoSnapshot = host.peekTopUndoSnapshot(),
                    isAskAiLoading = false,
                    askAiErrorMessage = null,
                    askAiFromSelection = false
                )
            }
        }
        host.showQuickActionToast(
            AppStrings.pick(
                host.repository.settings.value.appLanguage,
                "✓ 已填入输入框 · 可点 ↶ 撤回",
                "✓ Inserted · Tap ↶ to undo",
                "✓ 已填入輸入框 · 可點 ↶ 復原"
            )
        )
    }
}
