package com.typefree.ime.ime.expression

internal object SymbolShelf {
    val code = listOf("()", "[]", "{}", "<>", "\"\"", "''").map {
        SymbolItem(it, pairedOpen = it.take(1), pairedClose = it.takeLast(1))
    } + listOf("=", "==", "!=", "<=", ">=", "=>", "->", "&&", "||", "!", "?", ":", ";", "_", "/", "\\", "|", "`", "@", "#", "$", "%", "&", "*", "+", "-", "~", "^", "//", "::").map { SymbolItem(it) }

    // Only catalog entries, never user-entered strings or surrounding text.
    private val catalog by lazy { (ExtendedSymbols.byCategory.values.flatten() + code).associateBy { id(it) } }
    private fun id(item: SymbolItem) = listOf(item.display, item.commitText, item.pairedOpen.orEmpty(), item.pairedClose.orEmpty()).joinToString("\u001f")
    fun encode(items: List<SymbolItem>) = items.joinToString("\n") { id(it) }
    fun decode(value: String) = value.lineSequence().mapNotNull { catalog[it] }.distinct().toList()
    fun toggle(items: List<SymbolItem>, item: SymbolItem) = if (item in items) items - item else items + item
    var recent = emptyList<SymbolItem>()
        private set
    fun record(item: SymbolItem) { recent = (listOf(item) + (recent - item)).take(24) }
    fun clear() { recent = emptyList() }
}
