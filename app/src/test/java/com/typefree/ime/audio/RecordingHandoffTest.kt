package com.typefree.ime.audio

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class RecordingHandoffTest {
    private class ManualIo : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.add(block) }
        fun take() = checkNotNull(queue.poll(5, TimeUnit.SECONDS)) { "Missing cleanup step" }
        fun step() = take().run()
        fun finish(job: Job) { while (!job.isCompleted) step() }
    }

    private class Capture {
        val resume = CountDownLatch(1)
        private val waiting = CountDownLatch(1)
        private var frames = 0
        fun read(buffer: ShortArray): Int {
            if (frames++ < 10) {
                buffer.fill(30000)
                return buffer.size
            }
            waiting.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
            return -1
        }
        fun awaitRead() = assertTrue(waiting.await(5, TimeUnit.SECONDS))
    }

    private class Fixture : AutoCloseable {
        val dir = Files.createTempDirectory("wav-handoff").toFile()
        val output = File(dir, "last_typefree_voice.wav")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val io = ManualIo()
        val bubble = WavAudioRecorder.createForTesting(output, io)
        val ime = WavAudioRecorder.createForTesting(output, io)
        private val captures = mutableListOf<Capture>()
        private val files = mutableListOf<RandomAccessFile>()
        fun start(recorder: WavAudioRecorder): Pair<Capture, RandomAccessFile>? {
            val capture = Capture().also { captures.add(it) }
            if (recorder.startSimulatedRecordingForTesting(scope, capture::read).isFailure) return null
            capture.awaitRead()
            val wav = WavAudioRecorder::class.java.getDeclaredField("activeDiskFile").run {
                isAccessible = true
                get(recorder) as RandomAccessFile
            }
            files.add(wav)
            return capture to wav
        }
        fun complete(recorder: WavAudioRecorder): ByteArray {
            val (capture, wav) = checkNotNull(start(recorder))
            val stop = scope.async { recorder.stopRecording().getOrThrow() }
            io.step()
            capture.resume.countDown()
            io.finish(stop)
            assertFalse(stop.isCancelled)
            assertFalse(wav.fd.valid())
            val bytes = output.readBytes()
            assertTrue(bytes.size > 44)
            assertArrayEquals(WavAudioRecorder.buildWavHeader(bytes.size - 44), bytes.copyOf(44))
            return bytes
        }
        override fun close() {
            captures.forEach { it.resume.countDown() }
            for (r in listOf(bubble, ime)) io.finish(scope.launch { r.cancelRecording() })
            scope.cancel()
            files.forEach { it.close() }
            dir.deleteRecursively()
        }
    }

    @Test fun bubbleCancelThenImmediateRestartCannotReplaceResourcesDuringJoin() = Fixture().use { f ->
        val (old, first) = checkNotNull(f.start(f.bubble))
        val cancel = f.scope.launch { f.bubble.cancelRecording() }
        f.io.step() // cancel has taken the worker, whose read is still blocked
        assertFalse(cancel.isCompleted)
        val early = f.start(f.bubble)
        old.resume.countDown()
        f.io.finish(cancel)
        assertNull("Restart admitted: old FD valid=${first.fd.valid()}, new FD valid=${early?.second?.fd?.valid()}, bytes=${f.output.length()}", early)
        assertFalse(first.fd.valid())
        f.complete(f.bubble)
        assertEquals(listOf(f.output), f.dir.listFiles()!!.toList())
    }

    @Test fun cancelledStopKeepsTheGateUntilTheReaderExitsAndPreservesLastRetry() = Fixture().use { f ->
        val retained = f.complete(f.bubble)
        val (capture, wav) = checkNotNull(f.start(f.bubble))
        val stop = f.scope.async { f.bubble.stopRecording() }
        f.io.step()
        stop.cancel()
        assertTrue(f.bubble.busy)
        assertFalse(f.bubble.ownsCapture)
        assertNull(f.start(f.bubble))
        capture.resume.countDown()
        f.io.finish(stop)
        assertFalse(f.bubble.busy)
        assertFalse(wav.fd.valid())
        assertArrayEquals(retained, f.output.readBytes())
        assertEquals(listOf(f.output), f.dir.listFiles()!!.toList())
    }

    @Test fun lateQueuedStopCannotClaimTheNextGeneration() = Fixture().use { f ->
        val (old, _) = checkNotNull(f.start(f.bubble))
        val delayed = f.scope.async { f.bubble.stopRecording() }
        val queuedStop = f.io.take()
        val cancel = f.scope.launch { f.bubble.cancelRecording() }
        f.io.step()
        old.resume.countDown()
        f.io.finish(cancel)
        val (next, current) = checkNotNull(f.start(f.bubble))
        queuedStop.run()
        assertTrue(delayed.isCompleted)
        assertTrue(f.bubble.ownsCapture && current.fd.valid())
        val stop = f.scope.async { f.bubble.stopRecording().getOrThrow() }
        f.io.step()
        next.resume.countDown()
        f.io.finish(stop)
        assertFalse(stop.isCancelled)
        assertFalse(current.fd.valid())
        assertTrue(f.output.length() > 44)
    }

    @Test fun continuousStreamOnlyNeverCreatesAFileOrTouchesRetry() = Fixture().use { f ->
        val retained = f.complete(f.ime)
        val stream = WavAudioRecorder.createForTesting(f.output, f.io, streamOnly = true)
        val capture = Capture()
        try {
            stream.startSimulatedRecordingForTesting(f.scope, capture::read).getOrThrow()
            capture.awaitRead()
            assertEquals(listOf(f.output), f.dir.listFiles()!!.toList())
            val cancel = f.scope.launch { stream.cancelRecording() }
            f.io.step()
            capture.resume.countDown()
            f.io.finish(cancel)
            assertFalse(stream.busy)
            assertArrayEquals(retained, f.output.readBytes())
        } finally { capture.resume.countDown() }
    }

    @Test fun oldBubbleCancellationCannotTruncateAnotherRecordersFinalizedWav() = Fixture().use { f ->
        val (old, first) = checkNotNull(f.start(f.bubble))
        val cancel = f.scope.launch { f.bubble.cancelRecording() }
        f.io.step()
        val retained = f.complete(f.ime)
        old.resume.countDown()
        f.io.finish(cancel)
        assertFalse(first.fd.valid())
        assertEquals(retained.size.toLong(), f.output.length())
        assertArrayEquals(retained, f.output.readBytes())
        assertEquals(listOf(f.output), f.dir.listFiles()!!.toList())
    }

    @Test fun abortedNewCapturePreservesPreviousRetryEvenWhileItIsRecording() = Fixture().use { f ->
        val retained = f.complete(f.ime)
        val (capture, _) = checkNotNull(f.start(f.ime))
        val during = f.output.readBytes()
        val cancel = f.scope.launch { f.ime.cancelRecording() }
        f.io.step()
        capture.resume.countDown()
        f.io.finish(cancel)
        assertArrayEquals(retained, during)
        assertArrayEquals(retained, f.output.readBytes())
        assertEquals(listOf(f.output), f.dir.listFiles()!!.toList())
    }
}
