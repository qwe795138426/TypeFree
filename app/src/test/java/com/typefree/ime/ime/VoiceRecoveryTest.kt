package com.typefree.ime.ime

import android.media.AudioManager
import com.typefree.core.offline.OfflineMode
import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.VoiceIntentMode
import com.typefree.ime.v350.V350PureHelpWriteAndAskAiTest.FakeImeHost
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
                         test: suspend (FakeImeHost, VoiceController, WavAudioRecorder) -> Unit) = runBlocking {
        val host = FakeImeHost(initialState = ImeUiState(inputSessionToken = 42, isIncognitoMode = privateMode,
            voicePhase = VoicePhase.Recording(isHandsFree = true)))
        host.repository.updateSettings { it.copy(offlineConfig = it.offlineConfig.copy(mode = OfflineMode.OFFLINE_ONLY)) }
        host.recording = File.createTempFile("typefree-synthetic", ".wav")
        val rec = WavAudioRecorder.createForTesting(host.recording)
        // The synthetic recorder skips handleMicPressDown; bind it to a real simulated editor generation.
        host.connection = com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection()
        val voice = VoiceController(host, { rec }, {}, {})
        voice.beginRecordingGeneration()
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
