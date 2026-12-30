package com.typefree.ime.audio

import com.typefree.ime.ime.ImeHostCallbacks
import com.typefree.ime.ime.VoiceController
import com.typefree.ime.ime.VoicePhase
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.FullSimulatedImeHost
import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class RecordingStopOwnershipTest {
    private class ManualIo : CoroutineDispatcher() {
        val pending = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.add(block) }
        fun step() = checkNotNull(pending.poll(5, TimeUnit.SECONDS)) { "Missing cleanup dispatch" }.run()
    }

    private class StartReached : RuntimeException()

    private class Fixture : AutoCloseable {
        val io = ManualIo()
        val file = File.createTempFile("fake-stop-", ".wav")
        val recorder = WavAudioRecorder.createForTesting(file, io)
        val host = FullSimulatedImeHost(mockConnection = SimulatedEditorInputConnection("前"))
        private val callbacks = object : ImeHostCallbacks by host {
            // Observe admission before any permission, device or network access.
            override fun tryAutoLearnFromRecentEdit() { throw StartReached() }
        }
        val controller = VoiceController(callbacks, { recorder }, { error("Unexpected commit") }, {})
        var release = CountDownLatch(1)
        lateinit var worker: Job
        lateinit var descriptor: FileDescriptor
        fun start(): VoiceController.RecordingOwner {
            val owner = controller.beginRecordingGeneration()
            val reading = CountDownLatch(1)
            release = CountDownLatch(1)
            var frames = 0
            recorder.startSimulatedRecordingForTesting(host.scope, readFrame = { samples ->
                if (++frames <= 10) samples.size else {
                    reading.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    -1
                }
            }).getOrThrow()
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            worker = host.scope.coroutineContext.job.children.single()
            descriptor = WavAudioRecorder::class.java.getDeclaredField("activeDiskFile").run {
                isAccessible = true
                (get(recorder) as RandomAccessFile).fd
            }
            host.stateFlow.value = host.stateFlow.value.copy(voicePhase = VoicePhase.Recording(isHandsFree = true))
            return owner
        }
        fun stop() {
            controller.finishHandsFreeRecording()
            assertTrue(host.stateFlow.value.voicePhase is VoicePhase.Processing)
            assertEquals(1, io.pending.size)
        }
        fun canStart() = try {
            controller.handleMicPressDown()
            false
        } catch (_: StartReached) { true }
        fun finishCleanup() {
            release.countDown()
            while (descriptor.valid()) io.step()
            assertTrue(worker.isCompleted)
            assertTrue(io.pending.isEmpty())
        }
        override fun close() {
            release.countDown()
            host.dispose()
            runBlocking {
                val cleanup = launch(start = CoroutineStart.UNDISPATCHED) { recorder.cancelRecording() }
                withTimeout(5000) {
                    while (!cleanup.isCompleted || host.scope.coroutineContext.job.children.any()) {
                        io.pending.poll(10, TimeUnit.MILLISECONDS)?.run()
                        kotlinx.coroutines.yield()
                    }
                }
            }
            file.delete()
        }
    }

    private fun cancelBeforeStop(rebind: Boolean) = Fixture().use { f ->
        val old = f.start()
        f.stop()
        if (rebind) {
            f.host.mockConnection = SimulatedEditorInputConnection("后")
            f.controller.onInputBindingChanged()
        } else f.controller.stopRecordingOnTabSwitchOrWindowHidden()
        assertEquals(VoicePhase.Idle, f.host.stateFlow.value.voicePhase)
        f.io.step() // The already queued stop is cancelled before its IO body runs.
        assertTrue("Capture still running without cleanup", !f.worker.isActive || f.io.pending.isNotEmpty())
        assertFalse(f.canStart())
        f.controller.onInputBindingChanged()
        f.controller.stopRecordingOnTabSwitchOrWindowHidden()
        if (f.worker.isActive) f.io.step()
        assertTrue(f.worker.isCancelled)
        assertTrue(f.descriptor.valid()) // the simulated read has not yet returned
        assertFalse(f.canStart())
        f.finishCleanup()
        assertEquals("Aborted PCM must not be retryable", 0L, f.file.length())
        assertTrue(f.canStart())
        val next = f.start()
        assertFalse(f.controller.claimRecordingFinal(old))
        assertTrue(f.worker.isActive && f.descriptor.valid())
        assertTrue(f.controller.claimRecordingFinal(next))
        f.controller.stopRecordingOnTabSwitchOrWindowHidden()
        f.io.step()
        f.finishCleanup()
    }

    @Test fun hideBeforeStopEntry() = cancelBeforeStop(false)
    @Test fun rebindBeforeStopEntry() = cancelBeforeStop(true)

    @Test fun cancellingDuringJoinDoesNotRaceTheWorkerOrPermitAnotherStart() = Fixture().use { f ->
        f.start()
        f.stop()
        f.io.step() // stop already owns the recorder, suspended on the blocked read
        assertTrue(f.worker.isCancelled && !f.worker.isCompleted)
        f.controller.onInputBindingChanged()
        f.controller.cancelRecordingOrProcessing()
        f.controller.stopRecordingOnTabSwitchOrWindowHidden()
        assertFalse(f.canStart())
        assertTrue("A second cleanup raced the first", f.io.pending.isEmpty())
        f.finishCleanup()
        assertEquals(0L, f.file.length())
        assertTrue(f.canStart())
    }

    @Test fun destructionWhileStopIsQueuedStillReleasesTheWorkerAndWav() = Fixture().use { f ->
        f.start()
        f.stop()
        f.controller.onDestroy()
        f.recorder.cancelOnServiceDestroy(f.host.scope)
        f.host.dispose()
        f.finishCleanup()
        assertEquals(0L, f.file.length())
        // The worker can notify its parent just after the descriptor closes.
        runBlocking { withTimeout(5000) { f.host.scope.coroutineContext.job.join() } }
        assertTrue(f.host.scope.coroutineContext.job.isCompleted)
    }

    @Test fun normalStopRetainsFinalizedInputAcrossHideAndRebind() = Fixture().use { f ->
        f.start()
        f.stop()
        f.io.step()
        f.finishCleanup()
        val retained = f.file.readBytes()
        assertTrue(retained.size > 44)
        assertArrayEquals(WavAudioRecorder.buildWavHeader(retained.size - 44), retained.copyOf(44))
        f.controller.stopRecordingOnTabSwitchOrWindowHidden()
        f.controller.onInputBindingChanged()
        f.controller.cancelRecordingOrProcessing()
        assertTrue(f.io.pending.isEmpty())
        assertArrayEquals(retained, f.file.readBytes())
        assertTrue(f.canStart())
    }
}
