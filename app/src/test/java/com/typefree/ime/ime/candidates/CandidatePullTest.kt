package com.typefree.ime.ime.candidates

import org.junit.Assert.*
import org.junit.Test

class CandidatePullTest {
    @Test fun groupedHeadDoesNotSkipOrRepeatAnyNativeIndex() {
        with(CandidatePaginationGuard) {
            for (count in listOf(0, 1, 2, 8, 9, 10, 24, 80, 1200)) {
                val head = (1 until minOf(count, FIRST_LAZY_INDEX)).toList()
                val tail = (1 until stripItemCount(count)).map { it - 1 + FIRST_LAZY_INDEX }
                assertEquals((1 until count).toList(), head + tail)
            }
        }
    }

    @Test fun lazyStripWaitsForCurrentLayoutAndLastVisibleItem() {
        with(CandidatePaginationGuard) {
            assertFalse(isLazyStripNearEnd(24, 80, 23, 0, true)) // stale layout after appending
            assertFalse(isLazyStripNearEnd(24, 24, 22, 0, true))
            assertFalse(isLazyStripNearEnd(24, 24, 23, 49, true))
            assertFalse(isLazyStripNearEnd(3, 3, 2, -20, false))
            assertTrue(isLazyStripNearEnd(24, 24, 23, 48, true))
            assertTrue(isLazyStripNearEnd(24, 24, 23, 0, true))
        }
    }

    @Test fun horizontalScrollCannotTurnIntoPull() {
        val p = CandidatePull(false, 8f)
        p.update(13f, -5f)
        p.update(0f, -40f)
        assertFalse(p.finish(0f, -40f, 24f))
    }
    @Test fun retractAndDiagonalReleaseCancel() {
        val p = CandidatePull(false, 8f)
        p.update(1f, -11f)
        assertTrue(p.claimed)
        assertFalse(p.finish(0f, -6f, 24f))
        assertFalse(p.finish(40f, -26f, 24f))
        assertTrue(p.finish(4f, -32f, 24f))
    }
    @Test fun expandedOnlyAcceptsDownwardMotion() {
        val p = CandidatePull(true, 8f)
        p.update(3f, 14f)
        assertTrue(p.finish(4f, 38f, 32f))
        assertFalse(p.finish(0f, -50f, 32f))
        assertFalse(CandidatePull(true, 8f).apply { update(0f, -12f) }.claimed)
    }
}
