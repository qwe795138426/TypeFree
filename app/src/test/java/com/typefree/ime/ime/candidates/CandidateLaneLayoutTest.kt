package com.typefree.ime.ime.candidates

import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateLaneLayoutTest {
    @Test fun longFirstLeavesUsableTailAfterFixedControlsTakeTheirSpace() {
        // Width given to the lane, not total screen width. An old 180dp chip
        // would leave only 13px of tail in the 195px example at 1x density.
        for ((width, expectedTail) in listOf(320 to 106, 195 to 72, 129 to 63, 80 to 39)) {
            val (first, tail) = measure(width, naturalFirst = 180, hasAlternatives = true)
            assertTrue("$width leaves $tail", tail >= expectedTail)
            assertEquals(width, first + 2 + tail)
        }
        val (first, tail) = measure(390, naturalFirst = 360, hasAlternatives = true, pixelDensity = 2f)
        assertEquals(144, tail)
        assertEquals(390, first + 4 + tail)
    }

    @Test fun shortFirstIsNotStretchedAndOnlyCandidateKeepsItsNaturalAvailableWidth() {
        assertEquals(43 to 84, measure(129, naturalFirst = 43, hasAlternatives = true))
        assertEquals(127 to 0, measure(129, naturalFirst = 180, hasAlternatives = false))
        assertEquals(0 to 0, measure(0, naturalFirst = 180, hasAlternatives = true))
    }

    private fun measure(width: Int, naturalFirst: Int, hasAlternatives: Boolean, pixelDensity: Float = 1f): Pair<Int, Int> {
        val first = Probe(naturalFirst)
        val tail = Probe(400)
        val scope = object : MeasureScope {
            override val density = pixelDensity
            override val fontScale = 1f
            override val layoutDirection = LayoutDirection.Ltr
        }
        val result = with(candidateLaneMeasurePolicy(hasAlternatives)) {
            scope.measure(listOf(first, tail), Constraints.fixed(width, 42))
        }
        assertEquals(width, result.width)
        assertEquals(42, result.height)
        assertEquals(1, first.measures)
        assertEquals(1, tail.measures)
        return first.width to tail.width
    }

    private class Probe(private val naturalWidth: Int) : Measurable {
        override val parentData: Any? = null
        var measures = 0
        var width = -1
        override fun measure(constraints: Constraints): Placeable {
            measures++
            width = naturalWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            val size = IntSize(width, constraints.maxHeight)
            return object : Placeable() {
                init { measuredSize = size; measurementConstraints = constraints }
                override fun get(alignmentLine: AlignmentLine) = AlignmentLine.Unspecified
                override fun placeAt(position: IntOffset, zIndex: Float, layerBlock: (GraphicsLayerScope.() -> Unit)?) = Unit
            }
        }
        override fun minIntrinsicWidth(height: Int) = naturalWidth
        override fun maxIntrinsicWidth(height: Int) = naturalWidth
        override fun minIntrinsicHeight(width: Int) = 42
        override fun maxIntrinsicHeight(width: Int) = 42
    }
}
