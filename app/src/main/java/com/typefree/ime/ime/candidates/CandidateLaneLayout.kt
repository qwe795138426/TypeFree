package com.typefree.ime.ime.candidates

import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.unit.dp

/** The outer strip sets aside its fixed controls before giving this lane a width. */
internal fun candidateLaneMeasurePolicy(hasAlternatives: Boolean) = MeasurePolicy { children, constraints ->
    val width = constraints.maxWidth
    val gap = 2.dp.roundToPx().coerceAtMost(width)
    val contentWidth = width - gap
    // A short first candidate still wraps naturally. When the first is long, leave
    // a useful scroll viewport even in the floating or one-handed keyboard.
    val reserve = if (hasAlternatives) minOf(contentWidth / 2, maxOf(72.dp.roundToPx(), contentWidth / 3)) else 0
    val first = children[0].measure(constraints.copy(minWidth = 0, maxWidth = contentWidth - reserve))
    val tailWidth = contentWidth - first.width
    val tail = children[1].measure(constraints.copy(minWidth = tailWidth, maxWidth = tailWidth))
    val height = maxOf(first.height, tail.height)
    layout(width, height) {
        first.placeRelative(0, (height - first.height) / 2)
        tail.placeRelative(first.width + gap, (height - tail.height) / 2)
    }
}
