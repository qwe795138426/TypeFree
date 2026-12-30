package com.typefree.ime.ime

import android.app.KeyguardManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.view.inputmethod.InputConnection
import androidx.annotation.RequiresApi
import com.typefree.ime.audio.WavAudioRecorder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import java.io.File

/** The IME owns this foreground-only session. No connection, audio or transcript is persisted. */
internal class ContinuousController(private val host: TypeFreeInputMethodService) {
    private var job: Job? = null
    private var finish: CompletableDeferred<Boolean>? = null
    private var turn: DictationTurn? = null
    private var connection: InputConnection? = null
    private var composing = false
    private val state get() = host.stateFlow.value
    private val settings get() = host.repository.settings.value
    private val power by lazy { host.getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { host.getSystemService(KeyguardManager::class.java) }

    private fun safe(owner: InputConnection? = connection): Boolean {
        val info = host.currentInputEditorInfo ?: return false
        return host.isInputViewShown && power.isInteractive && !keyguard.isKeyguardLocked &&
            info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            !ImeLogic.isIncognitoImeOptions(info.imeOptions, info.inputType, settings.manualIncognitoMode) &&
            !state.isIncognitoMode && !state.isFlypyComposing && !state.isAiInlineInputActive && !composing &&
            state.tabMode == KeyboardTabMode.VOICE && state.voicePhase !is VoicePhase.Recording &&
            state.voicePhase !is VoicePhase.Processing && owner != null && host.currentInputConnection() === owner
    }

    private fun display(ui: ContinuousUi?) = host.stateFlow.update { it.copy(continuous = ui) }

    fun reset() {
        composing = false
        endSession()
    }

    private fun endSession(message: String? = null) {
        job?.cancel()
        turn = null
        finish = null
        connection = null
        if (state.continuous != null) display(null)
        if (message != null) android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    fun selectionChanged(start: Int, end: Int, composingNow: Boolean): Boolean {
        composing = composingNow
        val current = turn ?: return false
        val t = current.target
        // Some editors deliver intermediate selection notifications after the batch has ended.
        if (composing || ((start != (if (t.selected) t.start else t.end) || end != t.end) &&
                (Build.VERSION.SDK_INT < 31 || !editor.matches(t)))) {
            endSession("选区变化，连续听写已停止")
            return false
        }
        return true
    }

    @RequiresApi(31)
    private fun snapshot(before: Int, owner: InputConnection? = connection): CorrectionTarget? {
        if (!safe(owner)) return null
        val window = owner?.getSurroundingText(before, 0, 0) ?: return null
        return verifiedTarget(before, window.offset, window.selectionStart, window.selectionEnd, window.text.toString())
    }

    private val editor = object : CorrectionEditor {
        override fun matches(target: CorrectionTarget): Boolean = Build.VERSION.SDK_INT >= 31 && runCatching {
            snapshot(if (target.selected) 0 else target.text.length) == target
        }.getOrDefault(false)

        override fun withTemporarySelection(target: CorrectionTarget, write: () -> Boolean): Boolean {
            val owner = turn ?: return false
            val bridge = InputConnectionEditorBridge { connection?.takeIf { turn === owner && safe() } }
            return bridge.withTemporarySelection(target.start, target.end, { matches(target.copy(selected = true)) }) {
                write() && turn === owner && connection === it && safe()
            }
        }

        override fun commit(text: String): Boolean {
            if (!safe()) return false
            host.invalidateUndoForContinuousInput()
            return connection?.commitText(text, 1) == true
        }
    }

    private fun feedback(message: String) {
        host.showQuickActionToast(message)
        // Speak-to-edit doesn't always render the keyboard's quick-action banner.
        android.widget.Toast.makeText(host, message, android.widget.Toast.LENGTH_LONG).show()
    }

    fun control(action: ImeUiAction.Continuous) {
        val control = action.control
        when (control) {
            ContinuousControl.CANCEL -> endSession()
            ContinuousControl.PAUSE, ContinuousControl.END -> {
                if (state.continuous?.paused == true) return endSession()
                if (finish?.complete(control == ContinuousControl.PAUSE) == true) {
                    display(ContinuousUi("等待最后一段转写", finishing = true))
                }
            }
            ContinuousControl.START -> startContinuous(
                action, state, Build.VERSION.SDK_INT,
                busy = job?.isCompleted == false || host.voiceController.releasingRecorder,
                composing = composing,
                hasPermission = {
                    host.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                },
                connection = { host.currentInputConnection() },
                snapshot = { if (Build.VERSION.SDK_INT >= 31) snapshot(0, it) else null },
                reject = ::feedback
            ) { owner, current ->
                connection = owner
                turn = current
                launchCapture(current)
            }
            ContinuousControl.RESUME -> {
                if (job?.isCompleted == false || host.voiceController.releasingRecorder) {
                    return feedback("上一段语音尚未结束，请稍后重试")
                }
                val current = turn ?: return feedback("会话已结束，请重新开始")
                if (!editor.matches(current.target)) return endSession("文字已变化，未开始录音")
                launchCapture(current)
            }
        }
    }

    private fun launchCapture(current: DictationTurn) {
        val stop = CompletableDeferred<Boolean>()
        finish = stop
        job = host.scope.launch(start = CoroutineStart.LAZY) {
            try {
                val paused = capture(current, stop)
                ensureActive()
                if (paused) display(ContinuousUi(current.status, paused = true, preview = current.pending?.text))
                else endSession()
            } catch (e: CancellationException) {
                if (isActive) endSession("转写超时，连续听写已停止")
                throw e
            } catch (_: Exception) {
                if (isActive) endSession("录音、转写或定位失败，已停止；请核对最后一段")
            }
        }.also { it.start() }
    }

    private suspend fun capture(current: DictationTurn, stop: CompletableDeferred<Boolean>): Boolean = coroutineScope {
        val recorder = WavAudioRecorder.forContinuousInput(host)
        val segments = Channel<ByteArray>(2)
        val vad = PauseSegmenter(WavAudioRecorder.SPEECH_RMS_THRESHOLD)
        val started = SystemClock.elapsedRealtime()
        val config = settings
        val owner = this
        fun enqueue(bytes: ByteArray?) {
            if (bytes != null && !segments.trySend(bytes).isSuccess) {
                owner.launch { cancelSessionForBacklog() }
            }
        }
        display(ContinuousUi(current.status, preview = current.pending?.text))
        val consumer = launch {
            // Each file starts an independent recognition request, even for WebSocket providers.
            consumeUtterances(segments, delivery = FinalDelivery.INDEPENDENT, recognize = { pcm ->
                check(editor.matches(current.target) && settings == config)
                if (!stop.isCompleted) display(ContinuousUi("转写中，仍可继续说话", preview = current.pending?.text))
                withTimeoutOrNull(30_000) {
                    withContext(Dispatchers.IO) {
                        val audioDir = File(host.cacheDir, "continuous-input").apply { mkdirs() }
                        // Reap orphaned utterances from a previous process death. One consumer only.
                        audioDir.listFiles()?.filter { it.name.startsWith("tf-turn-") && it.extension == "wav" }
                            ?.forEach { it.delete() }
                        val file = File.createTempFile("tf-turn-", ".wav", audioDir)
                        try {
                            file.outputStream().use { out ->
                                out.write(WavAudioRecorder.buildWavHeader(pcm.size))
                                out.write(pcm)
                            }
                            host.aiEngine.transcribeContinuousAudio(file, config).getOrThrow()
                        } finally { file.delete() }
                    }
                } ?: error("ASR timeout")
            }) { transcript ->
                check(settings == config && current.accept(transcript, editor, classify = { query ->
                    val response = withTimeout(20_000) { host.aiEngine.planContinuousSpeech(config, query) }
                    ensureActive()
                    check(settings == config)
                    response
                }) { request ->
                    val generated = withTimeoutOrNull(30_000) {
                        host.aiEngine.draftContinuousSpeech(config, request)
                    } ?: error("Draft timeout")
                    ensureActive()
                    check(settings == config)
                    generated
                })
                if (!stop.isCompleted) display(ContinuousUi(current.status, preview = current.pending?.let { "${it.preview}\n${it.text}" }))
            }
        }
        consumer.invokeOnCompletion { failure ->
            if (failure is CancellationException && owner.isActive) {
                owner.launch { this@ContinuousController.endSession("识别中断，已停止") }
            }
        }
        try {
            recorder.startRecording(
                scope = this,
                pauseMediaPlayback = config.pauseMediaWhileRecording,
                whisperMode = config.whisperModeEnabled,
                onAudioFocusLost = { owner.launch { this@ContinuousController.endSession("音频焦点变化，已停止") } },
                onStreamChunk = { frame ->
                    enqueue(vad.accept(frame))
                    if (vad.idleFrames >= 100) stop.complete(false)
                }
            ).getOrThrow()
            while (!stop.isCompleted) {
                delay(250)
                check(safe() && settings == config)
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= 120_000) stop.complete(false)
                check(elapsed - recorder.elapsedMs.value < 4_000)
            }
            display(ContinuousUi("等待最后一段转写", finishing = true))
        } finally {
            withContext(NonCancellable) { recorder.cancelRecording() }
        }
        ensureActive()
        enqueue(vad.finish())
        segments.close()
        consumer.join()
        stop.await()
    }

    private fun cancelSessionForBacklog() = endSession("转写跟不上语速，已停止；请核对未上屏内容")
}
