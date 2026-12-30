package com.typefree.ime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedSymbolCommitTest {
    private class Editor(text: String, start: Int, end: Int = start) {
        var text = text
        var start = start
        var end = end
        var composing: IntRange? = null
        val calls = mutableListOf<Pair<String, Int>>()

        fun commitText(value: CharSequence, newCursorPosition: Int): Boolean {
            val insertionStart = composing?.first ?: start
            val insertionEnd = composing?.let { it.last + 1 } ?: end
            text = text.replaceRange(insertionStart, insertionEnd, value)
            start = if (newCursorPosition > 0) {
                insertionStart + value.length + newCursorPosition - 1
            } else {
                insertionStart + newCursorPosition
            }.coerceIn(0, text.length)
            end = start
            composing = null
            calls += value.toString() to newCursorPosition
            return true
        }

        fun deleteBeforeCursor() {
            if (start == 0) return
            val previous = text.offsetByCodePoints(start, -1)
            text = text.removeRange(previous, start)
            start = previous
            end = start
        }
    }

    @Test
    fun insertsInsidePairAfterChineseAsciiAndSurrogatePrefix() {
        for (prefix in listOf("字", "hello", "𩽾", "")) {
            for ((left, right) in listOf("(" to ")", "（" to "）", "【" to "】", "「" to "」", "a" to "𩽾")) {
                val editor = Editor(prefix + "尾", prefix.length)
                assertTrue(commitPairedSymbolAtCursor(left, right, "", editor::commitText))
                assertEquals(prefix + left + right + "尾", editor.text)
                assertEquals(prefix.length + left.length, editor.start)
                assertEquals(listOf(left to 1, right to 0), editor.calls)
                editor.commitText("中", 1)
                assertEquals(prefix + left + "中" + right + "尾", editor.text)
            }
        }
    }

    @Test
    fun normalBackspaceAfterPairDoesNotDeletePrecedingCharacter() {
        val editor = Editor("字尾", 1)
        commitPairedSymbolAtCursor("（", "）", "", editor::commitText)
        editor.deleteBeforeCursor()
        assertEquals("字）尾", editor.text)
        assertEquals(1, editor.start)
    }

    @Test
    fun wrapsSelectionWithoutMovingCaretInside() {
        val editor = Editor("前选中文尾", 1, 4)
        commitPairedSymbolAtCursor("（", "）", "选中文", editor::commitText)
        assertEquals("前（选中文）尾", editor.text)
        assertEquals(6, editor.start)
        assertEquals(listOf("（选中文）" to 1), editor.calls)
    }

    @Test
    fun replacesComposingRangeAndDoesNotSplitSurrogate() {
        val editor = Editor("𩽾abc尾", 5)
        editor.composing = 2..4
        commitPairedSymbolAtCursor("(", ")", "", editor::commitText)
        assertEquals("𩽾()尾", editor.text)
        assertEquals(3, editor.start)
    }

    @Test
    fun oneSidedInsertionAndRejectedOpeningCommit() {
        val editor = Editor("字", 1)
        commitPairedSymbolAtCursor("", "）", "", editor::commitText)
        assertEquals("字）", editor.text)
        assertEquals(1, editor.start)
        commitPairedSymbolAtCursor("（", "", "", editor::commitText)
        assertEquals("字（）", editor.text)
        assertEquals(2, editor.start)
        var calls = 0
        assertFalse(commitPairedSymbolAtCursor("(", ")", "") { _, _ -> calls++; false })
        assertEquals(1, calls)
    }
}
