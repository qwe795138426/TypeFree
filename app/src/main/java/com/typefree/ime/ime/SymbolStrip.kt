package com.typefree.ime.ime

import kotlin.math.abs
import kotlin.math.roundToInt


internal data class SymbolStrip(val items: List<String>, val home: Int, val step: Float) {
    fun index(dx: Float) = (home + (dx / step).roundToInt()).coerceIn(items.indices)

    fun withHomeLabel(label: String) = copy(items = items.mapIndexed { i, value -> if (i == home) label else value })

    fun startsInward(dx: Float, dy: Float): Boolean {
        val travel = if (home == 0) dx else -dx
        return travel >= step * 0.6f && travel > abs(dy) * 1.4f
    }

    fun stableIndex(dx: Float, previous: Int): Int {
        // Keep the selection stable when the thumb rests on a cell boundary.
        if (abs(dx - (previous - home) * step) < step * 0.6f) return previous
        return index(dx)
    }

    companion object {
        fun punctuation(fromComma: Boolean, step: Float): SymbolStrip {
            val symbols = if (fromComma) listOf("×", "、", "：", "；", "——")
                else listOf("～", "……", "！", "？", "×")
            return SymbolStrip(symbols, if (fromComma) 0 else symbols.lastIndex, step)
        }

        private val choices = mapOf(
            'q' to "!！?？", 'w' to "@#&%", 'e' to "#€¥$", 'r' to "$¥€£", 't' to "%‰~^",
            'y' to "^&|~", 'u' to "&+−=", 'i' to "*×÷/", 'o' to "(（[【", 'p' to ")）]】",
            's' to "#&%_", 'd' to "@%&*", 'f' to "$¥€£", 'g' to "～^`|", 'h' to "_+—=",
            'l' to ":：;；", 'z' to "'\"~^", 'b' to "/、\\|", 'n' to "!！?？", 'm' to "?？!！"
        )

        fun create(key: Char, primary: String, center: Float, width: Float, cell: Float): SymbolStrip? {
            val alternatives = choices[key] ?: return null
            if (width <= 0 || cell <= 0 || primary.length != 1) return null
            val items = alternatives.map { it.toString() }.filter { it != primary }.toMutableList()
            val step = minOf(cell, width / (items.size + 1))
            val home = (items.size / 2).coerceAtMost((center / step).toInt())
                .coerceAtLeast(items.size - ((width - center) / step).toInt()).coerceIn(0, items.size)
            items.add(home, primary)
            return SymbolStrip(items, home, step)
        }
    }
}
