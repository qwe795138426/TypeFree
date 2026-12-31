package com.typefree.ime.reading

import org.junit.Assert.*
import org.junit.Test

class ReadingFindTest {
    @Test fun explicitScopeAndLiteralQuery() {
        assertEquals("交付日期", ReadingFind.query("请在正文里找交付日期。"))
        assertEquals("API v2", ReadingFind.query("帮我在选中的正文中，搜索：API v2"))
        assertEquals("复核：周五。", ReadingFind.query("请在正文里查找「复核：周五。」。"))
        assertEquals("然后整理", ReadingFind.query("在材料里找‘然后整理’"))
        assertEquals("甲".repeat(16), ReadingFind.query("帮我在材料里找" + "甲".repeat(16)))
        assertNull(ReadingFind.query("帮我在材料里找" + "甲".repeat(17)))
        assertEquals("甲".repeat(64), ReadingFind.query("在材料里找‘" + "甲".repeat(64) + "’"))
        assertNull(ReadingFind.query("在材料里找‘" + "甲".repeat(65) + "’"))
        assertNull(ReadingFind.query("在材料里找‘甲\n乙’"))
    }

    @Test fun questionReportedSpeechAndMixedInstructionsAreNotFindCommands() {
        for (line in listOf("找交付日期", "在材料里找", "不要在材料里找交付日期", "他说在材料里找交付日期",
            "在材料里找什么", "在材料里找交付日期吗", "在材料里找交付日期？", "在材料里找交付日期然后整理",
            "在材料里找交付日期不要复制", "在材料里找‘交付日期’，然后整理",
            "在材料里找‘交付日期", "在材料里找‘  ’", "听写，在材料里找交付日期")) {
            assertNull(line, ReadingFind.query(line))
        }
    }

    @Test fun freshReviewStatementsAndCompoundAnalysisAreNotLiteralQueries() {
        val phrases = listOf("在材料里找不到交付日期。", "在正文里找到了一个问题。", "在文章里找出错的原因并告诉我")
        assertEquals(listOf(null, null, null), phrases.map(ReadingFind::query))
    }

    @Test fun freshTwoNarrationsHaveNoExplicitFindTarget() {
        val phrases = listOf("在材料里找了半天也没找到交付日期。", "在正文里找到的日期是周五。")
        assertEquals(listOf(null, null), phrases.map(ReadingFind::query))
    }

    @Test fun directiveOrTargetBoundaryIsRequiredBeforeConsumingSpeech() {
        assertEquals("到期日", ReadingFind.query("请在正文里找到期日"))
        assertEquals("出货日期", ReadingFind.query("在材料里搜索：出货日期"))
        assertEquals("出货日期", ReadingFind.query("帮我在材料里查找出货日期"))
        assertEquals("不到交付日期", ReadingFind.query("在材料里找‘不到交付日期’"))
        assertEquals("不到交付日期", ReadingFind.query("在材料里找：不到交付日期"))
        assertEquals("出了一个问题🌱", ReadingFind.query("在正文里找『出了一个问题🌱』"))
        assertEquals("分析报告并发测试", ReadingFind.query("请在文章里找分析报告并发测试"))
        assertEquals("出错的原因并告诉我", ReadingFind.query("在文章里找‘出错的原因并告诉我’"))
        for (line in listOf("在正文里找不着交付日期", "在材料里找不出错因", "在正文里找着了原句",
            "在材料里找出了一处原句", "在正文里查找过交付日期", "在材料里搜索了交付日期",
            "在正文里定位到了一处", "在材料里找交付日期", "在材料里找一下交付日期",
            "请在文章里找交付日期并帮我分析", "请在正文里找交付日期再解释一下")) {
            assertNull(line, ReadingFind.query(line))
        }
    }

    @Test fun selectionVisitsOnlyExactOriginalRangesAndStopsAtBothEnds() {
        val text = "🌱先验证Api V2，再验证API V2。不是 API V3。"
        val selection = ReadingFindSelection(ReadingFind.matches(text, "api v2"))
        assertEquals(2, selection.count)
        assertFalse(selection.previous())
        assertEquals("Api V2", text.substring(selection.hit!!))
        assertTrue(selection.next())
        assertEquals("API V2", text.substring(selection.hit!!))
        assertFalse(selection.next())
        assertTrue(selection.previous())
        assertEquals(text.indexOf("Api V2"), selection.hit!!.first)
        assertEquals(listOf(0..1, 2..3), ReadingFind.matches("甲甲甲甲", "甲甲"))
        val missing = ReadingFindSelection(ReadingFind.matches(text, "API V1"))
        assertNull(missing.hit)
        assertFalse(missing.previous() || missing.next())
    }

    @Test fun excerptContainsOriginalSentenceAndDoesNotCutSurrogatePairs() {
        val sentence = "交付日期是周五。"
        val text = "第一句。${sentence}\n不在这一句。"
        val hit = ReadingFind.matches(text, "周五").single()
        assertEquals(sentence, text.substring(ReadingFind.excerpt(text, hit)))
        val long = "🌱" + "甲".repeat(79) + "交付" + "乙".repeat(79) + "🌱"
        val range = ReadingFind.excerpt(long, ReadingFind.matches(long, "交付").single())
        assertEquals(long, long.substring(range))
    }
}
