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
            "输入内容已变化或无法写入，未替换", "Editor changed or unavailable. Nothing replaced.", "輸入內容已變化或無法寫入，未替換"
        ))
        return false
    }

    fun replace(output: String, expected: String, selectionOnly: Boolean = false): Boolean {
        if (ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)) return rejected()
        var original = ""
        val ok = host.currentInputConnection().tryBatch {
            if (selectionOnly) {
                original = getSelectedText(0)?.toString() ?: return@tryBatch false
                if (original.isBlank() || original.trim() != expected.trim()) return@tryBatch false
            } else {
                val extracted = getExtractedText(ExtractedTextRequest(), 0)
                if (extracted?.text != null) {
                    if (extracted.startOffset != 0) return@tryBatch false
                    original = extracted.text.toString()
                } else {
                    // Legacy editors without extracted text: fail closed on truncated reads.
                    val before = getTextBeforeCursor(4001, 0) ?: return@tryBatch false
                    val after = getTextAfterCursor(4001, 0) ?: return@tryBatch false
                    if (before.length >= 4001 || after.length >= 4001) return@tryBatch false
                    original = before.toString() + getSelectedText(0)?.toString().orEmpty() + after
                }
                if (original.trim() != expected.trim() || !setSelection(0, original.length)) return@tryBatch false
            }
            commitText(output, 1)
        }
        if (!ok) return rejected()
        host.clearAutoLearnBaseline()
        host.performHaptic(strong = true)
        if (output.isNotEmpty()) onExternalCommit(output)
        host.pushUndoSnapshot(ImeLogic.createUndoSnapshot(committedText = output, replacedSelection = original))
        return true
    }
}
