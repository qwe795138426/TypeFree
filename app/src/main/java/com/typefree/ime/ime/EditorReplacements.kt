package com.typefree.ime.ime

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.typefree.ime.i18n.AppStrings
import kotlinx.coroutines.flow.update

/** A missing connection or rejected edit must not create an undo entry or a success toast. */
internal inline fun InputConnection?.tryBatch(block: InputConnection.() -> Boolean): Boolean {
    val connection = this ?: return false
    return try {
        connection.beginBatchEdit()
        try {
            connection.block()
        } finally {
            connection.endBatchEdit()
        }
    } catch (_: RuntimeException) {
        false
    }
}

/** Re-read the target when the asynchronous answer arrives. Never delete a draft first. */
internal class EditorReplacements(
    private val host: ImeHostCallbacks,
    private val onExternalCommit: (String) -> Unit
) {
    fun rejected(): Boolean {
        host.stateFlow.update {
            if (it.voicePhase is VoicePhase.Processing) it.copy(voicePhase = VoicePhase.Idle) else it
        }
        host.showQuickActionToast(AppStrings.pick(
            host.repository.settings.value.appLanguage,
            "输入内容已变化或无法写入，未确认替换，请核对输入框", "Replacement not confirmed. Check the editor.", "輸入內容已變化或無法寫入，未確認替換，請核對輸入框"
        ))
        return false
    }

    fun replace(output: String, expected: String, selectionOnly: Boolean = false): Boolean {
        if (ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)) return rejected()
        var original = ""
        val ok = host.currentInputConnection().tryBatch {
            if (selectionOnly) {
                original = getSelectedText(0)?.toString() ?: return@tryBatch false
                if (original.isBlank() || original != expected) return@tryBatch false
            } else {
                val snapshot = getExtractedText(ExtractedTextRequest(), 0) ?: return@tryBatch false
                original = snapshot.text?.toString() ?: return@tryBatch false
                if (snapshot.startOffset != 0 || snapshot.partialStartOffset != -1 ||
                    original != expected || this !== host.currentInputConnection()) return@tryBatch false
                if (!setSelection(0, original.length)) return@tryBatch false
                val verified = runCatching {
                    getSelectedText(0)?.toString().orEmpty() == original &&
                        getTextBeforeCursor(1, 0)?.length == 0 && getTextAfterCursor(1, 0)?.length == 0
                }.getOrDefault(false)
                if (!verified || this !== host.currentInputConnection()) {
                    if (this === host.currentInputConnection()) setSelection(snapshot.selectionStart, snapshot.selectionEnd)
                    return@tryBatch false
                }
            }
            this === host.currentInputConnection() && commitText(output, 1)
        }
        if (!ok) return rejected()
        host.clearAutoLearnBaseline()
        host.performHaptic(strong = true)
        if (output.isNotEmpty()) onExternalCommit(output)
        host.pushUndoSnapshot(ImeLogic.createUndoSnapshot(committedText = output, replacedSelection = original))
        return true
    }
}
