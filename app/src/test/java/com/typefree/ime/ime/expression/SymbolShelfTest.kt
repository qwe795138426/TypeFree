package com.typefree.ime.ime.expression

import org.junit.Assert.*
import org.junit.Test

class SymbolShelfTest {
    @Test fun savedEntriesRetainPairingAndRejectUnknownValues() {
        val items = ExtendedSymbols.byCategory.values.flatten() + SymbolShelf.code
        assertEquals(items.distinct(), SymbolShelf.decode(SymbolShelf.encode(items) + "\nunknown"))
        val pair = SymbolShelf.code.first()
        assertTrue(pair.isPaired)
        assertEquals(listOf(pair), SymbolShelf.toggle(emptyList(), pair))
        assertTrue(SymbolShelf.toggle(listOf(pair), pair).isEmpty())
    }

    @Test fun recentIsBoundedAndUnique() {
        SymbolShelf.clear()
        try {
            SymbolShelf.code.forEach(SymbolShelf::record)
            val again = SymbolShelf.code.last()
            SymbolShelf.record(again)
            assertEquals(24, SymbolShelf.recent.size)
            assertEquals(again, SymbolShelf.recent.first())
            assertEquals(SymbolShelf.recent.distinct(), SymbolShelf.recent)
        } finally {
            SymbolShelf.clear()
        }
    }
}
