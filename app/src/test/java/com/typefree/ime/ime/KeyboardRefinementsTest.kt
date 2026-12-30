package com.typefree.ime.ime

import com.typefree.ime.ime.engine.RecentSelections
import com.typefree.ime.ime.flypy.FlypyCandidate
import org.junit.Assert.*
import org.junit.Test

class KeyboardRefinementsTest {
    @Test fun learningKeepsFirstChoiceAndResetsInMemory() {
        val history = RecentSelections()
        val items = listOf("你", "尼", "拟", "尼").map { FlypyCandidate(it) }
        history.record("ni", "拟")
        assertEquals(items.take(3), history.rank("ni", items))
        history.record("ni", "拟")
        val ranked = history.rank("ni", items)
        assertSame(items.first(), ranked.first())
        assertSame(items[2], ranked[1])
        assertEquals(items.take(3), history.rank("other", items))
        history.clear()
        assertEquals(items.take(3), history.rank("ni", items))
    }

    @Test fun shortTermBoostDecaysWithoutChangingFirstCandidate() {
        var time = 0L
        val history = RecentSelections { time }
        val words = listOf("你", "尼", "拟").map { FlypyCandidate(it) }
        repeat(2) { history.record("ni", "拟") }
        assertSame(words[2], history.rank("ni", words)[1])
        time += 3_600_000_000_000L
        assertEquals(words, history.rank("ni", words))
        time += 5 * 3_600_000_000_000L
        history.record("ni", "拟")
        assertEquals(words, history.rank("ni", words))
    }

    @Test fun stripKeepsDefaultUnderThumbAtBothEdges() {
        val left = SymbolStrip.create('q', "1", 18f, 360f, 40f)!!
        val right = SymbolStrip.create('p', "0", 342f, 360f, 40f)!!
        assertEquals("1", left.items[left.index(0f)])
        assertEquals("0", right.items[right.index(0f)])
        assertEquals(0, left.home)
        assertEquals(right.items.lastIndex, right.home)
        assertEquals("!", left.items[left.index(40f)])
        assertEquals(0, right.index(-1000f))
        assertNull(SymbolStrip.create('c', "复", 90f, 360f, 40f))
    }

    @Test fun punctuationPreviewStartsAtThePressedKeyAndCanReturnHome() {
        for (comma in listOf(true, false)) {
            val strip = SymbolStrip.punctuation(comma, 40f)
            val dx = if (comma) 28f else -28f
            assertTrue(strip.startsInward(dx, 2f))
            assertFalse(strip.startsInward(-dx, 2f))
            assertFalse(strip.startsInward(dx, 38f))
            val home = if (comma) ";" else "."
            assertEquals(home, strip.withHomeLabel(home).items[strip.home])
            assertEquals("×", strip.items[strip.home])
            val picked = strip.stableIndex(dx, strip.home)
            assertEquals(if (comma) "、" else "？", strip.items[picked])
            assertEquals(picked, strip.stableIndex(dx * .75f, picked))
            assertEquals(strip.home, strip.stableIndex(0f, picked))
        }
    }

    @Test fun punctuationTouchesOnlyLocalToken() {
        assertEquals(".", ContextPunctuation.resolve("。", false) { "价格 3" })
        assertEquals(".", ContextPunctuation.resolve("。", false) { "abc@example" })
        assertEquals("?", ContextPunctuation.resolve("？", false) { "看 https://example.com" })
        assertEquals("。", ContextPunctuation.resolve("。", false) { "今天很好" })
        assertEquals("，", ContextPunctuation.resolve("，", false) { "2026" })
        assertEquals(".", ContextPunctuation.resolve("。", true) { error("unexpected read") })
        assertEquals("@", ContextPunctuation.resolve("@", false) { error("unexpected read") })
    }

    @Test fun cursorSkipsSurrogatePairsAndCombiningMarks() {
        val text = "甲😀e\u0301乙"
        assertEquals(3, ImeLogic.cursorBoundary(text, 1, 1))
        assertEquals(3, ImeLogic.cursorBoundary(text, 5, -1))
        assertEquals(0, ImeLogic.cursorBoundary(text, 1, -10))
        assertEquals(text.length, ImeLogic.cursorBoundary(text, 3, 8))
    }

    @Test fun quickPasteIgnoresSecretsAndExpiredCopies() {
        for (sample in listOf("验证码：123456", "123456", "password: example", "https://example.org/?token=placeholder", "4111 1111 1111 1111")) {
            assertTrue(QuickPastePolicy.sensitive(sample))
        }
        assertFalse(QuickPastePolicy.sensitive("晚上一起吃饭吗"))
        assertFalse(QuickPastePolicy.sensitive("https://example.org"))
        assertEquals(0L, QuickPastePolicy.remainingMs(0, 1))
        assertEquals(0L, QuickPastePolicy.remainingMs(100, 45100))
        assertEquals(1000L, QuickPastePolicy.remainingMs(100, 44100))
    }

    @Test fun swipeRequiresVerticalTravel() {
        fun move(dx: Float, dy: Float) = KeyFlick(52f, 1f, true, true).move(dx, dy, 150)
        assertEquals(KeyFlick.Phase.TAP, move(22f, -21f))
        assertEquals(KeyFlick.Phase.UP, move(4f, -22f))
        assertEquals(KeyFlick.Phase.DOWN, move(4f, 22f))
        assertEquals(KeyFlick.Phase.TAP, move(0f, -4f))
    }
}
