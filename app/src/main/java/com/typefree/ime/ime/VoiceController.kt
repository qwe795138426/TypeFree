package com.typefree.ime.ime

import android.view.inputmethod.InputConnection
import com.typefree.ime.reading.ReadingPreview
import com.typefree.ime.reading.ReadingSpeech

import com.typefree.core.offline.AiTask
import com.typefree.core.offline.AsrRoute
import com.typefree.core.offline.OfflineMode
import com.typefree.core.offline.TextRoute
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.HistoryRecord
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.data.stats.TokenFeatureKeys
import com.typefree.ime.data.stats.TokenUsage
import com.typefree.ime.diagnostics.ImeDiagnosticLogger
import com.typefree.ime.i18n.AppStrings
import com.typefree.ime.network.AiPipelineEngine
import com.typefree.ime.network.PipelineStage
import com.typefree.ime.network.VoiceLatencyTraceAssembler
import com.typefree.ime.network.asr.StreamingAsrSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Controller encapsulating microphone recording, streaming ASR preview / live write,
 * ArcTranslate wheel, Speak-to-Edit, Help-me-Write, `==` Ask AI, and voice pipeline execution.
 */
class VoiceController(
    private val host: ImeHostCallbacks,
    private val audioRecorderProvider: () -> WavAudioRecorder,
    private val onExternalCommitToEngine: (String) -> Unit,
    private val onResetComposing: () -> Unit
) {
    private var activePipelineJob: Job? = null
    private val recovery = VoiceRecovery()
    internal var wavOwner: Job? = null
        private set

    internal fun hasRetryAudio(): Boolean =
        recovery.current(host.stateFlow.value, host.repository.settings.value.manualIncognitoMode) != null

    // The same IME scratch file cannot be reused while a cancelled capture is unwinding.
    private fun withAudioFile(work: suspend () -> Unit): Job {
        val scratch = host.getLastRecordingWavFile()
        return host.scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                work()
            } finally {
                val error = host.stateFlow.value.voicePhase as? VoicePhase.Error
                if (!isActive || error?.canRetryAudio != true || !hasRetryAudio()) {
                    recovery.clear()
                    runCatching { scratch.delete() }
                    host.stateFlow.update { if (it.hasCachedAudioForRetry) it.copy(hasCachedAudioForRetry = false) else it }
                }
            }
        }.also { wavOwner = it }
    }

    private val edits = EditorReplacements(host, onExternalCommitToEngine)
    private val askCard = AskAiCardController(host, onResetComposing, edits, ::recordTokenUsageIfAllowed)
    private var prewarmJob: Job? = null
    // Short diagnostic SIDs are not ownership tokens. Retire the stream even during its tail wait.
    internal class RecordingOwner(connection: android.view.inputmethod.InputConnection?) {
        val binding = java.lang.ref.WeakReference(connection)
        var delivered = false
        var document: VoiceDocument? = null
        var insert: VoiceInsert? = null
        var observation: Job? = null
        var selection = ""
        var selectionRange: IntRange? = null
        var token = -1
        var pauses: PauseStream? = null
        var reading: ReadingPreview.Marker? = null
        var readingHint: String? = null
    }
    @Volatile private var voiceGeneration = RecordingOwner(null)

    internal fun beginRecordingGeneration(): RecordingOwner {
        invalidateRecording()
        return RecordingOwner(host.currentInputConnection()).also { voiceGeneration = it }
    }

    // IME thread only. Neither matching field IDs nor identical text prove ownership.
    private fun stillBound(owner: RecordingOwner): Boolean = owner === voiceGeneration &&
        owner.binding.get()?.let { it === host.currentInputConnection() } == true

    private fun checkBinding(owner: RecordingOwner): Boolean {
        if (stillBound(owner)) return true
        if (owner === voiceGeneration) onInputBindingChanged()
        return false
    }

    internal fun claimRecordingFinal(owner: RecordingOwner): Boolean {
        if (!checkBinding(owner) || owner.delivered) return false
        owner.delivered = true
        return true
    }

    internal var readingEditor: () -> String? = { null }
    private val speech = UnifiedSpeech()
    private var editorComposing = false
    private fun canRevise() = !editorComposing && !host.stateFlow.value.isFlypyComposing &&
        !host.stateFlow.value.isAiInlineInputActive && !privateField()
    private var verifiedUndo: UndoSnapshot? = null
    private val unresolved = UnresolvedInserts()
    private var speechToken = -1
    private var field = java.lang.ref.WeakReference<InputConnection?>(null)

    private fun privateField(): Boolean {
        val state = host.stateFlow.value
        return state.isIncognitoMode || ImeLogic.isIncognitoImeOptions(state.currentImeOptions, state.currentInputType,
            host.repository.settings.value.manualIncognitoMode)
    }

    internal fun prepareSpeech(owner: RecordingOwner, selection: String) {
        if (!stillBound(owner) || privateField()) return
        val ic = owner.binding.get() ?: return
        owner.token = host.stateFlow.value.inputSessionToken
        if (field.get() !== ic || speechToken != owner.token) {
            speech.forget()
            verifiedUndo = null
            unresolved.clear()
        }
        speechToken = owner.token
        field = owner.binding
        owner.selection = selection
        owner.readingHint = readingEditor()
        owner.reading = owner.readingHint?.let(ReadingPreview::begin)
        owner.selectionRange = lastSelection
        owner.document = VoiceDocument.read(ic) {
            stillBound(owner) && owner.token == host.stateFlow.value.inputSessionToken && !privateField()
        }?.takeIf { doc ->
            val range = owner.selectionRange
            val count = host.stateFlow.value.textEditSelectedCharCount
            (!doc.selected || !host.stateFlow.value.ignoreSelectionForThisTurn) &&
                (selection.isEmpty() || (doc.selected && doc.text.substring(doc.start, doc.end) == selection)) &&
                (count == 0 || count == doc.end - doc.start) &&
                (range == null || if (range.first == range.last) !doc.selected else
                    doc.selected && range.last - range.first == doc.end - doc.start &&
                        (doc.selectionOnly || range.first == doc.offset + doc.start))
        }
        owner.insert = owner.document?.takeIf { it.start >= 0 && !it.selected && !it.selectionOnly }?.let { doc ->
            VoiceInsert(doc, unresolved).also { insert ->
                owner.selectionRange?.let { insert.selection(it, editorComposing) }
                if (editorComposing || owner.selectionRange != lastSelection) insert.retire()
            }
        }
    }

    internal fun retireVoiceInsert() {
        voiceGeneration.insert?.retire()
        voiceGeneration.observation?.cancel()
    }

    // Unknown, known caret and non-empty absolute selection must remain distinct. An
    // editor may continue to return stale selected text after a collapse callback.
    private var lastSelection: IntRange? = null
    private fun selectionUnchanged(owner: RecordingOwner): Boolean {
        val latest = lastSelection
        if (owner.document?.selected == true) return latest == owner.selectionRange
        return latest == null || latest.first == latest.last
    }

    internal fun undoVerified(marker: UndoSnapshot) {
        if (marker !== verifiedUndo) {
            host.showQuickActionToast("原文无法核对，未撤销")
            return // A stale button must not consume a newer turn's undo.
        }
        val ic = field.get()
        val success = if (ic == null || privateField()) false else {
            val editor = VoiceEditor.android(ic) {
                marker === verifiedUndo && speechToken == host.stateFlow.value.inputSessionToken &&
                    host.currentInputConnection() === ic && canRevise()
            }
            speech.undoFor(editor.read())?.let { editor.replace(it) } == true
        }
        verifiedUndo = null
        speech.forget()
        host.clearAutoLearnBaseline()
        host.showQuickActionToast(if (success) "已撤销" else "原文无法核对，未撤销")
    }

    fun onInputBindingChanged() {
        unresolved.clear()
        editorComposing = false
        speech.forget()
        verifiedUndo = null
        field.clear()
        invalidateRecording()
        stopRecordingOnTabSwitchOrWindowHidden()
        lastSelection = null
    }
    private var recorderCleanup: Job? = null
    internal val releasingRecorder: Boolean get() = recorderCleanup?.isCompleted == false

    private fun cancelOwnedCapture() {
        if (releasingRecorder) return
        val recorder = runCatching { audioRecorderProvider() }.getOrNull() ?: return
        if (!recorder.ownsCapture) return
        recorderCleanup = withAudioFile {
            withContext(NonCancellable) { recorder.cancelRecording() }
        }
    }

    private var recordingPipeline: Job? = null
    private var drainingStream: StreamingAsrSession? = null

    private fun openReview() = (host.stateFlow.value.voicePhase as? VoicePhase.Processing)?.review

    private suspend fun awaitReview(card: VoiceReview, current: () -> Boolean): Int {
        if (!current()) return -1
        val phase = VoicePhase.Processing("请核对本次操作", card)
        host.stateFlow.update { it.copy(voicePhase = phase, streamingPartialPreview = "") }
        return try {
            val result = withTimeoutOrNull(45_000L) { card.await() } ?: -1
            if (host.stateFlow.value.voicePhase === phase && current()) result else -1
        } finally {
            card.dismiss()
            host.stateFlow.update { state ->
                if (state.voicePhase !== phase) state else state.copy(voicePhase = VoicePhase.Processing("正在核对…"))
            }
        }
    }

    private fun invalidateRecording() {
        retireVoiceInsert()
        openReview()?.dismiss()
        ReadingPreview.cancel(voiceGeneration.reading)
        voiceGeneration.pauses?.cancel()
        voiceGeneration = RecordingOwner(null)
        drainingStream?.cancel()
        drainingStream = null
        preSessionSurroundingContext = ""
    }
    private var currentEditorFieldId: Int = 0
    private var editorPackage = ""
    private var activeStreamingSession: StreamingAsrSession? = null
    private var streamingPreviewJob: Job? = null
    private var handsFreeSilenceJob: Job? = null
    private var toastDismissJob: Job? = null
    private var lastSessionMicInitMs: Long = 0L
    private var lastSessionRecStartNano: Long = 0L
    private var lastSessionFirstPartialMs: Long = 0L
    private var lastSessionHadStreaming: Boolean = false
    private var activeComposer: StreamingComposer? = null
    private var preSessionSurroundingContext: String = ""
    private var activeVoiceSessionSid: String = ""
    private var activeSessionHadStreamFallback: Boolean = false

    @Volatile
    var micPressDownTimeMs: Long = 0L
        private set

    fun warmVoiceConnectionsInBackground() {
        val stateSnap = host.stateFlow.value
        val snap = host.repository.settings.value
        if (stateSnap.isIncognitoMode || snap.manualIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType) || prewarmJob?.isActive == true) return
        if (snap.offlineConfig.mode != OfflineMode.OFF) {
            host.aiEngine.preBindLocalAiIfNeeded(
                settings = snap,
                prewarmAsr = true,
                prewarmSlm = false
            )
        }
        if (!host.aiEngine.isEgressAllowed(snap)) {
            return
        }
        prewarmJob = host.scope.launch {
            runCatching {
                host.aiEngine.prewarmLiveStreamingIfNeeded(snap, isSecureField = false)
                currentCoroutineContext().ensureActive()
                host.aiEngine.prewarmEndpoints(snap, isSecureField = false)
            }
        }
    }

    fun openOrRestoreVoicePenPanel() {
        host.performKeyFeedback(strong = false)
        onResetComposing()
        val stateSnap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        val editorDraft = if (isPassword) "" else host.readFullEditorTextSafely()
        val isSocialPkg = com.typefree.ime.ime.panels.HelpWriteChipFilter.isSocialContentPackage(stateSnap.targetPackage)
        val defaultPreset = if (isSocialPkg && editorDraft.isBlank()) {
            com.typefree.ime.ime.panels.HelpWriteChipFilter.creativeGenres.firstOrNull { it.id == "genre_seed_note" }
        } else {
            null
        }

        host.stateFlow.update { prev ->
            if (prev.rawSelectedText.isNotBlank()) {
                prev.copy(
                    tabMode = KeyboardTabMode.VOICE,
                    ignoreSelectionForThisTurn = false,
                    voiceSubPanel = VoiceSubPanel.SPEAK_TO_EDIT,
                    activeIntentMode = VoiceIntentMode.SPEAK_TO_EDIT,
                    currentEditorText = editorDraft,
                    selectedHelpWritePreset = null,
                    bigBangClipboardItem = null,
                    isClipboardOpen = false,
                    isExpressionPanelOpen = false,
                    isToolPanelOpen = false,
                    isPunctuationStripOpen = false,
                    isStylePickerExpanded = false,
                    flypyComposingCode = "",
                    preeditDisplay = "",
                    flypyCandidates = emptyList(),
                    isFlypyCandidateSheetExpanded = false
                )
            } else {
                prev.copy(
                    tabMode = KeyboardTabMode.VOICE,
                    voiceSubPanel = VoiceSubPanel.HELP_ME_WRITE,
                    activeIntentMode = VoiceIntentMode.HELP_ME_WRITE,
                    currentEditorText = editorDraft,
                    selectedHelpWritePreset = defaultPreset,
                    bigBangClipboardItem = null,
                    isClipboardOpen = false,
                    isExpressionPanelOpen = false,
                    isToolPanelOpen = false,
                    isPunctuationStripOpen = false,
                    isStylePickerExpanded = false,
                    flypyComposingCode = "",
                    preeditDisplay = "",
                    flypyCandidates = emptyList(),
                    isFlypyCandidateSheetExpanded = false
                )
            }
        }
    }

    fun toggleHelpWritePreset(preset: HelpWritePromptPreset) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return
        host.performKeyFeedback(strong = false)
        host.stateFlow.update { curr ->
            val nextSelected = if (curr.selectedHelpWritePreset?.id == preset.id) null else preset
            curr.copy(selectedHelpWritePreset = nextSelected)
        }
    }

    fun runSelectedHelpWritePresetDirect() {
        val curr = host.stateFlow.value
        val typedDraft = curr.aiInlineInputBuffer.trim()
        if (typedDraft.isNotEmpty()) {
            host.stateFlow.update { it.copy(aiInlineInputBuffer = "", aiInlineInputCursor = 0) }
            runHelpWriteTypedInstruction(typedDraft)
            return
        }
        val selected = curr.selectedHelpWritePreset ?: return
        runHelpWritePreset(selected)
    }

    fun enterAiInlineInput(target: AiInlineInputTarget) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording) {
            cancelRecordingOrProcessing()
        } else if (currPhase is VoicePhase.Processing) {
            return
        }
        host.performKeyFeedback(strong = false)
        host.stateFlow.update { curr ->
            val initialBuf = when {
                curr.aiInlineInputBuffer.isNotBlank() && curr.aiInlineInputTarget == target ->
                    curr.aiInlineInputBuffer
                curr.aiInlineInputBuffer.isNotBlank() &&
                    (target == AiInlineInputTarget.HELP_WRITE || target == AiInlineInputTarget.SPEAK_TO_EDIT) ->
                    curr.aiInlineInputBuffer
                else -> ""
            }
            val anchorSubPanel = when (target) {
                AiInlineInputTarget.HELP_WRITE -> VoiceSubPanel.HELP_ME_WRITE
                AiInlineInputTarget.SPEAK_TO_EDIT -> VoiceSubPanel.SPEAK_TO_EDIT
                else -> return@update curr
            }
            curr.copy(
                tabMode = KeyboardTabMode.QWERTY,
                voiceSubPanel = anchorSubPanel,
                aiInlineInputTarget = target,
                aiInlineInputBuffer = initialBuf,
                aiInlineInputCursor = initialBuf.length
            )
        }
    }

    fun exitAiInlineInput(clearBuffer: Boolean = false) {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update { curr ->
            curr.copy(
                tabMode = KeyboardTabMode.VOICE,
                aiInlineInputTarget = null,
                aiInlineInputBuffer = if (clearBuffer) "" else curr.aiInlineInputBuffer,
                aiInlineInputCursor = if (clearBuffer) 0 else curr.aiInlineInputBuffer.length
            )
        }
    }

    fun clearAiInlineInputBuffer() {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(aiInlineInputBuffer = "", aiInlineInputCursor = 0)
        }
    }

    fun submitAiInlineInput() {
        val snap = host.stateFlow.value
        val target = snap.aiInlineInputTarget ?: return
        val typed = snap.aiInlineInputBuffer.trim()

        if (typed.isEmpty() && !(target == AiInlineInputTarget.HELP_WRITE && snap.selectedHelpWritePreset != null)) {
            host.showQuickActionToast("请先输入指令内容")
            return
        }

        host.stateFlow.update { curr ->
            curr.copy(
                tabMode = KeyboardTabMode.VOICE,
                aiInlineInputTarget = null,
                aiInlineInputBuffer = "",
                aiInlineInputCursor = 0
            )
        }

        when (target) {
            AiInlineInputTarget.HELP_WRITE -> {
                if (typed.isEmpty() && snap.selectedHelpWritePreset != null) {
                    runHelpWritePreset(snap.selectedHelpWritePreset)
                } else {
                    runHelpWriteTypedInstruction(typed)
                }
            }
            AiInlineInputTarget.SPEAK_TO_EDIT -> {
                runQuickEditChip(
                    QuickEditChip(
                        id = "typed_inline_edit",
                        label = "打字改写",
                        instruction = typed
                    )
                )
            }
            else -> Unit
        }
    }

    fun runHelpWriteTypedInstruction(typedInstruction: String) {
        val cleanTyped = typedInstruction.trim()
        if (cleanTyped.isEmpty()) return
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        val snap = host.stateFlow.value
        val isPassword = ImeLogic.isPasswordEditorInputType(snap.currentInputType)
        val currentDraft = if (isPassword) "" else host.readFullEditorTextSafely().trim().ifBlank { snap.currentEditorText.trim() }
        val selectedPreset = snap.selectedHelpWritePreset

        if (currentDraft.isNotEmpty()) {
            val combinedInstr = if (selectedPreset != null) {
                "${selectedPreset.instruction}；补充要求：$cleanTyped"
            } else {
                cleanTyped
            }
            runHelpWriteDraftTransform(
                HelpWritePromptPreset(
                    id = "typed_draft_transform",
                    label = selectedPreset?.label ?: "改写草稿",
                    instruction = combinedInstr
                )
            )
        } else {
            val combinedInstr = if (selectedPreset != null) {
                "${selectedPreset.instruction}\n\n具体主题与核心要点：\n$cleanTyped"
            } else {
                cleanTyped
            }
            runHelpWritePreset(
                HelpWritePromptPreset(
                    id = "typed_help_write",
                    label = selectedPreset?.label ?: ImeLogic.formatSelectionPreview(cleanTyped, 14),
                    instruction = combinedInstr
                )
            )
        }
    }

    fun closeVoiceSubPanel() {
        host.performKeyFeedback(strong = false)
        if (host.stateFlow.value.voicePhase is VoicePhase.Recording ||
            host.stateFlow.value.voicePhase is VoicePhase.Processing
        ) {
            cancelRecordingOrProcessing()
        }
        host.stateFlow.update {
            it.copy(
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE,
                selectedHelpWritePreset = null,
                aiInlineInputTarget = null,
                aiInlineInputBuffer = "",
                aiInlineInputCursor = 0
            )
        }
    }

    fun dismissSpeakToEditForTurn() {
        host.performKeyFeedback(strong = false)
        if (host.stateFlow.value.voicePhase is VoicePhase.Recording ||
            host.stateFlow.value.voicePhase is VoicePhase.Processing
        ) {
            cancelRecordingOrProcessing()
        }
        host.stateFlow.update {
            it.copy(
                ignoreSelectionForThisTurn = true,
                voiceSubPanel = VoiceSubPanel.NONE,
                aiInlineInputTarget = null,
                aiInlineInputBuffer = "",
                aiInlineInputCursor = 0,
                activeIntentMode = VoiceIntentMode.DICTATE
            )
        }
    }

    fun selectTranslateLanguage(language: String) {
        if (language.isBlank()) return
        host.performKeyFeedback(strong = false)
        host.repository.updateSettings {
            it.copy(activeTranslateTarget = language)
        }
        host.stateFlow.update {
            it.copy(arcSelectedLanguage = language)
        }
    }

    fun togglePunctuationStrip() {
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            it.copy(
                isPunctuationStripOpen = !it.isPunctuationStripOpen,
                isStylePickerExpanded = false
            )
        }
    }

    fun enterArcTranslateMode(startedFromHandsFree: Boolean) {
        val curr = host.stateFlow.value
        if (curr.voicePhase !is VoicePhase.Recording) return
        val settings = host.repository.settings.value
        val defaultLang = settings.activeTranslateTarget.ifBlank {
            settings.translationTargets.firstOrNull() ?: DefaultPresets.defaultTranslationTargets().first()
        }
        activeComposer?.cancelSession(rollbackWrittenText = true)
        activeComposer = null
        host.performHaptic(strong = false)
        host.stateFlow.update {
            it.copy(
                isArcTranslateActive = true,
                arcStartedFromHandsFree = startedFromHandsFree,
                isArcCancelHovered = false,
                arcSelectedLanguage = defaultLang,
                activeIntentMode = VoiceIntentMode.TRANSLATE,
                isPunctuationStripOpen = false,
                isStylePickerExpanded = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
    }

    fun updateArcTranslateSelection(language: String, cancelHovered: Boolean) {
        val prev = host.stateFlow.value
        if (!prev.isArcTranslateActive) return
        val changed = prev.arcSelectedLanguage != language || prev.isArcCancelHovered != cancelHovered
        if (!changed) return

        host.performHaptic(strong = false)
        host.stateFlow.update {
            it.copy(
                arcSelectedLanguage = language,
                isArcCancelHovered = cancelHovered
            )
        }
    }

    fun releaseArcTranslate() {
        val snapshot = host.stateFlow.value
        micPressDownTimeMs = 0L
        if (!snapshot.isArcTranslateActive) {
            handleMicPressUp()
            return
        }

        if (snapshot.isArcCancelHovered) {
            cancelRecordingOrProcessing()
            return
        }

        val chosenLang = snapshot.arcSelectedLanguage.ifBlank {
            host.repository.settings.value.activeTranslateTarget.ifBlank { "English (US)" }
        }
        host.repository.updateSettings {
            it.copy(activeTranslateTarget = chosenLang)
        }

        val recorder = runCatching { audioRecorderProvider() }.getOrNull()
        if (ImeLogic.shouldLockArcIntoHandsFree(snapshot.arcStartedFromHandsFree)) {
            host.performHaptic(strong = false)
            recorder?.clearSilencePrefix(skipHapticMs = 120L)
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Recording(isHandsFree = true),
                    isArcTranslateActive = false,
                    arcStartedFromHandsFree = false,
                    isArcCancelHovered = false,
                    arcSelectedLanguage = chosenLang,
                    activeIntentMode = VoiceIntentMode.TRANSLATE
                )
            }
            startHandsFreeSilenceMonitor()
        } else {
            host.performKeyFeedback(strong = true)
            host.stateFlow.update {
                it.copy(
                    isArcTranslateActive = false,
                    arcStartedFromHandsFree = false,
                    isArcCancelHovered = false,
                    arcSelectedLanguage = chosenLang,
                    activeIntentMode = VoiceIntentMode.TRANSLATE
                )
            }
            stopRecordingAndRunPipeline(
                intentOverride = VoiceIntentMode.TRANSLATE,
                translateLangOverride = chosenLang
            )
        }
    }

    fun handleMicPressDown(intentMode: VoiceIntentMode = VoiceIntentMode.DICTATE) {
        val currentPhase = host.stateFlow.value.voicePhase
        if (releasingRecorder) return
        if (currentPhase is VoicePhase.Processing || currentPhase is VoicePhase.Recording || wavOwner?.isCompleted == false) return
        if (ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)) return
        if (privateField()) {
            host.showQuickActionToast("隐私输入框不使用语音处理")
            return
        }
        if (host.currentInputConnection() == null) {
            host.showQuickActionToast("请先点按输入框")
            return
        }
        recovery.clear()
        val owner = beginRecordingGeneration()

        host.tryAutoLearnFromRecentEdit()
        toastDismissJob?.cancel()

        val defaultTranslateLang = host.repository.settings.value.activeTranslateTarget
        host.stateFlow.update {
            it.copy(
                activeIntentMode = intentMode,
                hasCachedAudioForRetry = false,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                arcSelectedLanguage = defaultTranslateLang,
                isPunctuationStripOpen = false,
                isStylePickerExpanded = false,
                isHistoryDrawerOpen = false
            )
        }

        val pressStartNano = System.nanoTime()
        val sessionSid = ImeDiagnosticLogger.nextShortSessionId()
        activeVoiceSessionSid = sessionSid
        activeSessionHadStreamFallback = false
        lastSessionMicInitMs = 0L
        lastSessionRecStartNano = 0L
        lastSessionFirstPartialMs = 0L
        lastSessionHadStreaming = false

        val audioRecorder = audioRecorderProvider()
        if (!audioRecorder.hasRecordPermission()) {
            micPressDownTimeMs = 0L
            host.performHaptic(strong = true)
            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Error(
                        message = "尚未授予麦克风录音权限，请先授权后使用",
                        canRetryAudio = false,
                        needsApiSetup = false,
                        needsMicPermission = true
                    )
                )
            }
            return
        }

        // Fire tactile feedback BEFORE opening AudioRecord so speaker click / motor hum isn't recorded
        host.performHaptic(strong = true)

        abortActiveStreamingSession()
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null

        val settingsSnap = host.repository.settings.value
        val prevState = host.stateFlow.value
        val liveSelected = host.readSelectedTextSafely().ifBlank { prevState.rawSelectedText }
        val unified = intentMode == VoiceIntentMode.DICTATE || intentMode == VoiceIntentMode.SPEAK_TO_EDIT
        if (unified) {
            prepareSpeech(owner, liveSelected)
            if (!checkBinding(owner) || owner.token != host.stateFlow.value.inputSessionToken ||
                (owner.readingHint != null && owner.reading == null)) return
        }
        val resolvedStartIntent = if (unified) VoiceIntentMode.DICTATE else intentMode
        preSessionSurroundingContext = if (unified) "" else host.readSurroundingBeforeCursor(80)

        val startTask = when (resolvedStartIntent) {
            VoiceIntentMode.DICTATE -> AiTask.DICTATE
            VoiceIntentMode.SPEAK_TO_EDIT -> AiTask.SPEAK_TO_EDIT
            VoiceIntentMode.HELP_ME_WRITE -> AiTask.HELP_ME_WRITE
            VoiceIntentMode.TRANSLATE -> AiTask.TRANSLATE
        }
        val startRoutePlan = host.aiEngine.resolveRoutePlan(
            task = startTask,
            settings = settingsSnap,
            isSecureField = ImeLogic.isPasswordEditorInputType(prevState.currentInputType)
        )
        if (settingsSnap.offlineConfig.mode != OfflineMode.OFF) {
            host.aiEngine.preBindLocalAiIfNeeded(
                settings = settingsSnap,
                prewarmAsr = startRoutePlan.asr is AsrRoute.Local || settingsSnap.offlineConfig.asrSlotOn,
                prewarmSlm = startRoutePlan.text is TextRoute.Local || settingsSnap.offlineConfig.slmSlotOn
            )
        }

        val streamSession = host.aiEngine.openLiveStreamingSession(
            settings = settingsSnap,
            routePlan = startRoutePlan
        )
        // Unified speech is preview-only. A later clause can still change the entire turn.
        if (unified && streamSession == null && settingsSnap.pipelineMode == PipelineMode.DUAL_STAGE &&
            startRoutePlan.asr != AsrRoute.None && prevState.tabMode == KeyboardTabMode.VOICE) {
            owner.pauses = PauseStream(WavAudioRecorder.SPEECH_RMS_THRESHOLD, recognize = { pcm ->
                check(stillBound(owner) && !privateField() && settingsSnap == host.repository.settings.value)
                val dir = host.getLastRecordingWavFile().parentFile ?: error("Missing cache directory")
                withContext(Dispatchers.IO) {
                    val file = File.createTempFile("tf-turn-", ".wav", dir)
                    try {
                        file.outputStream().use { it.write(WavAudioRecorder.buildWavHeader(pcm.size)); it.write(pcm) }
                        host.aiEngine.transcribeContinuousAudio(file, settingsSnap).getOrThrow()
                            .also { check(!AiPipelineEngine.isHallucinatedSilence(it)) }
                    } finally { file.delete() }
                }
            }, preview = { text ->
                if (stillBound(owner) && !privateField()) host.stateFlow.update {
                    if (it.voicePhase is VoicePhase.Recording) it.copy(streamingPartialPreview = text) else it
                }
            })
        }
        val startRes = try { audioRecorder.startRecording(
            scope = host.scope,
            onStreamChunk = if (streamSession != null) {
                { pcmChunk -> if (owner === voiceGeneration) streamSession.sendPcmFrame(pcmChunk) }
            } else owner.pauses?.let { pauses -> { pcm -> if (owner === voiceGeneration) pauses.frame(pcm) } },
            onSilencePrefixCleared = reset@{
                if (owner !== voiceGeneration) return@reset
                streamSession?.resetPrefix()
                owner.pauses?.cancel()
                activeComposer?.cancelSession(rollbackWrittenText = true)
                host.stateFlow.update {
                    it.copy(
                        streamingPartialPreview = "",
                        liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
                    )
                }
            },
            pauseMediaPlayback = settingsSnap.pauseMediaWhileRecording,
            whisperMode = settingsSnap.whisperModeEnabled,
            onAudioFocusLost = { focusChange ->
                host.scope.launch {
                    if (owner === voiceGeneration && host.stateFlow.value.inputSessionToken == prevState.inputSessionToken) {
                        handleAudioFocusLostDuringRecording(focusChange)
                    }
                }
            }
        ) } catch (err: RuntimeException) {
            // Some devices throw instead of returning a failure during focus/recorder setup.
            cancelOwnedCapture()
            Result.failure(err)
        }
        startRes.fold(
            onSuccess = {
                val readyNano = System.nanoTime()
                lastSessionMicInitMs = ((readyNano - pressStartNano) / 1_000_000L).coerceAtLeast(1L)
                lastSessionRecStartNano = readyNano
                lastSessionFirstPartialMs = 0L
                lastSessionHadStreaming = streamSession != null
                micPressDownTimeMs = System.currentTimeMillis()
                activeStreamingSession = streamSession
                if (streamSession != null) {
                    // Track cursor movement even if it returns to the same offset before stop.
                    // No host handle: cancelling/freezing this observer cannot finish composition.
                    val doc = owner.document
                    if (unified && doc != null && doc.complete && doc.start >= 0 && !doc.selected) {
                        activeComposer = StreamingComposer(InputConnectionEditorBridge { null }).apply {
                            startSession(doc.start)
                        }
                    }
                    streamingPreviewJob = host.scope.launch {
                        streamSession.transcript.collect { liveTranscript ->
                            if (!stillBound(owner) || activeStreamingSession !== streamSession) return@collect
                            if (lastSessionFirstPartialMs == 0L && liveTranscript.fullText.isNotBlank()) {
                                lastSessionFirstPartialMs =
                                    ((System.nanoTime() - lastSessionRecStartNano) / 1_000_000L).coerceAtLeast(1L)
                            }
                            if (!privateField() && owner === voiceGeneration) host.stateFlow.update { state ->
                                if (stillBound(owner) && activeStreamingSession === streamSession)
                                    state.copy(streamingPartialPreview = liveTranscript.fullText) else state
                            }
                        }
                    }
                }
                // Warm up LLM / HTTP STT TCP+TLS sockets during the first ~250ms of speaking (skipped in OFFLINE_ONLY)
                if (startRoutePlan.egressAllowed) {
                    host.scope.launch {
                        host.aiEngine.prewarmEndpoints(settingsSnap)
                    }
                }
                host.stateFlow.update {
                    it.copy(
                        voicePhase = VoicePhase.Recording(isHandsFree = false),
                        streamingPartialPreview = "",
                        liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
                    )
                }
            },
            onFailure = { err ->
                activeVoiceSessionSid = ""
                streamSession?.cancel()
                runCatching { host.getLastRecordingWavFile().delete() }
                activeComposer = null
                micPressDownTimeMs = 0L
                host.performHaptic(strong = true)
                val errorPhase = ImeLogic.classifyErrorFlags(
                    errorMessage = err.message ?: "无法启动麦克风录音",
                    hasCachedAudio = false,
                    hasMicPermission = audioRecorder.hasRecordPermission()
                )
                host.stateFlow.update {
                    it.copy(
                        voicePhase = errorPhase,
                        streamingPartialPreview = "",
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE
                    )
                }
            }
        )
    }

    fun abortActiveStreamingSession() {
        streamingPreviewJob?.cancel()
        streamingPreviewJob = null
        activeStreamingSession?.cancel()
        activeStreamingSession = null
    }

    fun handleMicPressUp() {
        if (host.stateFlow.value.isArcTranslateActive) {
            releaseArcTranslate()
            return
        }

        val downTime = micPressDownTimeMs
        micPressDownTimeMs = 0L
        val phase = host.stateFlow.value.voicePhase
        if (downTime <= 0L || phase !is VoicePhase.Recording || phase.isHandsFree) {
            return
        }

        val heldDurationMs = System.currentTimeMillis() - downTime
        val isFromQwertyTopBar = host.stateFlow.value.tabMode == KeyboardTabMode.QWERTY
        if (isFromQwertyTopBar || ImeLogic.isPressAndHoldGesture(heldDurationMs)) {
            host.performKeyFeedback(strong = false)
            stopRecordingAndRunPipeline()
        } else {
            host.performHaptic(strong = false)
            host.stateFlow.update {
                it.copy(voicePhase = VoicePhase.Recording(isHandsFree = true))
            }
            voiceGeneration.pauses?.handsFree(host.scope)
            startHandsFreeSilenceMonitor()
        }
    }

    private fun startHandsFreeSilenceMonitor() {
        handsFreeSilenceJob?.cancel()
        val recorder = runCatching { audioRecorderProvider() }.getOrNull() ?: return
        handsFreeSilenceJob = host.scope.launch {
            var lastVoiceActivityAtMs = System.currentTimeMillis()
            val ampCollectorJob = launch {
                recorder.amplitudes.collect { amps ->
                    if (!isSilentAmplitudeFrame(amps)) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                    }
                }
            }
            try {
                while (true) {
                    delay(200L)
                    val curr = host.stateFlow.value
                    val phase = curr.voicePhase
                    if (phase !is VoicePhase.Recording || !phase.isHandsFree) {
                        break
                    }
                    if (curr.isArcTranslateActive) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }
                    if (!isSilentAmplitudeFrame(recorder.amplitudes.value)) {
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }
                    if (System.currentTimeMillis() - lastVoiceActivityAtMs >= HANDS_FREE_SILENCE_AUTO_STOP_MS) {
                        finishHandsFreeRecording()
                        break
                    }
                }
            } finally {
                ampCollectorJob.cancel()
            }
        }
    }

    internal fun handleAudioFocusLostDuringRecording(focusChange: Int) {
        val snapshot = host.stateFlow.value
        if (snapshot.voicePhase !is VoicePhase.Recording) return
        micPressDownTimeMs = 0L
        ImeDiagnosticLogger.record(
            category = "VOICE_FOCUS",
            event = "auto_stop_commit",
            detail = "focusChange=$focusChange intent=${snapshot.activeIntentMode.name}"
        )

        if (snapshot.activeIntentMode == VoiceIntentMode.TRANSLATE) {
            val targetLang = snapshot.arcSelectedLanguage.ifBlank {
                host.repository.settings.value.activeTranslateTarget
            }
            stopRecordingAndRunPipeline(
                intentOverride = VoiceIntentMode.TRANSLATE,
                translateLangOverride = targetLang
            )
        } else {
            stopRecordingAndRunPipeline()
        }
    }

    fun finishHandsFreeRecording() {
        val snapshot = host.stateFlow.value
        if (snapshot.voicePhase !is VoicePhase.Recording) return
        host.performKeyFeedback(strong = true)
        if (snapshot.activeIntentMode == VoiceIntentMode.TRANSLATE) {
            val targetLang = snapshot.arcSelectedLanguage.ifBlank {
                host.repository.settings.value.activeTranslateTarget
            }
            stopRecordingAndRunPipeline(
                intentOverride = VoiceIntentMode.TRANSLATE,
                translateLangOverride = targetLang
            )
        } else {
            stopRecordingAndRunPipeline()
        }
    }

    fun cancelRecordingOrProcessing() {
        speech.cancelChoice()
        val cancelledSid = activeVoiceSessionSid
        activeVoiceSessionSid = ""
        activeSessionHadStreamFallback = false
        if (cancelledSid.isNotBlank()) {
            recordVoiceResultEvent(
                sid = cancelledSid,
                settings = host.repository.settings.value,
                intent = host.stateFlow.value.activeIntentMode,
                outcome = "cancel",
                code = "CANCEL"
            )
        }
        host.performKeyFeedback(strong = false)
        micPressDownTimeMs = 0L
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        abortActiveStreamingSession()
        activeComposer?.cancelSession(rollbackWrittenText = true)
        activeComposer = null
        invalidateRecording()
        activePipelineJob?.cancel()
        activePipelineJob = null
        recovery.clear()
        cancelOwnedCapture()
        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.Idle, hasCachedAudioForRetry = false,
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
    }

    fun stopRecordingAndRunPipeline(
        intentOverride: VoiceIntentMode? = null,
        translateLangOverride: String? = null
    ) {
        if (releasingRecorder || recordingPipeline?.isActive == true) return
        val owner = voiceGeneration
        // Transition before the first IO hop: focus loss, pointer up and hands-free finish
        // can all be delivered in the same frame, but only one may own stopRecording().
        if (host.stateFlow.value.voicePhase !is VoicePhase.Recording || wavOwner?.isCompleted == false) return
        micPressDownTimeMs = 0L
        host.stateFlow.update { it.copy(voicePhase = VoicePhase.Processing("正在结束录音..."),
            isArcTranslateActive = false, arcStartedFromHandsFree = false, isArcCancelHovered = false) }
        val releaseStartNano = System.nanoTime()
        val sessionSid = activeVoiceSessionSid.ifBlank { ImeDiagnosticLogger.nextShortSessionId() }
        val liveSession = activeStreamingSession
        drainingStream = liveSession
        activeStreamingSession = null
        streamingPreviewJob?.cancel()
        streamingPreviewJob = null
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null

        val audioRecorder = audioRecorderProvider()
        activePipelineJob?.cancel()
        // Install the cleanup guard before the first IO dispatch. Capture is a sibling job,
        // not a child of this pipeline; cancelling the pipeline alone cannot stop the mic.
        activePipelineJob = withAudioFile capture@{
            recorderCleanup = currentCoroutineContext()[Job]
            val stopIoStartNano = System.nanoTime()
            val stopResult = try {
                voiceStep { audioRecorder.stopRecording() }
            } finally {
                // If cancellation skipped the IO body, stop never took ownership.
                if (audioRecorder.ownsCapture) withContext(NonCancellable) { audioRecorder.cancelRecording() }
                recorderCleanup = null
            }
            currentCoroutineContext().ensureActive()
            if (!checkBinding(owner)) return@capture
            val stopIoMs = ((System.nanoTime() - stopIoStartNano) / 1_000_000L).coerceAtLeast(1L)
            stopResult.fold(
                onSuccess = { recorded ->
                    var preTranscribed: String? = if (intentOverride == null && recorded.hasValidSpeech) {
                        owner.pauses?.finish()
                    } else null
                    owner.pauses?.cancel()
                    currentCoroutineContext().ensureActive()
                    if (!checkBinding(owner)) return@capture
                    var tailWaitMs = 0L

                    if (liveSession != null) {
                        host.stateFlow.update {
                            it.copy(
                                voicePhase = VoicePhase.Processing(stageText = "收尾识别中..."),
                                isArcTranslateActive = false,
                                arcStartedFromHandsFree = false,
                                isArcCancelHovered = false,
                                streamingPartialPreview = ""
                            )
                        }
                        val tailStart = System.currentTimeMillis()
                        val streamRes = voiceStep { liveSession.finishAndAwaitFinal() }
                        currentCoroutineContext().ensureActive()
                        if (!checkBinding(owner)) return@capture
                        drainingStream = null
                        tailWaitMs = (System.currentTimeMillis() - tailStart).coerceAtLeast(0L)

                        val streamErr = streamRes.exceptionOrNull()
                        if (streamErr is IllegalStateException) {
                            activeComposer?.cancelSession(rollbackWrittenText = true)
                            activeComposer = null
                            activeVoiceSessionSid = ""
                            val code = ImeDiagnosticLogger.classifyVoiceErrorCode(streamErr, "E:STREAM_CFG")
                            recordVoiceResultEvent(
                                sid = sessionSid,
                                settings = host.repository.settings.value,
                                intent = intentOverride ?: host.stateFlow.value.activeIntentMode,
                                outcome = "stream_cfg_err",
                                code = code,
                                durMs = recorded.durationMs
                            )
                            val errorPhase = ImeLogic.classifyErrorFlags(
                                errorMessage = formatErrorWithDiagTag(
                                    streamErr.message ?: "请先完成语音 API 配置",
                                    code,
                                    sessionSid
                                ),
                                hasCachedAudio = recorded.hasValidSpeech && rememberFailedAudio(
                                    recorded.wavFile, intentOverride, translateLangOverride
                                ),
                                hasMicPermission = audioRecorder.hasRecordPermission()
                            )
                            host.stateFlow.update {
                                it.copy(
                                    voicePhase = errorPhase,
                                    hasCachedAudioForRetry = errorPhase.canRetryAudio,
                                    liveWriteStatus = LiveWriteUiStatus.INACTIVE
                                )
                            }
                            return@capture
                        }
                        if (streamErr != null) {
                            activeSessionHadStreamFallback = true
                            val fbCode = ImeDiagnosticLogger.classifyVoiceErrorCode(streamErr, "E:WS_FALLBACK")
                            ImeDiagnosticLogger.record(
                                category = "ASR_FALLBACK",
                                event = "stream_to_wav",
                                detail = "sid=$sessionSid proto=${host.repository.settings.value.sttConfig.protocol.name} code=$fbCode"
                            )
                        }

                        val candidate = streamRes.getOrNull()?.trim().orEmpty()
                        if (candidate.isNotEmpty() && !AiPipelineEngine.isHallucinatedSilence(candidate)) {
                            preTranscribed = candidate
                        }
                    }

                    if (preTranscribed == null && !recorded.hasValidSpeech) {
                        liveSession?.cancel()
                        activeComposer?.cancelSession(rollbackWrittenText = true)
                        activeComposer = null
                        activeVoiceSessionSid = ""
                        val silentCode = if (recorded.zeroFrameCount > 0 && recorded.observedGlobalPeak == 0) {
                            "E:MIC_ZERO_PCM"
                        } else {
                            "E:VAD_SILENT"
                        }
                        recordVoiceResultEvent(
                            sid = sessionSid,
                            settings = host.repository.settings.value,
                            intent = intentOverride ?: host.stateFlow.value.activeIntentMode,
                            outcome = "silent",
                            code = silentCode,
                            durMs = recorded.durationMs,
                            fallback = activeSessionHadStreamFallback
                        )
                        val errorPhase = ImeLogic.classifyErrorFlags(
                            errorMessage = formatErrorWithDiagTag(
                                "未检测到清晰说话声，请靠近麦克风重试",
                                silentCode,
                                sessionSid
                            ),
                            hasCachedAudio = false,
                            hasMicPermission = audioRecorder.hasRecordPermission()
                        )
                        host.stateFlow.update {
                            it.copy(
                                voicePhase = errorPhase,
                                isArcTranslateActive = false,
                                arcStartedFromHandsFree = false,
                                isArcCancelHovered = false,
                                streamingPartialPreview = "",
                                hasCachedAudioForRetry = false,
                                liveWriteStatus = LiveWriteUiStatus.INACTIVE
                            )
                        }
                        return@capture
                    }

                    executeVoicePipelineOnWav(
                        owner = owner,
                        wavFile = recorded.wavFile,
                        durationMs = recorded.durationMs,
                        intentOverride = intentOverride,
                        translateLangOverride = translateLangOverride,
                        preTranscribedText = preTranscribed,
                        sttTailWaitMs = tailWaitMs,
                        stopIoMs = stopIoMs,
                        releaseStartNano = releaseStartNano,
                        sessionSid = sessionSid
                    )
                },
                onFailure = { err ->
                    liveSession?.cancel()
                    activeComposer?.cancelSession(rollbackWrittenText = true)
                    activeComposer = null
                    activeVoiceSessionSid = ""
                    val recCode = ImeDiagnosticLogger.classifyVoiceErrorCode(err, "E:AUDIO_SHORT")
                    recordVoiceResultEvent(
                        sid = sessionSid,
                        settings = host.repository.settings.value,
                        intent = intentOverride ?: host.stateFlow.value.activeIntentMode,
                        outcome = "rec_fail",
                        code = recCode
                    )
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = formatErrorWithDiagTag(
                            err.message ?: "录音时间过短，请重试",
                            recCode,
                            sessionSid
                        ),
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder.hasRecordPermission()
                    )
                    host.stateFlow.update {
                        it.copy(
                            voicePhase = errorPhase,
                            isArcTranslateActive = false,
                            arcStartedFromHandsFree = false,
                            isArcCancelHovered = false,
                            streamingPartialPreview = "",
                            hasCachedAudioForRetry = errorPhase.canRetryAudio,
                            liveWriteStatus = LiveWriteUiStatus.INACTIVE
                        )
                    }
                }
            )
        }
        recordingPipeline = activePipelineJob
        // A cancelled suspension can skip both result handlers after the stream was detached.
        activePipelineJob?.invokeOnCompletion { cause ->
            owner.pauses?.cancel()
            if (cause != null) liveSession?.cancel()
        }
    }

    private fun discardReading(owner: RecordingOwner, cancel: Boolean = true) {
        if (cancel) ReadingPreview.cancel(owner.reading)
        if (owner !== voiceGeneration) return
        activeVoiceSessionSid = ""
        host.stateFlow.update { it.copy(voicePhase = VoicePhase.Idle, streamingPartialPreview = "",
            liveWriteStatus = LiveWriteUiStatus.INACTIVE, hasCachedAudioForRetry = false) }
    }

    private fun rememberFailedAudio(file: File, intent: VoiceIntentMode?, language: String?): Boolean {
        val state = host.stateFlow.value
        val selection = host.readSelectedTextSafely()
        val mode = intent ?: if (state.activeIntentMode == VoiceIntentMode.DICTATE &&
            selection.isNotBlank() && !state.ignoreSelectionForThisTurn) VoiceIntentMode.SPEAK_TO_EDIT else state.activeIntentMode
        return recovery.rememberFailure(file, state, host.repository.settings.value.manualIncognitoMode, mode,
            language, selection, state.currentEditorText)
    }

    internal suspend fun executeVoicePipelineOnWav(
        owner: RecordingOwner,
        wavFile: File,
        durationMs: Long,
        intentOverride: VoiceIntentMode? = null,
        translateLangOverride: String? = null,
        preTranscribedText: String? = null,
        sttTailWaitMs: Long = 0L,
        stopIoMs: Long = 0L,
        releaseStartNano: Long = 0L,
        sessionSid: String = activeVoiceSessionSid.ifBlank { ImeDiagnosticLogger.nextShortSessionId() }
    ) {
        if (!checkBinding(owner) || owner.delivered) return
        if (owner.readingHint != null && (owner.readingHint != readingEditor() ||
                owner.reading?.let(ReadingPreview::valid) != true)) {
            discardReading(owner)
            return
        }
        val settings = host.repository.settings.value
        val snapshot = host.stateFlow.value
        val targetPkg = snapshot.targetPackage
        val targetAppName = snapshot.targetAppName
        val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

        if (privateField()) {
            activeComposer?.cancelSession(rollbackWrittenText = false)
            activeComposer = null
            activeVoiceSessionSid = ""
            host.stateFlow.update { it.copy(voicePhase = VoicePhase.Error("隐私输入框不使用语音处理", false, false, false),
                streamingPartialPreview = "", liveWriteStatus = LiveWriteUiStatus.INACTIVE, hasCachedAudioForRetry = false) }
            return
        }
        val liveSelection = host.readSelectedTextSafely().ifBlank { snapshot.rawSelectedText }

        val resolvedIntent = when {
            intentOverride == VoiceIntentMode.SPEAK_TO_EDIT -> VoiceIntentMode.DICTATE
            intentOverride != null -> intentOverride
            snapshot.activeIntentMode == VoiceIntentMode.TRANSLATE -> VoiceIntentMode.TRANSLATE
            snapshot.activeIntentMode == VoiceIntentMode.HELP_ME_WRITE -> VoiceIntentMode.HELP_ME_WRITE
            else -> VoiceIntentMode.DICTATE
        }
        val unified = resolvedIntent == VoiceIntentMode.DICTATE
        val isSpeakToEdit = unified && owner.selection.isNotBlank()
        val targetTranslateLang = if (resolvedIntent == VoiceIntentMode.TRANSLATE) {
            (translateLangOverride ?: settings.activeTranslateTarget).ifBlank { "English (US)" }
        } else {
            ""
        }

        val composer = activeComposer
        val surroundingContext = if (unified || snapshot.isIncognitoMode || settings.manualIncognitoMode) {
            ""
        } else if (composer != null && !composer.wasFrozenDuringSession) {
            preSessionSurroundingContext
        } else {
            host.readSurroundingBeforeCursor(80)
        }

        val finishTask = when (resolvedIntent) {
            VoiceIntentMode.DICTATE -> AiTask.DICTATE
            VoiceIntentMode.SPEAK_TO_EDIT -> AiTask.SPEAK_TO_EDIT
            VoiceIntentMode.HELP_ME_WRITE -> AiTask.HELP_ME_WRITE
            VoiceIntentMode.TRANSLATE -> AiTask.TRANSLATE
        }
        val finishRoutePlan = host.aiEngine.resolveRoutePlan(task = finishTask, settings = settings)

        // Even a provider-finalized clause can be revised by speech later in the recording.
        // No raw flush at stop. A non-unified mode change may still own a legacy draft.
        if (composer != null && !unified) composer.cancelSession(rollbackWrittenText = true)
        activeComposer = null

        val initialStage = when {
            finishRoutePlan.asr is AsrRoute.Local && !preTranscribedText.isNullOrBlank() -> PipelineStage.POLISHING_LLM
            finishRoutePlan.asr is AsrRoute.Local -> PipelineStage.TRANSCRIBING_STT
            settings.pipelineMode == PipelineMode.MULTIMODAL_DIRECT -> PipelineStage.MULTIMODAL_PROCESSING
            !preTranscribedText.isNullOrBlank() -> PipelineStage.POLISHING_LLM
            else -> PipelineStage.TRANSCRIBING_STT
        }

        val isZhLocale = AppStrings.isChinese(settings.appLanguage)
        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.Processing(
                    stageText = ImeLogic.stageDisplayTextForIntent(
                        stage = initialStage,
                        intentMode = resolvedIntent,
                        targetLanguage = targetTranslateLang,
                        isChineseLocale = isZhLocale
                    )
                ),
                isArcTranslateActive = false,
                arcStartedFromHandsFree = false,
                isArcCancelHovered = false,
                streamingPartialPreview = "",
                hasCachedAudioForRetry = false,
                liveWriteStatus = activeComposer?.uiStatus ?: LiveWriteUiStatus.INACTIVE
            )
        }

        val activeAttitudeInstruction = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) {
            snapshot.selectedHelpWritePreset?.instruction.orEmpty()
        } else {
            ""
        }

        val pipelineContext = currentCoroutineContext()
        val pipelineResult = voiceStep { host.aiEngine.processVoiceAudio(
            wavFile = wavFile,
            settings = settings,
            activeStyle = activeStyle,
            targetAppName = targetAppName,
            selectedText = "",
            routeSpeech = unified,
            transcriptOnly = unified && (owner.reading != null || speech.awaitingAnswer),
            surroundingBeforeCursor = surroundingContext,
            intentMode = resolvedIntent,
            translateTargetLanguage = targetTranslateLang.ifBlank { settings.activeTranslateTarget },
            preTranscribedText = preTranscribedText,
            sttTailWaitMs = sttTailWaitMs,
            attitudeInstruction = activeAttitudeInstruction,
            editorDraft = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE) snapshot.currentEditorText.trim() else "",
            targetPackage = targetPkg,
            onStageChanged = stageUpdate@{ stage ->
                if (owner !== voiceGeneration) return@stageUpdate
                host.stateFlow.update { curr ->
                    if (!pipelineContext.isActive || owner !== voiceGeneration) return@update curr
                    curr.copy(
                        voicePhase = VoicePhase.Processing(
                            stageText = ImeLogic.stageDisplayTextForIntent(
                                stage = stage,
                                intentMode = resolvedIntent,
                                targetLanguage = targetTranslateLang,
                                isChineseLocale = isZhLocale
                            )
                        )
                    )
                }
            }
        ) }

        currentCoroutineContext().ensureActive()
        if (!claimRecordingFinal(owner)) return
        pipelineResult.fold(
            onSuccess = { exec ->
                val marker = owner.reading
                if (marker != null) {
                    if (owner.token != host.stateFlow.value.inputSessionToken || privateField() ||
                        owner.readingHint != readingEditor() || !ReadingPreview.valid(marker)) {
                        discardReading(owner)
                        return
                    }
                    val find = if (unified) ReadingPreview.findQuery(marker, exec.rawTranscript) else null
                    if (find != null) {
                        discardReading(owner, cancel = false)
                        ReadingPreview.finishFind(marker, find)
                        return
                    }
                    val operation = if (unified) ReadingSpeech.operation(exec.rawTranscript) else null
                    if (operation != null) {
                        // Release IME state before a synchronous Activity callback hides the keyboard.
                        discardReading(owner, cancel = false)
                        ReadingPreview.finish(marker, operation)
                        return
                    }
                }
                val editor = owner.binding.get()?.let { ic -> VoiceEditor.android(ic, selectionEnd = {
                    owner.selectionRange?.takeIf { it.first != it.last && it == lastSelection }?.last
                }) {
                    stillBound(owner) && owner.token == host.stateFlow.value.inputSessionToken && canRevise() &&
                        (!unified || settings == host.repository.settings.value) &&
                        (owner.document?.selectionOnly != true || selectionUnchanged(owner))
                } }
                val raw = exec.rawTranscript
                val originalDoc = owner.document
                val useModel = unified && marker == null && !exec.modeSummary.startsWith("口令展开") &&
                    (settings.llmConfig.enabled || settings.pipelineMode == PipelineMode.MULTIMODAL_DIRECT ||
                        finishRoutePlan.text is TextRoute.Local || finishRoutePlan.text is TextRoute.CloudMultimodalTextFallback)
                fun unchanged() = stillBound(owner) && canRevise() && selectionUnchanged(owner) &&
                    owner.token == host.stateFlow.value.inputSessionToken && settings == host.repository.settings.value &&
                    !host.stateFlow.value.ignoreSelectionForThisTurn && originalDoc != null && editor?.read() == originalDoc
                val semanticStart = System.nanoTime()
                var reviewDismissed = false
                val planned = when {
                    !unified || exec.modeSummary.startsWith("口令展开") -> VoiceResult.Insert(exec.finalOutput)
                    speech.localControl(raw) -> speech.route(raw, raw, originalDoc)
                    // Explicit raw/offline dictation retains its existing local-only controls.
                    // A failure of an enabled model never falls through to this branch.
                    !useModel -> speech.route(raw, raw, originalDoc, canPreviewSource = { settings.useSurroundingContext && unchanged() })
                    originalDoc == null -> speech.unavailable(raw, null, editorUnreadable = true)
                    composer?.wasFrozenDuringSession == true || !unchanged() ->
                        VoiceResult.Hold("未能核对输入位置，请重新选择", "")
                    originalDoc.selected && !settings.useSurroundingContext ->
                        VoiceResult.Hold("未授权使用选区，原文未改", "")
                    else -> {
                        host.stateFlow.update { it.copy(voicePhase = VoicePhase.Processing("正在理解整段口述…")) }
                        speech.semanticTurn(raw, originalDoc, settings.useSurroundingContext, ::unchanged) { card ->
                            awaitReview(card, ::unchanged).also { reviewDismissed = it < 0 }
                        }.resolve { input ->
                            check(unchanged())
                            val result = host.aiEngine.semanticFinal(settings, input)
                            if (stillBound(owner) && !privateField()) recordTokenUsageIfAllowed(
                                result.tokenUsage, result.modelName, TokenFeatureKeys.fromVoiceIntent(resolvedIntent, false))
                            result.text
                        }.also(speech::rememberChoices)
                    }
                }
                val semanticMs = (System.nanoTime() - semanticStart) / 1_000_000L
                currentCoroutineContext().ensureActive()
                if (!checkBinding(owner)) return
                if (marker != null && (owner.readingHint != readingEditor() || !ReadingPreview.finish(marker, null))) {
                    discardReading(owner)
                    return
                }
                if (privateField() || (unified && owner.token != host.stateFlow.value.inputSessionToken)) {
                    cancelRecordingOrProcessing()
                    return
                }
                val preface = (planned as? VoiceResult.Prefaced)?.insertion
                val routed = (planned as? VoiceResult.Prefaced)?.action ?: planned
                val edit = routed as? VoiceResult.Edit
                val generated = edit?.takeIf { it.generated }?.patch?.value
                val revisedSpeech = edit?.takeIf { it.spokenUndo != null }?.patch?.value
                val finalOutput = (routed as? VoiceResult.Insert)?.text ?: generated ?: revisedSpeech ?: preface?.value ?: exec.rawTranscript
                val displayLatencyMs = ImeLogic.resolveSuccessToastElapsedMs(
                    pipelineLatencyMs = exec.latencyMs + semanticMs,
                    recordingDurationMs = durationMs
                )
                val commitStartNano = System.nanoTime()
                val original = owner.document
                val recoveryDraft = generated ?: revisedSpeech ?: (routed as? VoiceResult.Hold)?.draft ?: exec.rawTranscript
                fun recover(reason: String, draft: String = recoveryDraft) {
                    activeVoiceSessionSid = ""
                    host.stateFlow.update { it.copy(voicePhase = VoicePhase.Error(reason, false, false, false,
                        recoveryText = draft), liveWriteStatus = LiveWriteUiStatus.INACTIVE, streamingPartialPreview = "") }
                }
                if (preface != null) {
                    // Only the dictated prefix belongs at the caret. Never combine distant
                    // changes by replacing the intervening document. Verify both steps.
                    val inserted = selectionUnchanged(owner) && editor?.replace(preface) == true
                    if (!checkBinding(owner) || privateField() || owner.token != host.stateFlow.value.inputSessionToken) return
                    if (!inserted) {
                        speech.cancelChoice()
                        return recover("请核对本次口述，未继续操作", preface.value)
                    }
                    speech.recorded(preface, true)
                    host.clearAutoLearnBaseline()
                }
                if (routed is VoiceResult.Select) {
                    val range = routed.range
                    val selected = selectionUnchanged(owner) && editor?.highlight(range) == true
                    if (!checkBinding(owner) || privateField() || owner.token != host.stateFlow.value.inputSessionToken) return
                    if (!selected) return recover("未能核对选区，请检查光标位置", "")
                    lastSelection = (range.before.offset + range.at)..(range.before.offset + range.end)
                    speech.selected(routed)
                    activeVoiceSessionSid = ""
                    val message = if (routed.restoring) "已还原位置" else "已选中，可说取消选中"
                    host.stateFlow.update { it.copy(voicePhase = VoicePhase.SuccessToast(message, displayLatencyMs),
                        rawSelectedText = range.old, textEditSelectedCharCount = range.old.length,
                        ignoreSelectionForThisTurn = false, streamingPartialPreview = "",
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE) }
                    scheduleToastReset()
                    return
                }
                if (routed is VoiceResult.Hold) {
                    if (reviewDismissed && unchanged()) {
                        activeVoiceSessionSid = ""
                        host.stateFlow.update { it.copy(voicePhase = VoicePhase.Idle,
                            liveWriteStatus = LiveWriteUiStatus.INACTIVE, streamingPartialPreview = "") }
                        return
                    }
                    return recover(routed.reason, routed.draft)
                } else if (routed is VoiceResult.Edit) {
                    val applied = selectionUnchanged(owner) && editor?.replace(routed.patch) == true
                    if (!checkBinding(owner)) return
                    if (privateField() || owner.token != host.stateFlow.value.inputSessionToken) {
                        cancelRecordingOrProcessing()
                        return
                    }
                    if (!applied) {
                        val live = editor?.read()
                        if (live != null && live.start >= 0 && !live.selected && selectionUnchanged(owner)) {
                            val caret = live.offset + live.start
                            lastSelection = caret..caret
                            host.stateFlow.update { it.copy(rawSelectedText = "", textEditSelectedCharCount = 0) }
                        }
                        if (preface != null) return recover("口述已写入，未能核对后续修改，请检查原文", "")
                        return recover(if (generated != null) "请核对选区，未写入时可复制成稿替换原文" else "无法核对修改，请检查原文")
                    }
                    val caret = routed.patch.before.offset + routed.patch.at + routed.patch.value.length
                    lastSelection = if (routed.patch.before.selectionOnly) null else caret..caret
                    val canUndo = !routed.undo && !routed.patch.before.selectionOnly
                    if (canUndo) speech.recorded(routed.patch, routed.generated || routed.spokenUndo != null, routed.spokenUndo) else speech.forget()
                    host.clearAutoLearnBaseline()
                    verifiedUndo = if (canUndo) UndoSnapshot("", 0, verifiedVoiceOnly = true) else null
                    verifiedUndo?.let(host::pushUndoSnapshot)
                    host.stateFlow.update { it.copy(voicePhase = VoicePhase.SuccessToast(
                        if (routed.undo) "已撤销" else if (canUndo) "已修改，可说撤销" else "已修改", displayLatencyMs),
                        rawSelectedText = "", textEditSelectedCharCount = 0, undoSnapshot = verifiedUndo,
                        voiceSubPanel = VoiceSubPanel.NONE, activeIntentMode = VoiceIntentMode.DICTATE,
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE) }
                    scheduleToastReset()
                } else if (unified && useModel && routed is VoiceResult.Insert) {
                    if (!commitModelInsert(owner, routed, settings, displayLatencyMs)) return
                } else {
                    val updated = if (resolvedIntent == VoiceIntentMode.HELP_ME_WRITE && snapshot.currentEditorText.isNotBlank()) {
                        val replaced = replaceFullEditorTextSafely(finalOutput, snapshot.currentEditorText)
                        if (replaced) {
                            host.stateFlow.update {
                                it.copy(
                                    voicePhase = VoicePhase.SuccessToast(
                                        preview = formatSuccessToastPreview(finalOutput),
                                        latencyMs = displayLatencyMs
                                    ),
                                    voiceSubPanel = VoiceSubPanel.NONE,
                                    activeIntentMode = VoiceIntentMode.DICTATE,
                                    currentEditorText = finalOutput,
                                    selectedHelpWritePreset = null,
                                    undoSnapshot = host.peekTopUndoSnapshot(),
                                    rawSelectedText = "",
                                    ignoreSelectionForThisTurn = false,
                                    liveWriteStatus = LiveWriteUiStatus.INACTIVE
                                )
                            }
                            scheduleToastReset()
                        }
                        replaced
                    } else {
                        if (unified && (owner.selection.isNotEmpty() || liveSelection.isNotEmpty() ||
                                original?.selected == true || editor?.read()?.selected == true ||
                                host.stateFlow.value.textEditSelectedCharCount > 0 || lastSelection?.let { it.first != it.last } == true)) {
                            return recover("选区未改动，可复制口述或说出修改要求", finalOutput)
                        }
                        if (!checkBinding(owner)) return
                        commitResolvedOutput(finalOutput, liveSelection, displayLatencyMs, resolvedIntent)
                    }
                    if (!updated) {
                        if (unified) return recover("请核对输入框，口述已保留", finalOutput)
                        activeVoiceSessionSid = ""
                        if (snapshot.isIncognitoMode || settings.manualIncognitoMode) runCatching { wavFile.delete() }
                        return
                    }
                }
                if (unified && !useModel && stillBound(owner) && routed is VoiceResult.Insert) {
                    val after = editor?.read()
                    val at = original?.start?.takeIf { it >= 0 } ?: ((after?.start ?: -1) - finalOutput.length)
                    val patch = if (original != null && at in 0..original.text.length) VoicePatch(original, at, "", finalOutput) else null
                    if (patch != null && patch.after == after) speech.recorded(patch, true, routed.undoText)
                    else speech.forget()
                }
                val commitDoneNano = System.nanoTime()
                val commitMs = ((commitDoneNano - commitStartNano) / 1_000_000L).coerceAtLeast(1L)
                val postReleaseE2eMs = if (releaseStartNano > 0L) {
                    ((commitDoneNano - releaseStartNano) / 1_000_000L).coerceAtLeast(1L)
                } else {
                    exec.latencyMs
                }
                val isIncognito = host.stateFlow.value.isIncognitoMode ||
                    settings.manualIncognitoMode ||
                    ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                if (isIncognito) {
                    runCatching { wavFile.delete() }
                } else {
                    val voiceTrace = VoiceLatencyTraceAssembler.assemble(
                        micInitMs = lastSessionMicInitMs,
                        recordingDurationMs = durationMs,
                        firstPartialMs = lastSessionFirstPartialMs,
                        hadStreamingSession = lastSessionHadStreaming,
                        stopIoMs = stopIoMs,
                        commitMs = commitMs,
                        measuredPostReleaseMs = postReleaseE2eMs,
                        exec = exec,
                        hostAppName = targetAppName
                    )
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.fromVoiceIntent(
                            intent = resolvedIntent,
                            isMultimodalAudio = settings.pipelineMode == PipelineMode.MULTIMODAL_DIRECT
                        ),
                        settings = settings
                    )
                    val historyAudioFile = host.archiveWavForHistory(wavFile, settings.historyRetention)
                    host.repository.addHistory(
                        HistoryRecord(
                            targetAppName = targetAppName,
                            targetPackage = targetPkg,
                            styleName = activeStyle.name,
                            isSpeakToEdit = isSpeakToEdit,
                            intentMode = resolvedIntent,
                            translateTargetLanguage = targetTranslateLang,
                            originalSelectedText = "",
                            rawTranscript = exec.rawTranscript,
                            polishedText = finalOutput,
                            durationMs = durationMs,
                            latencyMs = voiceTrace.postReleaseTotalMs,
                            modeLabel = exec.modeSummary,
                            audioFilePath = if (historyAudioFile != wavFile) historyAudioFile.absolutePath else "",
                            executionSource = exec.executionSource.name,
                            voiceTrace = voiceTrace
                        )
                    )
                }
                recordVoiceResultEvent(
                    sid = sessionSid,
                    settings = settings,
                    intent = resolvedIntent,
                    outcome = "ok",
                    code = "OK",
                    durMs = durationMs,
                    fallback = activeSessionHadStreamFallback,
                    rawLen = exec.rawTranscript.length,
                    finalLen = finalOutput.length,
                    route = exec.executionSource.name
                )
                activeVoiceSessionSid = ""
                if (host.repository.isImeWindowVisible.value) {
                    warmVoiceConnectionsInBackground()
                }
            },
            onFailure = { err ->
                activeComposer?.cancelSession(rollbackWrittenText = false)
                activeComposer = null
                activeVoiceSessionSid = ""
                val failCode = ImeDiagnosticLogger.classifyVoiceErrorCode(err, "E:PIPELINE")
                recordVoiceResultEvent(
                    sid = sessionSid,
                    settings = settings,
                    intent = resolvedIntent,
                    outcome = "fail",
                    code = failCode,
                    durMs = durationMs,
                    fallback = activeSessionHadStreamFallback
                )
                host.performHaptic(strong = true)
                val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                val errorPhase = ImeLogic.classifyErrorFlags(
                    errorMessage = formatErrorWithDiagTag(
                        err.message ?: "语音处理失败，请检查网络或 API 配置",
                        failCode,
                        sessionSid
                    ),
                    hasCachedAudio = recovery.rememberFailure(wavFile, snapshot,
                        settings.manualIncognitoMode || host.repository.settings.value.manualIncognitoMode,
                        resolvedIntent, targetTranslateLang, liveSelection, snapshot.currentEditorText),
                    hasMicPermission = audioRecorder?.hasRecordPermission() == true
                )
                host.stateFlow.update {
                    it.copy(
                        voicePhase = errorPhase,
                        hasCachedAudioForRetry = errorPhase.canRetryAudio,
                        liveWriteStatus = LiveWriteUiStatus.INACTIVE
                    )
                }
            }
        )
    }

    fun runQuickEditChip(chip: QuickEditChip) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        val liveSelected = host.readSelectedTextSafely().ifBlank { host.stateFlow.value.effectiveSelectedText }
        if (liveSelected.isBlank()) {
            if (chip.id == "typed_inline_edit") {
                val snap = host.stateFlow.value
                val isPassword = ImeLogic.isPasswordEditorInputType(snap.currentInputType)
                val fullDraft = if (isPassword) "" else host.readFullEditorTextSafely().ifEmpty { snap.currentEditorText }
                if (fullDraft.isNotEmpty()) {
                    runHelpWriteDraftTransform(
                        HelpWritePromptPreset(
                            id = "typed_draft_transform",
                            label = chip.label,
                            instruction = chip.instruction
                        )
                    )
                } else {
                    host.showQuickActionToast("请先选中或输入待改写的文字")
                }
            }
            return
        }

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val inlineExtra = snapshot.aiInlineInputBuffer.trim()
            val effectiveInstruction = if (inlineExtra.isNotEmpty() && chip.id != "typed_inline_edit") {
                "${chip.instruction}；补充要求：$inlineExtra"
            } else {
                chip.instruction
            }
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Processing(stageText = "${chip.label}中..."),
                    aiInlineInputTarget = null,
                    aiInlineInputBuffer = "",
                    aiInlineInputCursor = 0
                )
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = liveSelected,
                explicitInstruction = effectiveInstruction,
                targetAppName = targetAppName,
                targetPackage = targetPkg
            )

            currentCoroutineContext().ensureActive()
            transformResult.fold(
                onSuccess = { exec ->
                    val finalOutput = exec.finalOutput
                    if (!commitPipelineOutput(finalOutput, liveSelected, exec.latencyMs)) return@launch
                    val isQuickEditIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isQuickEditIncognito) {
                        recordTokenUsageIfAllowed(
                            usage = exec.tokenUsage,
                            modelName = exec.modelName,
                            featureKey = TokenFeatureKeys.SPEAK_TO_EDIT,
                            settings = settings
                        )
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = true,
                                intentMode = VoiceIntentMode.SPEAK_TO_EDIT,
                                translateTargetLanguage = "",
                                originalSelectedText = liveSelected,
                                rawTranscript = "[快捷改写] ${chip.label}",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "改写失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    fun runHelpWritePreset(preset: HelpWritePromptPreset) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val existingSel = host.readSelectedTextSafely()
            val inlineExtra = snapshot.aiInlineInputBuffer.trim()
            val effectivePresetInstruction = if (inlineExtra.isNotEmpty() && preset.id != "typed_help_write") {
                "${preset.instruction}\n\n具体主题与核心要点：\n$inlineExtra"
            } else {
                preset.instruction
            }
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Processing(stageText = "正在起草：${preset.label}..."),
                    aiInlineInputTarget = null,
                    aiInlineInputBuffer = "",
                    aiInlineInputCursor = 0
                )
            }

            val draftInstruction =
                "请忽略<selected_text>中的占位文字，直接根据以下写作需求起草完整、自然得体、可直接发送的成稿正文（绝不输出任何寒暄或解释）：$effectivePresetInstruction"

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = preset.label,
                explicitInstruction = draftInstruction,
                targetAppName = targetAppName,
                targetPackage = targetPkg
            )

            currentCoroutineContext().ensureActive()
            transformResult.fold(
                onSuccess = { exec ->
                    val finalOutput = exec.finalOutput
                    if (!commitPipelineOutput(finalOutput, existingSel, exec.latencyMs)) return@launch
                    val isPresetIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isPresetIncognito) {
                        recordTokenUsageIfAllowed(
                            usage = exec.tokenUsage,
                            modelName = exec.modelName,
                            featureKey = TokenFeatureKeys.HELP_ME_WRITE,
                            settings = settings
                        )
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = false,
                                intentMode = VoiceIntentMode.HELP_ME_WRITE,
                                translateTargetLanguage = "",
                                originalSelectedText = "",
                                rawTranscript = "[帮我写灵感] ${preset.instruction}",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "起草失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    /** An old recording may contain an edit command, even if ASR failed before we saw it. */
    private fun sameRetryDocument(owner: RecordingOwner, current: VoiceDocument?): Boolean {
        val original = owner.document?.takeIf { it.start >= 0 } ?: return false
        if (current != original) return false
        val expected = if (original.selectionOnly) {
            // A selection-only host cannot distinguish two identical selections by text.
            owner.selectionRange?.takeIf { it.first != it.last } ?: return false
        } else (original.offset + original.start)..(original.offset + original.end)
        return lastSelection?.let { it == expected } ?: !original.selectionOnly
    }

    fun retryLastAudio() {
        if (releasingRecorder) return
        val state = host.stateFlow.value
        val error = state.voicePhase as? VoicePhase.Error ?: return
        if (!error.canRetryAudio || wavOwner?.isCompleted == false) return
        val manual = host.repository.settings.value.manualIncognitoMode
        val previous = voiceGeneration
        if (previous.readingHint != readingEditor() || (previous.readingHint != null &&
                previous.reading?.let(ReadingPreview::valid) != true)) {
            dismissErrorBanner()
            return
        }
        val ticket = recovery.current(state, manual)?.let { pending ->
            val live = previous.binding.get()?.takeIf {
                stillBound(previous) && previous.token == state.inputSessionToken && !privateField()
            }?.let(VoiceDocument::read)
            if (!sameRetryDocument(previous, live) ||
                (pending.intent == VoiceIntentMode.HELP_ME_WRITE && pending.draft != state.currentEditorText)) {
                recovery.clear()
                null
            } else {
                val draft = if (pending.intent == VoiceIntentMode.HELP_ME_WRITE) host.readFullEditorTextSafely() else ""
                recovery.forRetry(state, manual, host.readSelectedTextSafely(), draft)
            }
        }
        if (ticket == null) return showRetryContextChanged()

        val wavFile = ticket.file
        host.performKeyFeedback(strong = false)
        val owner = beginRecordingGeneration()
        prepareSpeech(owner, ticket.selection)
        // Preparing a new generation reads the editor again. Never adopt a newly
        // focused editor or range that changed while the retry was being prepared.
        if (owner.binding.get() !== previous.binding.get() || owner.token != previous.token ||
            owner.readingHint != previous.readingHint || !sameRetryDocument(previous, owner.document) ||
            !stillBound(owner) || privateField()) {
            ReadingPreview.cancel(owner.reading)
            runCatching { wavFile.delete() }
            return showRetryContextChanged()
        }
        val estimatedDurationMs = ((ticket.bytes - 44L) * 1000L) / (WavAudioRecorder.SAMPLE_RATE * 2L)
        activePipelineJob?.cancel()
        activePipelineJob = withAudioFile {
            executeVoicePipelineOnWav(owner, wavFile, estimatedDurationMs, ticket.intent, ticket.language)
        }
        recordingPipeline = activePipelineJob
    }

    private fun showRetryContextChanged() {
        host.stateFlow.update {
            it.copy(voicePhase = VoicePhase.Error("录音或编辑内容已变化，请重新说话", false, false, false),
                hasCachedAudioForRetry = false)
        }
    }

    fun dismissErrorBanner() {
        if (host.stateFlow.value.voicePhase !is VoicePhase.Error) return
        retireVoiceInsert()
        speech.cancelChoice()
        ReadingPreview.cancel(voiceGeneration.reading)
        recovery.clear()
        host.performKeyFeedback(strong = false)
        host.stateFlow.update {
            if (it.voicePhase is VoicePhase.Error) {
                it.copy(voicePhase = VoicePhase.Idle, hasCachedAudioForRetry = false)
            } else {
                it
            }
        }
    }

    internal fun reportDraftFailure(outcome: ComposerFinalizeOutcome, wavFile: File) {
        val message = when (outcome.failure) {
            DraftFailure.ORIGINAL_VERIFIED -> "未能替换，已核对原文仍在"
            DraftFailure.RESTORED -> "替换失败，已恢复原文"
            else -> "无法确认写入结果，请核对输入框"
        }
        val state = host.stateFlow.value
        val privateField = state.isIncognitoMode || host.repository.settings.value.manualIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(state.currentInputType)
        if (privateField) runCatching { wavFile.delete() }
        activeVoiceSessionSid = ""
        host.clearAutoLearnBaseline()
        host.stateFlow.update {
            it.copy(voicePhase = VoicePhase.Error(message, false, false, false,
                recoveryText = if (!privateField && outcome.failure == DraftFailure.UNVERIFIED) outcome.rawWrittenText else ""),
                liveWriteStatus = LiveWriteUiStatus.INACTIVE, streamingPartialPreview = "")
        }
    }

    private fun commitModelInsert(
        owner: RecordingOwner, routed: VoiceResult.Insert, settings: AppSettings, latencyMs: Long
    ): Boolean {
        if (!checkBinding(owner)) return false
        val ic = owner.binding.get() ?: return false
        val insert = owner.insert
        val patch = owner.document?.let { VoicePatch(it, it.start, "", routed.text) }
        fun current(): Boolean {
            val state = host.stateFlow.value
            return stillBound(owner) && owner.token == state.inputSessionToken && canRevise() &&
                settings == host.repository.settings.value && !state.ignoreSelectionForThisTurn &&
                state.textEditSelectedCharCount == 0 && state.rawSelectedText.isEmpty()
        }
        val result = if (insert == null || patch == null) VoiceInsert.Result.NOT_ATTEMPTED
            else insert.attempt(ic, patch, ::current)
        if (!checkBinding(owner)) return false
        if (privateField() || owner.token != host.stateFlow.value.inputSessionToken) {
            cancelRecordingOrProcessing()
            return false
        }
        if (result == VoiceInsert.Result.VERIFIED_APPLIED) {
            confirmInsert(checkNotNull(patch), routed.undoText, latencyMs)
            return true
        }
        activeVoiceSessionSid = ""
        val unknown = result == VoiceInsert.Result.ATTEMPTED_UNKNOWN
        if (unknown) {
            // A still-visible prior document is not evidence that the last attempt failed.
            speech.forget()
            verifiedUndo = null
            host.retireVoiceUndo()
            host.clearAutoLearnBaseline()
        } else {
            // No IPC: do not infer prior material, but explicit undo can still re-prove it.
            speech.forgetMaterial()
        }
        val error = VoicePhase.Error(if (unknown) "未能核对写入，请检查原文，勿重复提交"
            else "输入位置未核对，未自动写入，可复制口述", false, false, false, recoveryText = routed.text)
        val top = host.peekTopUndoSnapshot()
        host.stateFlow.update { it.copy(voicePhase = error, liveWriteStatus = LiveWriteUiStatus.INACTIVE,
            undoSnapshot = top?.takeUnless { marker -> marker.verifiedVoiceOnly && marker !== verifiedUndo },
            streamingPartialPreview = "") }
        if (unknown && insert != null && patch != null && insert.canObserve()) {
            // Not a child of withAudioFile: never hold the scratch WAV, processing gate or retry
            // ticket. A late echo may only promote this exact warning, never replay the pipeline.
            owner.observation = host.scope.launch {
                fun observing() = isActive && host.stateFlow.value.voicePhase === error && current()
                for (wait in longArrayOf(40, 80)) {
                    delay(wait)
                    if (!observing() || !insert.canObserve()) break
                    val connection = owner.binding.get() ?: break
                    if (insert.reconcile(connection, patch, ::observing) == VoiceInsert.Result.VERIFIED_APPLIED) {
                        if (observing()) confirmInsert(patch, routed.undoText, latencyMs)
                        break
                    }
                }
            }
        }
        return false
    }

    private fun confirmInsert(patch: VoicePatch, undoText: String?, latencyMs: Long) {
        val caret = patch.before.offset + patch.at + patch.value.length
        lastSelection = caret..caret
        // Use the snapshot just proved. Another read can be stale again.
        speech.recorded(patch, true, undoText)
        verifiedUndo = UndoSnapshot("", 0, verifiedVoiceOnly = true)
        host.pushUndoSnapshot(verifiedUndo)
        onExternalCommitToEngine(patch.value)
        host.onDictationCommittedForAutoLearn(patch.after.text)
        host.performHaptic(strong = true)
        host.stateFlow.update { it.copy(voicePhase = VoicePhase.SuccessToast(
            formatSuccessToastPreview(patch.value), latencyMs), undoSnapshot = verifiedUndo,
            activeIntentMode = VoiceIntentMode.DICTATE, voiceSubPanel = VoiceSubPanel.NONE,
            liveWriteStatus = LiveWriteUiStatus.INACTIVE, streamingPartialPreview = "") }
        scheduleToastReset()
    }

    // Keep the Boolean conversion out of the large suspend method (see proguard-rules.pro).
    private fun commitResolvedOutput(
        finalText: String,
        overwrittenSelection: String,
        latencyMs: Long,
        resolvedIntent: VoiceIntentMode
    ): Boolean = commitPipelineOutput(
        finalText, overwrittenSelection, latencyMs, verifiedVoice = resolvedIntent == VoiceIntentMode.DICTATE
    )

    fun commitPipelineOutput(
        finalText: String,
        overwrittenSelection: String,
        latencyMs: Long,
        verifiedVoice: Boolean = false
    ): Boolean {
        if (ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)) return edits.rejected()
        val beforeBeforeCommit = if (overwrittenSelection.isEmpty()) {
            host.readSurroundingBeforeCursor(1)
        } else {
            ""
        }
        val microCfg = host.repository.settings.value.safeMicroTypography()
        val effectiveFinalText = if (microCfg.hasAnyActiveRule) {
            com.typefree.core.ai.MicroTypographyFormatter.format(
                text = finalText,
                config = microCfg,
                targetPackageOrBundleId = host.stateFlow.value.targetPackage,
                surroundingBeforeChar = beforeBeforeCommit.lastOrNull()
            )
        } else {
            finalText
        }
        val owner = voiceGeneration
        val ic = host.currentInputConnection()
        if (!ic.tryBatch {
                val selected = runCatching { getSelectedText(0)?.toString() }.getOrNull().orEmpty()
                selected == overwrittenSelection && this === host.currentInputConnection() &&
                    (!verifiedVoice || (stillBound(owner) && owner.token == host.stateFlow.value.inputSessionToken && !privateField())) &&
                    commitText(effectiveFinalText, 1)
            }) {
            recordCommitError(site = "commitPipelineOutput", icWasNull = ic == null, textLen = effectiveFinalText.length)
            return edits.rejected()
        }

        val fullBufferAfterCommit = host.readFullEditorTextSafely().ifBlank { effectiveFinalText }
        host.onDictationCommittedForAutoLearn(fullBufferAfterCommit)

        host.performHaptic(strong = true)
        onExternalCommitToEngine(effectiveFinalText)
        val undo = ImeLogic.createUndoSnapshot(
            committedText = effectiveFinalText,
            replacedSelection = overwrittenSelection
        )
        val marker = if (verifiedVoice) undo?.copy(verifiedVoiceOnly = true) else undo
        if (verifiedVoice) verifiedUndo = marker
        host.pushUndoSnapshot(marker)

        host.stateFlow.update {
            it.copy(
                voicePhase = VoicePhase.SuccessToast(
                    preview = formatSuccessToastPreview(effectiveFinalText),
                    latencyMs = latencyMs
                ),
                voiceSubPanel = VoiceSubPanel.NONE,
                activeIntentMode = VoiceIntentMode.DICTATE,
                currentEditorText = effectiveFinalText,
                selectedHelpWritePreset = null,
                aiInlineInputTarget = null,
                aiInlineInputBuffer = "",
                aiInlineInputCursor = 0,
                undoSnapshot = host.peekTopUndoSnapshot(),
                rawSelectedText = "",
                ignoreSelectionForThisTurn = false,
                liveWriteStatus = LiveWriteUiStatus.INACTIVE
            )
        }
        scheduleToastReset()
        return true
    }

    fun replaceFullEditorTextSafely(finalOutput: String, originalText: String = host.readFullEditorTextSafely()): Boolean =
        edits.replace(finalOutput, originalText)

    fun runHelpWriteDraftTransform(preset: HelpWritePromptPreset) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = false)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val snapshot = host.stateFlow.value
            val isPassword = ImeLogic.isPasswordEditorInputType(snapshot.currentInputType)
            val originalDraft = if (isPassword) "" else host.readFullEditorTextSafely().ifEmpty { snapshot.currentEditorText }
            val currentDraft = originalDraft.trim()
            if (currentDraft.isEmpty()) return@launch

            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)
            val inlineExtra = snapshot.aiInlineInputBuffer.trim()
            val effectiveDraftInstr = if (inlineExtra.isNotEmpty() && preset.id != "typed_draft_transform") {
                "${preset.instruction}；补充要求：$inlineExtra"
            } else {
                preset.instruction
            }

            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Processing(stageText = "正在${preset.label}..."),
                    aiInlineInputTarget = null,
                    aiInlineInputBuffer = "",
                    aiInlineInputCursor = 0
                )
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = currentDraft,
                explicitInstruction = effectiveDraftInstr,
                targetAppName = targetAppName,
                targetPackage = targetPkg
            )

            currentCoroutineContext().ensureActive()
            transformResult.fold(
                onSuccess = { exec ->
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.HELP_ME_WRITE,
                        settings = settings
                    )
                    val finalOutput = exec.finalOutput
                    if (!replaceFullEditorTextSafely(finalOutput = finalOutput, originalText = originalDraft)) return@launch
                    host.stateFlow.update {
                        it.copy(
                            voicePhase = VoicePhase.SuccessToast(
                                preview = ImeLogic.formatSelectionPreview(finalOutput, 24),
                                latencyMs = exec.latencyMs
                            ),
                            tabMode = KeyboardTabMode.QWERTY,
                            voiceSubPanel = VoiceSubPanel.NONE,
                            currentEditorText = finalOutput,
                            selectedHelpWritePreset = null,
                            undoSnapshot = host.peekTopUndoSnapshot(),
                            rawSelectedText = "",
                            ignoreSelectionForThisTurn = false,
                            liveWriteStatus = LiveWriteUiStatus.INACTIVE
                        )
                    }
                    scheduleToastReset()
                    host.showQuickActionToast(
                        AppStrings.pick(
                            host.repository.settings.value.appLanguage,
                            "✓ 已一键成稿 · 可点 ↶ 撤回",
                            "✓ Draft inserted · Tap ↶ to undo",
                            "✓ 已一鍵成稿 · 可點 ↶ 復原"
                        )
                    )
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: AppStrings.pick(
                            host.repository.settings.value.appLanguage,
                            "生成失败，请检查网络或 API 配置",
                            "Generation failed — check network or API settings",
                            "產生失敗，請檢查網路或 API 設定"
                        ),
                        hasCachedAudio = false,
                        hasMicPermission = true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                }
            )
        }
    }

    fun openAskAiCardPanel() = askCard.openAskAiCardPanel()
    fun retryAskAiCard() = askCard.retryAskAiCard()
    fun returnFromAskAiToQwerty() = askCard.returnFromAskAiToQwerty()
    fun dismissAskAiAndClearEditor() = askCard.dismissAskAiAndClearEditor()
    fun copyAskAiAnswer() = askCard.copyAskAiAnswer()
    fun commitAskAiAnswerToEditor() = askCard.commitAskAiAnswerToEditor()

    fun scheduleToastReset() {
        toastDismissJob?.cancel()
        toastDismissJob = host.scope.launch {
            delay(2200L)
            host.stateFlow.update { curr ->
                if (curr.voicePhase is VoicePhase.SuccessToast) {
                    curr.copy(voicePhase = VoicePhase.Idle)
                } else {
                    curr
                }
            }
        }
    }

    fun toggleWhisperMode() {
        host.performKeyFeedback(strong = true)
        val nextWhisper = !host.repository.settings.value.whisperModeEnabled
        host.repository.updateSettings { it.copy(whisperModeEnabled = nextWhisper) }
        val lang = host.repository.settings.value.appLanguage
        host.showQuickActionToast(
            if (nextWhisper) {
                AppStrings.pick(lang, "🤫 已开启轻声耳语高敏收音", "🤫 Whisper high-gain mic ON", "🤫 已開啟輕聲耳語高敏收音")
            } else {
                AppStrings.pick(lang, "🎙️ 已恢复标准收音灵敏度", "🎙️ Standard mic gain restored", "🎙️ 已恢復標準收音靈敏度")
            }
        )
    }

    fun runEqualEqualAskAi(fullEditorText: String, query: String) {
        val currPhase = host.stateFlow.value.voicePhase
        if (currPhase is VoicePhase.Recording || currPhase is VoicePhase.Processing) return

        host.performKeyFeedback(strong = true)
        toastDismissJob?.cancel()
        activePipelineJob?.cancel()

        activePipelineJob = host.scope.launch {
            val settings = host.repository.settings.value
            val isZh = AppStrings.isChinese(settings.appLanguage)
            val snapshot = host.stateFlow.value
            val targetPkg = snapshot.targetPackage
            val targetAppName = snapshot.targetAppName
            val (activeStyle, _) = host.repository.resolveActiveStyle(targetPkg, snapshot.currentInputType)

            host.stateFlow.update {
                it.copy(
                    voicePhase = VoicePhase.Processing(
                        stageText = AppStrings.pick(settings.appLanguage, "🤖 AI 思考解答中...", "🤖 Thinking...", "🤖 AI 思考解答中...")
                    )
                )
            }
            if (snapshot.tabMode != KeyboardTabMode.VOICE) {
                host.showQuickActionToast(
                    AppStrings.pick(
                        settings.appLanguage,
                        "🤖 AI 正在解答「${query.take(10)}」…",
                        "🤖 Answering \"${query.take(16)}\"…",
                        "🤖 AI 正在解答「${query.take(10)}」…"
                    )
                )
            }

            val directAskInstruction = if (isZh) {
                "用户在输入框通过 == 向你直接提问或下达写作指令。请忽略<selected_text>的选中改写语义，直接把<selected_text>当作用户的问题或指令本身，直接输出准确、简洁、立即可发送或使用的结果正文（严禁寒暄、严禁解释前缀、严禁复述问题）。"
            } else {
                "The user typed an inline `==` question or writing command in the input field. Treat <selected_text> directly as the user's question or command, and output ONLY a concise, accurate, ready-to-insert answer or draft in the language of <selected_text> (no greetings, no explanations, do not repeat the prompt)."
            }

            val transformResult = host.aiEngine.runTextTransform(
                settings = settings,
                activeStyle = activeStyle,
                rawOrSelectedText = query,
                explicitInstruction = directAskInstruction,
                targetAppName = targetAppName
            )

            currentCoroutineContext().ensureActive()
            transformResult.fold(
                onSuccess = { exec ->
                    recordTokenUsageIfAllowed(
                        usage = exec.tokenUsage,
                        modelName = exec.modelName,
                        featureKey = TokenFeatureKeys.ASK_AI,
                        settings = settings
                    )
                    val finalOutput = exec.finalOutput
                    val currentFull = fullEditorText
                    if (!replaceFullEditorTextSafely(finalOutput, currentFull)) return@launch

                    host.stateFlow.update {
                        it.copy(
                            voicePhase = VoicePhase.SuccessToast(
                                preview = ImeLogic.formatSelectionPreview(finalOutput, 24),
                                latencyMs = exec.latencyMs
                            ),
                            undoSnapshot = host.peekTopUndoSnapshot(),
                            rawSelectedText = "",
                            ignoreSelectionForThisTurn = false
                        )
                    }
                    scheduleToastReset()
                    if (host.stateFlow.value.tabMode != KeyboardTabMode.VOICE) {
                        host.showQuickActionToast("✓ AI 已填入答案 · 可点 ↶ 撤回")
                    }

                    val isAskAiIncognito = host.stateFlow.value.isIncognitoMode ||
                        settings.manualIncognitoMode ||
                        ImeLogic.isPasswordEditorInputType(host.stateFlow.value.currentInputType)
                    if (!isAskAiIncognito) {
                        host.repository.addHistory(
                            HistoryRecord(
                                targetAppName = targetAppName,
                                targetPackage = targetPkg,
                                styleName = activeStyle.name,
                                isSpeakToEdit = false,
                                intentMode = VoiceIntentMode.HELP_ME_WRITE,
                                translateTargetLanguage = "",
                                originalSelectedText = currentFull,
                                rawTranscript = "[== 问 AI] $query",
                                polishedText = finalOutput,
                                durationMs = 0L,
                                latencyMs = exec.latencyMs,
                                modeLabel = exec.modeSummary,
                                audioFilePath = "",
                                executionSource = exec.executionSource.name
                            )
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) return@launch
                    host.performHaptic(strong = true)
                    val audioRecorder = runCatching { audioRecorderProvider() }.getOrNull()
                    val errorPhase = ImeLogic.classifyErrorFlags(
                        errorMessage = err.message ?: "AI 回答失败，请检查网络或 API 配置",
                        hasCachedAudio = false,
                        hasMicPermission = audioRecorder?.hasRecordPermission() == true
                    )
                    host.stateFlow.update { it.copy(voicePhase = errorPhase) }
                    if (host.stateFlow.value.tabMode != KeyboardTabMode.VOICE) {
                        host.showQuickActionToast("⚠ ${(err.message ?: "AI 回答失败").take(22)}")
                    }
                }
            )
        }
    }

    fun onEditorTargetChanged(
        pkg: String,
        fieldId: Int,
        restarting: Boolean
    ) {
        if (!restarting || fieldId != currentEditorFieldId || pkg != editorPackage) stopRecordingOnTabSwitchOrWindowHidden()
        editorPackage = pkg
        currentEditorFieldId = fieldId
    }

    fun onSelectionUpdated(
        @Suppress("UNUSED_PARAMETER") oldSelStart: Int,
        @Suppress("UNUSED_PARAMETER") oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        editorComposing = candidatesStart >= 0 && candidatesEnd > candidatesStart
        lastSelection = if (newSelStart >= 0 && newSelEnd >= 0)
            minOf(newSelStart, newSelEnd)..maxOf(newSelStart, newSelEnd) else null
        voiceGeneration.insert?.selection(lastSelection, editorComposing)
        openReview()?.let { card ->
            val owner = voiceGeneration
            val doc = owner.document
            if (editorComposing || doc == null || lastSelection != ((doc.offset + doc.start)..(doc.offset + doc.end)))
                card.dismiss()
        }
        val composer = activeComposer ?: return
        if (!composer.isActive) return
        composer.onUpdateSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val nextUiStatus = composer.uiStatus
        if (host.stateFlow.value.liveWriteStatus != nextUiStatus) {
            host.stateFlow.update { it.copy(liveWriteStatus = nextUiStatus) }
        }
    }

    /** An editor change can occur without the keyboard window ever being hidden. */
    fun finishEditorSession() {
        unresolved.clear()
        verifiedUndo = null
        speech.forget()
        field.clear()
        invalidateRecording()
        recovery.clear()
        askCard.cancel()
        prewarmJob?.cancel()
        toastDismissJob?.cancel()
        lastSelection = null
        activePipelineJob?.cancel()
        activePipelineJob = null
        preSessionSurroundingContext = ""
        activeVoiceSessionSid = ""
        stopRecordingOnTabSwitchOrWindowHidden()
        host.stateFlow.update { state ->
            state.copy(
                voicePhase = (state.voicePhase as? VoicePhase.Error)?.takeIf { it.needsMicPermission } ?: VoicePhase.Idle,
                voiceSubPanel = VoiceSubPanel.NONE, hasCachedAudioForRetry = false,
                isArcTranslateActive = false, arcStartedFromHandsFree = false, isArcCancelHovered = false,
                streamingPartialPreview = "", isAskAiLoading = false,
                askAiQuery = "", askAiAnswer = "", askAiErrorMessage = null, askAiFromSelection = false,
                aiInlineInputTarget = null, aiInlineInputBuffer = "", aiInlineInputCursor = 0
            )
        }
    }

    fun stopRecordingOnTabSwitchOrWindowHidden() {
        retireVoiceInsert()
        openReview()?.dismiss()
        speech.cancelChoice()
        host.stateFlow.update { state ->
            val error = state.voicePhase as? VoicePhase.Error
            if (error?.recoveryText.isNullOrEmpty()) state else state.copy(voicePhase = VoicePhase.Idle)
        }
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null
        // Dropping only the composer while its polish job survives would append a full
        // second copy through commitPipelineOutput, possibly into the next editor.
        val recording = host.stateFlow.value.voicePhase is VoicePhase.Recording
        val processing = recordingPipeline?.isActive == true && recordingPipeline === activePipelineJob
        if (recording || processing) {
            invalidateRecording()
            recordingPipeline?.cancel()
            recordingPipeline = null
            activeVoiceSessionSid = ""
            host.stateFlow.update { it.copy(voicePhase = VoicePhase.Idle, streamingPartialPreview = "") }
        }
        if (recording) {
            micPressDownTimeMs = 0L
            abortActiveStreamingSession()
            cancelOwnedCapture()
        }
        if (host.stateFlow.value.liveWriteStatus != LiveWriteUiStatus.INACTIVE) {
            host.stateFlow.update { it.copy(liveWriteStatus = LiveWriteUiStatus.INACTIVE) }
        }
    }

    fun onDestroy() {
        unresolved.clear()
        recovery.clear()
        invalidateRecording()
        cancelOwnedCapture()
        micPressDownTimeMs = 0L
        askCard.cancel()
        prewarmJob?.cancel()
        handsFreeSilenceJob?.cancel()
        handsFreeSilenceJob = null
        activeComposer?.cancelSession(rollbackWrittenText = false)
        activeComposer = null
        abortActiveStreamingSession()
        host.aiEngine.evictLiveStreamingPrewarm()
        activePipelineJob?.cancel()
        toastDismissJob?.cancel()
    }

    private fun recordTokenUsageIfAllowed(
        usage: TokenUsage?,
        modelName: String,
        featureKey: String,
        settings: AppSettings = host.repository.settings.value
    ) {
        if (usage == null || !usage.hasUsage) return
        val stateSnap = host.stateFlow.value
        val isIncognito = stateSnap.isIncognitoMode ||
            settings.manualIncognitoMode ||
            ImeLogic.isPasswordEditorInputType(stateSnap.currentInputType)
        if (!isIncognito && settings.inputStatsEnabled) {
            host.repository.dailyStatsStore.recordTokenUsage(
                usage = usage,
                modelName = modelName,
                featureKey = featureKey,
                enabled = true,
                incognito = false
            )
        }
    }

    private fun recordVoiceResultEvent(
        sid: String,
        settings: AppSettings,
        intent: VoiceIntentMode,
        outcome: String,
        code: String = "OK",
        durMs: Long = 0L,
        fallback: Boolean = false,
        rawLen: Int = 0,
        finalLen: Int = 0,
        route: String = ""
    ) {
        val safeDurMs = durMs.coerceIn(0L, 99_999L)
        val proxyTag = ImeDiagnosticLogger.maskEndpointHost(settings.sttConfig.baseUrl)
        val routePart = route.ifBlank { settings.offlineConfig.mode.name }
        ImeDiagnosticLogger.record(
            category = "VOICE_RESULT",
            event = outcome,
            detail = "sid=$sid intent=${intent.name} route=$routePart proto=${settings.sttConfig.protocol.name} proxy=$proxyTag durMs=$safeDurMs fb=$fallback code=$code rawLen=$rawLen outLen=$finalLen"
        )
    }

    private fun recordCommitError(site: String, icWasNull: Boolean, textLen: Int) {
        ImeDiagnosticLogger.record(
            category = "COMMIT_ERR",
            event = if (icWasNull) "ic_null" else "commit_false",
            detail = "site=$site len=$textLen sid=${activeVoiceSessionSid.ifBlank { "none" }}"
        )
    }

    companion object {
        const val MAX_FULL_SCREEN_PEEK_MS: Long = 1_600L
        const val HANDS_FREE_SILENCE_AUTO_STOP_MS: Long = 8_000L
        const val HANDS_FREE_SILENCE_AMPLITUDE_THRESHOLD: Float = 0.12f

        internal fun formatErrorWithDiagTag(message: String, code: String, sid: String): String {
            val cleanMsg = message.trim().ifEmpty { "语音处理失败，请重试" }
            val cleanCode = code.trim()
            val cleanSid = sid.trim()
            if (cleanCode.isEmpty() && cleanSid.isEmpty()) return cleanMsg
            val tag = listOf(cleanCode, cleanSid).filter { it.isNotEmpty() }.joinToString(" ")
            return if (cleanMsg.contains(tag)) cleanMsg else "$cleanMsg · $tag"
        }

        internal fun formatSuccessToastPreview(finalText: String): String {
            val base = ImeLogic.formatSelectionPreview(finalText, 24)
            if (finalText.length < 80) return base
            val savedMinutes = ((finalText.length / 42.0) * 0.72).coerceAtLeast(0.5)
            val suffix = String.format(java.util.Locale.US, "· 约省 %.1f 分钟", savedMinutes)
            return if (base.isNotEmpty()) "$base $suffix" else suffix
        }

        fun isSilentAmplitudeFrame(
            amplitudes: List<Float>,
            threshold: Float = HANDS_FREE_SILENCE_AMPLITUDE_THRESHOLD
        ): Boolean {
            return (amplitudes.lastOrNull() ?: 0.08f) <= threshold
        }
    }
}
