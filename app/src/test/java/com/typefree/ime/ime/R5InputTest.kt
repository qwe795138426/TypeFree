package com.typefree.ime.ime

import com.typefree.ime.data.SnippetEntry
import com.typefree.ime.ime.engine.CandidateMerger
import com.typefree.ime.ime.flypy.FlypyCandidate
import org.junit.Assert.*
import org.junit.Test

class R5InputTest {
    @Test fun optimisticSuffixExpiresAndCannotCrossTargets() {
        var ns = 0L
        val tail = PendingEnglishContext { ns }
        fun seed() = tail.record("hello", 5, false)
        seed()
        assertEquals("hello", tail.resolve("hell", 5, false))
        ns += 600_000_001
        assertEquals("hell", tail.resolve("hell", 5, false))
        seed()
        assertEquals("he", tail.resolve("he", 6, false))
        seed()
        assertEquals("he", tail.resolve("he", 5, true))
        seed()
        assertEquals("", tail.resolve("", 5, false))
        assertEquals("he", tail.resolve("he", 5, false))
        seed()
        tail.clear()
        assertEquals("he", tail.resolve("he", 5, false))
    }

    @Test fun indexedAliasesMatchFullScanAcrossCommandsAndPrivacyModes() {
        val source = listOf(
            SnippetEntry(title = "邮箱", flypyCode = "/yx", content = "test@example.invalid"),
            SnippetEntry(flypyCode = "YX", content = "two"),
            SnippetEntry(flypyCode = ";yx", content = "{{clipboard}}"),
            SnippetEntry(flypyCode = "/yx", content = "disabled", enabled = false),
            SnippetEntry(flypyCode = "/orq", content = "day"),
            SnippetEntry(content = "other")
        )
        val scan = CandidateMerger.normalizeSnippets(source)
        val indexed = CandidateMerger.indexSnippets(source)
        val base = listOf(FlypyCandidate("邮箱"), FlypyCandidate("邮箱地址"))
        for (code in listOf("yx", "orq", "y", "zzz", "/yx", "/", "/99", ";f", ";w")) {
            for (private in listOf(false, true)) for (inline in listOf(false, true)) {
                fun merge(items: List<SnippetEntry>) = CandidateMerger.mergeCandidates(
                    code, base, items, nowMillis = 12345678L, incognito = private,
                    inlineSnippetCandidatesEnabled = inline, clipboardText = "synthetic"
                )
                assertEquals(code, merge(scan), merge(indexed))
            }
        }
    }

    @Test fun replacingSnippetSnapshotDropsOldSemanticMatches() {
        val old = SnippetEntry(title = "邮箱", flypyCode = "/yx", content = "old@example.invalid")
        val base = listOf(FlypyCandidate("邮箱"))
        fun results(entries: List<SnippetEntry>, private: Boolean = false) =
            CandidateMerger.mergeCandidates("zzz", base, entries, incognito = private).map { it.text }
        val index = CandidateMerger.indexSnippets(listOf(old))
        assertEquals(listOf("邮箱", old.content), results(index))
        assertEquals(listOf("邮箱"), results(index, true))
        assertEquals(listOf("邮箱"), results(CandidateMerger.indexSnippets(listOf(old.copy(allowAiSlot = false)))))
        val replacement = old.copy(content = "new@example.invalid")
        assertEquals(listOf("邮箱", replacement.content), results(CandidateMerger.indexSnippets(listOf(replacement))))
    }
}
