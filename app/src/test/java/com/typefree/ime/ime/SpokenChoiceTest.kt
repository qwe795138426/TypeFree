package com.typefree.ime.ime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpokenChoiceTest {
    private val doc = VoiceDocument("第一段甲。\n第二段甲。", start = 11)
    private val local = doc.copy(offset = 42, complete = false)
    private val request = "请把甲改成乙"
    private suspend fun UnifiedSpeech.ask(d: VoiceDocument) = route(request, request, d) as VoiceResult.Hold

    @Test fun reviewerTeaReproductionWithAndWithoutPlease() = runBlocking {
        for (command in listOf("把红茶改成绿茶", "请把红茶改成绿茶")) {
            for (partial in listOf(false, true)) {
                val d = VoiceDocument("红茶和红茶", if (partial) 61 else 0, 5, 5, !partial)
                val s = UnifiedSpeech()
                val prompt = s.route(command, command, d) as VoiceResult.Hold
                if (partial) {
                    assertTrue(prompt.reason, prompt.reason.contains("可见"))
                    assertTrue(prompt.reason, prompt.reason.contains("1「红茶」和红茶"))
                    assertTrue(prompt.reason, prompt.reason.contains("2红茶和「红茶」"))
                }
                val p = (s.route("第二处", "第二处", d) as VoiceResult.Edit).patch
                assertEquals(3, p.at)
                assertEquals("红茶", p.old)
                assertEquals("红茶和绿茶", p.after.text)
                var live = d
                var writes = 0
                val editor = VoiceEditor({ live }, { true }, { a, b ->
                    assertEquals(d.offset + 3, a)
                    assertEquals(d.offset + 5, b)
                    live = live.copy(start = a - d.offset, end = b - d.offset)
                    true
                }, { replacement ->
                    writes++
                    live = live.copy(text = live.text.replaceRange(live.start, live.end, replacement), start = 5, end = 5)
                    true
                })
                assertTrue(editor.replace(p))
                assertFalse(editor.replace(p))
                assertEquals(1, writes)
                assertEquals("红茶和绿茶", live.text)
            }
        }
    }

    @Test fun politeCommandDoesNotBecomePartOfAnchor() = runBlocking {
        val s = UnifiedSpeech()
        assertTrue(s.ask(doc).reason.contains("2 处"))
        val edit = s.route("第二处", "第二处", doc) as VoiceResult.Edit
        assertEquals("第一段甲。\n第二段乙。", edit.patch.after.text)
        assertEquals("甲", edit.patch.old)
        assertEquals("乙", edit.patch.value)
    }

    @Test fun localChoiceIsExplicitlyRelativeToTheVisibleWindowAndAppliesOnce() = runBlocking {
        val s = UnifiedSpeech()
        val question = s.ask(local)
        assertTrue(question.reason, question.reason.contains("可见"))
        val edit = s.route("第二处。", "第二处。", local) as VoiceResult.Edit
        assertEquals(42 + local.text.lastIndexOf('甲'), edit.patch.before.offset + edit.patch.at)
        assertEquals("第一段甲。\n第二段乙。", edit.patch.after.text)
        assertFalse(s.route("确认", "确认", edit.patch.after) is VoiceResult.Edit)
        assertFalse(s.route("把第二段改成乙", "", local) is VoiceResult.Edit)
    }

    @Test fun paragraphAndDeletionChooseGroundedMatchesOnly() = runBlocking {
        val s = UnifiedSpeech()
        assertTrue(s.route("请删除甲", "", doc) is VoiceResult.Hold)
        assertEquals("第一段甲。\n第二段。", (s.route("第二段", "", doc) as VoiceResult.Edit).patch.after.text)
        s.ask(doc)
        assertTrue(s.route("第三处", "", doc) is VoiceResult.Hold)
        assertTrue(s.route("第一处", "", doc) is VoiceResult.Edit)
    }

    @Test fun refusalStaleFieldAndOrdinarySpeechDoNotApplyOldChoice() = runBlocking {
        val s = UnifiedSpeech()
        s.ask(local)
        assertTrue(s.route("取消", "取消", local) is VoiceResult.Hold)
        assertFalse(s.route("确认", "确认", local) is VoiceResult.Insert)
        s.ask(local)
        assertTrue(s.route("第二处", "第二处", local.copy(offset=41)) is VoiceResult.Hold)
        s.ask(doc)
        s.forget()
        assertTrue(s.route("第二处", "第二处", doc) is VoiceResult.Hold)
        s.ask(doc)
        assertEquals(VoiceResult.Insert("明天再说"), s.route("明天再说", "明天再说", doc))
        assertFalse(s.route("第二处", "第二处", doc) is VoiceResult.Edit)
        assertEquals(VoiceResult.Insert("确认"), s.route("听写，确认", "", doc))
    }
}
