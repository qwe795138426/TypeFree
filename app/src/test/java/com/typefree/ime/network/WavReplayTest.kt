package com.typefree.ime.network

import com.typefree.ime.audio.WavAudioRecorder
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.PipelineMode
import com.typefree.ime.data.SttConfig
import com.typefree.ime.data.SttProtocol
import com.typefree.ime.network.asr.DashScopeStreamingAsrClient
import com.typefree.ime.network.asr.StreamingAsrClient
import com.typefree.ime.network.asr.VolcengineSaucAsrClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

class WavReplayTest {
    private enum class Reply { FINAL, CLOSE, REJECT_INIT, REJECT_AUDIO, REJECT_END, EARLY_FINAL, TIMEOUT, FAIL_OPEN }

    private class Socket(val volc: Boolean, val reply: Reply) : WebSocket {
        val created = CompletableDeferred<Unit>()
        lateinit var listener: WebSocketListener
        lateinit var req: Request
        val frames = mutableListOf<ByteArray>()
        var ends = 0
        var cancelled = false
        private var initialized = false
        val client = object : OkHttpClient() {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                req = request
                this@Socket.listener = listener
                created.complete(Unit)
                return this@Socket
            }
        }
        val provider: StreamingAsrClient = if (volc) VolcengineSaucAsrClient(client) else DashScopeStreamingAsrClient(client)

        fun open() {
            if (reply == Reply.FAIL_OPEN) return listener.onFailure(this, IOException("offline"), null)
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(101).message("ok").build())
            if (!volc) listener.onMessage(this, """{"header":{"event":"task-started"}}""")
        }
        private fun result(final: Boolean) {
            if (volc) {
                val payload = """{"result":{"text":"收到","utterances":[{"text":"收到","definite":true}]}}""".toByteArray()
                listener.onMessage(this, ByteBuffer.allocate(8 + payload.size)
                    .put(byteArrayOf(0x11, (if (final) 0x92 else 0x90).toByte(), 0x10, 0))
                    .putInt(payload.size).put(payload).array().toByteString())
            } else {
                listener.onMessage(this, """{"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"收到","sentence_id":1}}}}""")
                if (final) listener.onMessage(this, """{"header":{"event":"task-finished"}}""")
            }
        }
        private fun end(): Boolean {
            ends++
            if (reply == Reply.REJECT_END) return false
            result(reply == Reply.FINAL || reply == Reply.REJECT_AUDIO)
            if (reply == Reply.CLOSE) listener.onClosed(this, 1000, "partial only")
            return true
        }
        override fun send(text: String): Boolean {
            check(!volc)
            if (text.contains("finish-task")) return end()
            check(text.contains("run-task"))
            if (reply == Reply.REJECT_INIT) return false
            initialized = true
            return true
        }
        override fun send(bytes: ByteString): Boolean {
            if (volc && bytes[1].toInt() == 0x10) {
                initialized = reply != Reply.REJECT_INIT
                return initialized
            }
            check(initialized && ends == 0)
            val pcm = if (volc) VolcengineSaucAsrClient.gzipDecompress(bytes.substring(8).toByteArray()) else bytes.toByteArray()
            if (pcm.isNotEmpty()) {
                if (frames.size == 7 && reply == Reply.REJECT_AUDIO) return false
                frames.add(pcm)
                if (frames.size == 7 && reply == Reply.EARLY_FINAL) result(true)
            }
            return if (volc && bytes[1].toInt() == 0x22) end() else true
        }
        override fun request() = req
        override fun queueSize() = 0L
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
    }

    private val config = SttConfig(apiKey = "fake", baseUrl = "https://example.invalid")
    private val chunk = WavAudioRecorder.STREAM_CHUNK_BYTES
    private val pcm = ByteArray(100 * chunk) { (it / chunk + 1).toByte() }

    private fun replay(socket: Socket) = runBlocking {
        val file = File.createTempFile("synthetic-", ".wav")
        try {
            file.writeBytes(WavAudioRecorder.buildWavHeader(pcm.size) + pcm)
            val result = async {
                if (socket.reply == Reply.FINAL) {
                    val protocol = if (socket.volc) SttProtocol.VOLCENGINE_SAUC_WS else SttProtocol.ALIYUN_DASHSCOPE_WS
                    val settings = AppSettings(pipelineMode = PipelineMode.DUAL_STAGE, sttConfig = config.copy(protocol = protocol))
                    AiPipelineEngine(httpClient = socket.client).transcribeContinuousAudio(file, settings)
                } else runCatching {
                    socket.provider.transcribeWavFile(file, config, timeoutMs = if (socket.reply == Reply.TIMEOUT) 400 else 3000)
                }
            }
            withTimeout(3000) { socket.created.await() }
            delay(80) // Hold the protocol handshake while the file producer runs.
            socket.open()
            result.await()
        } finally { file.delete() }
    }

    private fun verifyReplay(volc: Boolean) {
        val socket = Socket(volc, Reply.FINAL)
        assertEquals("收到", replay(socket).getOrThrow())
        assertEquals(100, socket.frames.size)
        val expected = WavAudioRecorder.normalizePcm16Le(pcm)
        socket.frames.forEachIndexed { i, frame -> assertArrayEquals(expected.copyOfRange(i * chunk, (i + 1) * chunk), frame) }
        assertEquals(1, socket.ends)
    }
    @Test fun dashScopeDelayedHandshake() = verifyReplay(false)
    @Test fun volcengineDelayedHandshake() = verifyReplay(true)

    @Test fun incompleteReplayNeverReturnsPartialText() {
        for (volc in listOf(false, true)) for (reply in Reply.values().filterNot { it == Reply.FINAL }) {
            val socket = Socket(volc, reply)
            val result = replay(socket)
            assertTrue("volc=$volc $reply: $result", result.exceptionOrNull() is IOException)
            assertTrue(socket.cancelled)
            if (reply == Reply.REJECT_INIT || reply == Reply.FAIL_OPEN) assertTrue(socket.frames.isEmpty())
        }
    }

    @Test fun liveCaptureStillDropsOldestBeforeHandshake() {
        for (volc in listOf(false, true)) {
            val socket = Socket(volc, Reply.FINAL)
            val live = socket.provider.openSession(config)
            repeat(100) { live.sendPcmFrame(byteArrayOf(it.toByte(), 0)) }
            socket.open()
            assertEquals((40..99).toList(), socket.frames.map { it.first().toInt() })
            live.cancel()
        }
    }
}
