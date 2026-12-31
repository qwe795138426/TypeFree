package com.typefree.ime.ime

import android.media.AudioManager
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.v350.V350PureHelpWriteAndAskAiTest.FakeImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VoiceRecoveryTest {
    @Test fun incompletePrivateAndStaleAudioAreNotReplayable() {
        val file = File.createTempFile("typefree-fake", ".wav")
        val recovery = VoiceRecovery()
        val state = ImeUiState(inputSessionToken = 7)
        fun fill() = file.writeBytes(WavAudioRecorder.buildWavHeader(7200) + ByteArray(7200))
        fun remember(s: ImeUiState = state, manual: Boolean = false) = recovery.rememberFailure(
            file, s, manual, VoiceIntentMode.HELP_ME_WRITE, null, "", "synthetic draft")
        try {
            file.writeBytes(WavAudioRecorder.buildWavHeader(0) + ByteArray(7200))
            assertFalse(remember())
            assertFalse(file.exists())
            fill(); assertFalse(remember(state.copy(isIncognitoMode = true)))
            fill(); assertFalse(remember(manual = true))
            fill(); assertFalse(remember(state.copy(currentInputType = 129)))
            fill(); assertTrue(remember())
            assertNull(recovery.current(state.copy(inputSessionToken = 8), false))
            assertFalse(file.exists())
            fill(); assertTrue(remember())
            assertNull(recovery.forRetry(state, false, "new selection", "synthetic draft"))
            fill(); assertTrue(remember())
            assertNull(recovery.forRetry(state, false, "", "changed draft"))
            fill(); assertTrue(remember())
            file.appendBytes(byteArrayOf(1))
            assertNull(recovery.forRetry(state, false, "", "synthetic draft"))
        } finally { file.delete() }
    }

    @Test fun thrownProviderErrorAndTimeoutAreFailuresButOwnerCancellationEscapes() = runBlocking {
        val failure = voiceStep<String> { throw IOException("synthetic interruption") }
        assertTrue(failure.exceptionOrNull() is IOException)
        val deadline = voiceStep<String> { withTimeout(10) { awaitCancellation() } }
        assertTrue(deadline.exceptionOrNull() is TimeoutCancellationException)
        var returned = false
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            voiceStep<String> { awaitCancellation() }
            returned = true
        }
        owner.cancelAndJoin()
        assertFalse(returned)
    }

    // No Android microphone, model, API key, or cloud request: the real routing engine
    // is locked offline and has no ASR model. The recorder only gets synthetic PCM.
    private fun scenario(privateMode: Boolean = false, frames: Int = 12, level: Short = 16000,
                         editor: SimulatedEditorInputConnection = SimulatedEditorInputConnection(),
                         test: suspend (FakeImeHost, VoiceController, WavAudioRecorder) -> Unit) = runBlocking {
        val host = FakeImeHost(initialState = ImeUiState(inputSessionToken = 42, isIncognitoMode = privateMode,
            voicePhase = VoicePhase.Recording(isHandsFree = true)))
        host.repository.updateSettings { it.copy(offlineConfig = it.offlineConfig.copy(mode = OfflineMode.OFFLINE_ONLY)) }
        host.recording = File.createTempFile("typefree-synthetic", ".wav")
        val rec = WavAudioRecorder.createForTesting(host.recording)
        // The synthetic recorder skips handleMicPressDown; bind it to a real simulated editor generation.
        host.connection = editor
        val bound = object : ImeHostCallbacks by host {
            override fun readSelectedTextSafely() = editor.getSelectedText(0)?.toString().orEmpty()
        }
        val voice = VoiceController(bound, { rec }, {}, {})
        voice.onSelectionUpdated(-1, -1, editor.cursorStart, editor.cursorEnd, -1, -1)
        voice.prepareSpeech(voice.beginRecordingGeneration(), bound.readSelectedTextSafely())
        val ready = CountDownLatch(1)
        var remaining = frames
        try {
            rec.startSimulatedRecordingForTesting(host.scope, readFrame = { input ->
                if (remaining-- > 0) { input.fill(level); input.size } else { ready.countDown(); 0 }
            }, onAudioFocusLost = voice::handleAudioFocusLostDuringRecording).getOrThrow()
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            withTimeout(10_000) { test(host, voice, rec) }
            assertTrue(host.committedTexts.isEmpty())
        } finally {
            voice.finishEditorSession()
            voice.wavOwner?.join()
            rec.cancelRecording()
            host.dispose()
            host.recording.delete()
        }
    }

    @Test fun focusLossStopsExactlyOnceAndOfflineFailureCanRetryInPlace() = scenario { host, voice, rec ->
        assertTrue(rec.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
        val first = checkNotNull(voice.wavOwner)
        assertFalse(rec.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS))
        voice.finishHandsFreeRecording()
        voice.stopRecordingAndRunPipeline()
        assertSame(first, voice.wavOwner)
        first.join()
        assertTrue((host.stateFlow.value.voicePhase as VoicePhase.Error).canRetryAudio)
        assertTrue(voice.hasRetryAudio())
        voice.retryLastAudio()
        val second = checkNotNull(voice.wavOwner)
        assertNotSame(first, second)
        second.join()
        assertTrue((host.stateFlow.value.voicePhase as VoicePhase.Error).canRetryAudio)
        voice.finishEditorSession()
        assertFalse(host.recording.exists())
        assertFalse(voice.hasRetryAudio())
        assertFalse(host.stateFlow.value.hasCachedAudioForRetry)
        voice.retryLastAudio()
        assertSame(second, voice.wavOwner)
    }

    @Test fun failedSpeechCannotRetryAtAnotherIdenticalSelectionInTheSameField() {
        val editor = SimulatedEditorInputConnection("周五开会。周五开会。").apply { cursorStart = 0; cursorEnd = 4 }
        scenario(editor = editor) { host, voice, _ ->
            voice.finishHandsFreeRecording()
            val first = checkNotNull(voice.wavOwner)
            first.join()
            assertTrue(voice.hasRetryAudio())
            assertEquals("周五开会", editor.getSelectedText(0))
            editor.cursorStart = 5
            editor.cursorEnd = 9
            voice.onSelectionUpdated(0, 4, 5, 9, -1, -1)
            assertEquals("周五开会", editor.getSelectedText(0))
            voice.retryLastAudio()
            assertSame("a different selection must not start an ASR retry", first, voice.wavOwner)
            assertFalse(voice.hasRetryAudio())
            assertFalse(host.recording.exists())
            assertEquals("周五开会。周五开会。", editor.currentText())
            assertTrue(editor.actionsHistory.isEmpty())
        }
    }

    @Test fun failedSpeechCannotRetryAfterTextChange() = rejectsContextChange(moveCaret = false)

    @Test fun failedSpeechCannotRetryAfterUnreflectedCaretMove() = rejectsContextChange(moveCaret = true)

    private fun rejectsContextChange(moveCaret: Boolean) {
        val editor = SimulatedEditorInputConnection("春季通知。")
        scenario(editor = editor) { host, voice, _ ->
            voice.finishHandsFreeRecording()
            val first = checkNotNull(voice.wavOwner)
            first.join()
            assertTrue(voice.hasRetryAudio())
            if (moveCaret) {
                // Android delivered the cursor callback, while this host still exposes its old window.
                voice.onSelectionUpdated(editor.cursorStart, editor.cursorEnd, 2, 2, -1, -1)
            } else editor.textBuffer.setCharAt(0, '秋')
            voice.retryLastAudio()
            assertSame("changed context must not start an ASR retry (moveCaret=$moveCaret)", first, voice.wavOwner)
            assertFalse(voice.hasRetryAudio())
            assertFalse(host.recording.exists())
            assertEquals(if (moveCaret) "春季通知。" else "秋季通知。", editor.currentText())
            assertTrue(editor.actionsHistory.isEmpty())
        }
    }

    @Test fun readableContextOnRetryDoesNotGrantPermissionMissingAtCapture() {
        val editor = SimulatedEditorInputConnection("春季通知。").apply { unavailable = true }
        scenario(editor = editor) { host, voice, _ ->
            voice.finishHandsFreeRecording()
            val first = checkNotNull(voice.wavOwner)
            first.join()
            assertTrue(voice.hasRetryAudio())
            editor.unavailable = false
            voice.retryLastAudio()
            assertSame(first, voice.wavOwner)
            assertFalse(voice.hasRetryAudio())
            assertFalse(host.recording.exists())
            assertTrue(editor.actionsHistory.isEmpty())
        }
    }

    @Test fun verifiedUnchangedSelectionStillAllowsRetry() {
        val editor = SimulatedEditorInputConnection("周五开会。周五开会。").apply { cursorStart = 0; cursorEnd = 4 }
        scenario(editor = editor) { host, voice, _ ->
            voice.finishHandsFreeRecording()
            val first = checkNotNull(voice.wavOwner)
            first.join()
            assertTrue(voice.hasRetryAudio())
            voice.retryLastAudio()
            val second = checkNotNull(voice.wavOwner)
            assertNotSame(first, second)
            second.join()
            assertTrue(voice.hasRetryAudio())
            assertEquals(0, editor.cursorStart)
            assertEquals(4, editor.cursorEnd)
            assertTrue(editor.actionsHistory.isEmpty())
        }
    }

    @Test fun finishingEditorAfterReleaseCannotReviveTheErrorOrRetry() = scenario { host, voice, _ ->
        voice.finishHandsFreeRecording()
        val stopping = checkNotNull(voice.wavOwner)
        voice.finishEditorSession()
        stopping.join()
        assertEquals(VoicePhase.Idle, host.stateFlow.value.voicePhase)
        assertFalse(voice.hasRetryAudio())
        assertFalse(host.recording.exists())
    }

    @Test fun privateFailureCannotLeaveRetryAudio() = scenario(privateMode = true) { host, voice, _ ->
        voice.finishHandsFreeRecording()
        checkNotNull(voice.wavOwner).join()
        assertFalse((host.stateFlow.value.voicePhase as VoicePhase.Error).canRetryAudio)
        assertFalse(host.recording.exists())
    }

    @Test fun silenceAndShortCapturesAreDiscarded() {
        for ((frames, level) in listOf(12 to 0, 1 to 16000)) scenario(frames = frames, level = level.toShort()) { host, voice, _ ->
            voice.finishHandsFreeRecording()
            checkNotNull(voice.wavOwner).join()
            assertFalse((host.stateFlow.value.voicePhase as VoicePhase.Error).canRetryAudio)
            assertFalse(host.recording.exists())
        }
    }

    @Test fun cancelDuringRecordingRejectsLateFocusLoss() = scenario { host, voice, rec ->
        voice.cancelRecordingOrProcessing()
        checkNotNull(voice.wavOwner).join()
        assertFalse(rec.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS))
        assertEquals(VoicePhase.Idle, host.stateFlow.value.voicePhase)
        assertFalse(host.recording.exists())
    }
}
