package com.typefree.ime.ime

import com.typefree.ime.v350.V350HelpWriteAndAskAiLoopTest.SimulatedEditorInputConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

class ContinuousDictationTest {
    internal class FakeEditor(text: String = "前缀🙂", cursor: Int = text.length) : CorrectionEditor {
        val ic = SimulatedEditorInputConnection(text).apply { setSelection(cursor, cursor) }
        var text: String
            get() = ic.currentText()
            set(value) { ic.textBuffer = StringBuilder(value) }
        var cursor: Int
            get() = ic.cursorEnd
            set(value) { ic.cursorEnd = value }
        var start: Int
            get() = ic.cursorStart
            set(value) { ic.cursorStart = value }
        var active = true
        var ignoreSelection = false
        var onVerify: () -> Unit = {}
        var rejectCommit = false
        var failSelectionRead = false
        var acknowledgeWithoutWriting = false
        var commits = 0
        override fun matches(target: CorrectionTarget): Boolean = active && !(target.selected && failSelectionRead) && cursor == target.end &&
            start == (if (target.selected) target.start else cursor) && text.substring(target.start, cursor) == target.text
        override fun withTemporarySelection(target: CorrectionTarget, write: () -> Boolean): Boolean {
            val original = cursor
            return InputConnectionEditorBridge { ic.takeIf { active } }.withTemporarySelection(
                target.start, target.end, {
                    if (ignoreSelection) ic.setSelection(original, original)
                    onVerify()
                    matches(target.copy(selected = true))
                }
            ) { write() }
        }
        override fun commit(text: String): Boolean {
            commits++
            if (acknowledgeWithoutWriting) return true
            ic.rejectWrite = rejectCommit
            return ic.commitText(text, 1)
        }
    }

    private suspend fun DictationTurn.say(editor: FakeEditor, line: String) =
        accept(line, editor) { error("Unexpected generation: $it") }

    @Test fun `mixed speech preserves both sides and undo removes only the correction`() = runBlocking {
        for (line in listOf("明天下午两点开会，啊，把两点改成三点，然后记得带电脑", "明天下午两点开会啊把两点改成三点然后记得带电脑")) {
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            assertTrue(turn.say(e, line))
            assertEquals("前缀🙂明天下午三点开会，记得带电脑", e.text)
            assertTrue(turn.say(e, "撤销。"))
            assertEquals("前缀🙂明天下午两点开会，记得带电脑", e.text)
        }
    }

    @Test fun `subsequent commands target latest segment only and preserve suffix`() = runBlocking {
        val e = FakeEditor("小李🙂尾巴", 4)
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        listOf("小李两点到。", "把刚才的小李改成小黎", "上一句里的两点改成三点", "在小黎之后插入同学", "删除同学").forEach {
            assertTrue(turn.say(e, it))
        }
        assertEquals("小李🙂小黎三点到。尾巴", e.text)
        assertTrue(turn.say(e, "继续讲。"))
        assertTrue(turn.say(e, "把小黎改成小李"))
        assertEquals("小李🙂小黎三点到。继续讲。尾巴", e.text)
    }

    @Test fun `duplicate requires confirmation or explicit last occurrence`() = runBlocking {
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        turn.say(e, "两点走，两点到。")
        turn.say(e, "把两点改成三点")
        assertNotNull(turn.pending)
        assertEquals(1, e.commits)
        turn.say(e, "取消")
        assertNull(turn.pending)
        turn.say(e, "把两点改成三点")
        turn.say(e, "确认。")
        assertEquals("前缀🙂两点走，三点到。", e.text)
        turn.say(e, "撤销")
        turn.say(e, "把最后一次出现的两点改为四点")
        assertEquals("前缀🙂两点走，四点到。", e.text)
        assertEquals("两点走。三点到。", CorrectionGrammar.plan("两点走。两点到。", "上一句里的两点改成三点")?.result)
        assertNull(CorrectionGrammar.plan("两点走。明天到。", "上一句里的两点改成三点"))
    }

    @Test fun `do not execute reported speech questions dialect or writing examples`() = runBlocking {
        for (line in listOf("他说：把两点改成三点", "帮我问王总几点开会", "侬好呀，今朝两点见伐？", "他说，帮我写一封邮件", "要不要帮我写通知？", "比如把两点改成三点", "我今天要发一个通知", "如果要删除小李怎么办？")) {
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            turn.say(e, "两点")
            turn.say(e, line)
            assertEquals("前缀🙂两点，$line", e.text)
        }
    }

    @Test fun `selection and emoji are bounded and selection is never sent for writing`() = runBlocking {
        val e = FakeEditor("左🙂右", 3)
        e.start = 1
        val turn = DictationTurn(CorrectionTarget(1, "🙂", true))
        turn.say(e, "帮我写一封通知邮件")
        assertEquals(0, e.commits)
        turn.say(e, "把🙂改成🦊")
        assertEquals("左🦊右", e.text)
        turn.say(e, "帮我整理成一篇稿子")
        assertEquals("左🦊右", e.text)
        assertEquals(1, e.commits)
        assertNull(CorrectionGrammar.plan("🙂", "把\uD83D改成X"))
    }

    @Test fun `reject stale cursor editor modified text ignored selection and refused commit`() = runBlocking {
        for (failure in 0..4) {
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            turn.say(e, "两点")
            when (failure) {
                0 -> e.cursor--
                1 -> e.active = false
                2 -> e.text = "前缀🙂四点"
                3 -> e.ignoreSelection = true
                4 -> e.rejectCommit = true
            }
            val before = e.text
            assertFalse(turn.say(e, "把两点改成三点"))
            assertEquals(before, e.text)
            assertEquals(if (failure == 4) 2 else 1, e.commits)
        }
    }

    @Test fun failedTemporarySelectionDoesNotMoveAUserSelectionOrRetiredEditor() = runBlocking {
        for (move in listOf(true, false)) {
            val e = FakeEditor("两点后", 2)
            val turn = DictationTurn(CorrectionTarget(2, ""))
            assertTrue(turn.say(e, "两点"))
            e.onVerify = { if (move) e.ic.setSelection(0, 2) else e.active = false }
            assertFalse(turn.say(e, "把两点改成三点"))
            assertEquals(if (move) 0 to 2 else 2 to 4, e.start to e.cursor)
            assertEquals("两点两点后", e.text)
        }
        val e = FakeEditor("前两点后", 3)
        e.start = 1
        e.rejectCommit = true
        assertFalse(DictationTurn(CorrectionTarget(1, "两点", true)).say(e, "把两点改成三点"))
        assertEquals(1 to 3, e.start to e.cursor)
    }

    @Test fun temporarySelectionIsReleasedAfterRejectedCommitOrUnreadableSelection() = runBlocking {
        for (failure in listOf("refusal", "verification", "missing echo")) {
            val e = FakeEditor("前后", 1)
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            assertTrue(turn.say(e, "两点"))
            e.rejectCommit = failure == "refusal"
            e.failSelectionRead = failure == "verification"
            e.acknowledgeWithoutWriting = failure == "missing echo"
            assertFalse(turn.say(e, "把两点改成三点"))
            assertEquals(3 to 3, e.start to e.cursor)
            e.ic.rejectWrite = false
            assertTrue(e.ic.commitText("字", 1))
            assertEquals("前两点字后", e.text)
        }
    }

    @Test fun `fake AI drafts notification and email then edits them without sending editor text`() = runBlocking {
        for (request in listOf("我今天要发一个通知，开头写大家好，小李明天下午两点开会，帮我整理成一篇稿子", "请帮我写一封邮件，大家好，小李明天下午两点开会")) {
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            assertTrue(turn.accept(request, e) {
                assertEquals(request, it)
                "大家好：\n明天下午两点开会。\n小李"
            })
            turn.say(e, "把刚才的小李改成小黎")
            assertEquals("前缀🙂大家好：\n明天下午两点开会。\n小黎", e.text)
            turn.say(e, "撤销")
            assertTrue(e.text.endsWith("小李"))
        }
    }

    @Test fun `explicit organization replaces only prior speech and rechecks after generation`() = runBlocking {
        for (stale in listOf(true, false)) {
            val e = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
            turn.say(e, "明早九点集合")
            assertEquals(!stale, turn.accept("帮我整理成一份通知", e) {
                assertTrue(it.contains("明早九点集合"))
                assertFalse(it.contains("前缀"))
                e.active = !stale
                "通知：明早九点集合。"
            })
            assertEquals(if (stale) "前缀🙂明早九点集合" else "前缀🙂通知：明早九点集合。", e.text)
        }
    }

    @Test fun `draft with unsupported number waits for confirmation and can be cancelled`() = runBlocking {
        val e = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(e.cursor, ""))
        assertTrue(turn.accept("帮我写一封邮件，明天开会", e) { "明天 14:00 开会" })
        assertNotNull(turn.pending)
        turn.say(e, "取消")
        assertEquals(0, e.commits)
        turn.say(e, "小李到了")
        turn.say(e, "请把小李改成小黎，黎明的黎。")
        assertEquals("前缀🙂小黎到了", e.text)
    }

    @Test fun orderedFinalUtterancesReduceLocallyAndCommitOnceEach() = runBlocking {
        val mixed = "明天下午两点开会，啊，把两点改成三点，然后记得带电脑"
        assertEquals(listOf(VoiceOperation.TEXT, VoiceOperation.EDIT, VoiceOperation.TEXT),
            SpokenDraft.next(Revision(""), mixed)?.operations)
        val finals = listOf(mixed, "把三点改成四点", "撤销", "那个文件也带上。")
        val source = Channel<ByteArray>(finals.size)
        finals.indices.forEach { source.trySend(byteArrayOf(it.toByte())) }
        source.close()
        val editor = FakeEditor()
        val turn = DictationTurn(CorrectionTarget(editor.cursor, ""))
        val observed = mutableListOf<String>()
        consumeUtterances(source, { yield(); finals[it.single().toInt()] }) {
            assertTrue(turn.say(editor, it))
            observed += editor.text.removePrefix("前缀🙂")
        }
        val first = "明天下午三点开会，记得带电脑"
        assertEquals(listOf(first, first.replace("三点", "四点"), first, first + "，那个文件也带上。"), observed)
        assertEquals(4, editor.commits)
    }

    @Test fun rejectOperationEnvelopesFromFakeTranscriberAndWriter() = runBlocking {
        for (payload in listOf("{\"ops\":[]}", " [ {\"edit\":1} ]", "```json\n{}\n```")) {
            val editor = FakeEditor()
            val turn = DictationTurn(CorrectionTarget(editor.cursor, ""))
            assertFalse(turn.say(editor, payload))
            assertFalse(turn.accept("帮我写一封邮件", editor) { payload })
            assertEquals(0, editor.commits)
            assertTrue(turn.say(editor, "[通知] 那个文件明天带上。"))
            assertEquals("前缀🙂[通知] 那个文件明天带上。", editor.text)
        }
    }

    @Test fun `PCM silence segmentation emits once and drains tail only once`() {
        val vad = PauseSegmenter(155.0)
        val quiet = ByteArray(6400)
        val voice = ByteArray(6400) { if (it % 2 == 0) 0 else 4 }
        repeat(100) { assertNull(vad.accept(quiet)) }
        assertEquals(100, vad.idleFrames)
        repeat(2) {
            repeat(3) { assertNull(vad.accept(voice)) }
            repeat(3) { assertNull(vad.accept(quiet)) }
            assertNotNull(vad.accept(quiet))
        }
        repeat(2) { vad.accept(voice) }
        assertNotNull(vad.finish())
        assertNull(vad.finish())
    }

    @Test fun `bounded queue serializes fake ASR and drops cancelled and failed results`() = runBlocking {
        val queue = Channel<ByteArray>(2)
        assertTrue(queue.trySend(byteArrayOf(1)).isSuccess)
        assertTrue(queue.trySend(byteArrayOf(2)).isSuccess)
        assertTrue(queue.trySend(byteArrayOf(3)).isFailure)
        queue.close()
        val seen = mutableListOf<String>()
        consumeUtterances(queue, { seen.add("start${it.first()}"); yield(); it.first().toString() }) { seen.add(it) }
        assertEquals(listOf("start1", "1", "start2", "2"), seen)
        val late = Channel<ByteArray>(1)
        late.trySend(byteArrayOf(3))
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeUtterances(late, { withContext(NonCancellable) { yield(); "late" } }) { fail("late publication") }
        }
        job.cancelAndJoin()
        val failed = Channel<ByteArray>(1)
        failed.trySend(byteArrayOf(4))
        failed.close()
        val failure = runCatching { consumeUtterances(failed, { error("offline") }) { fail("failed publication") } }
        assertEquals("offline", failure.exceptionOrNull()?.message)
    }
}
