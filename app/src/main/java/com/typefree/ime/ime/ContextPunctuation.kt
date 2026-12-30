package com.typefree.ime.ime

/** Only the trailing token is examined; never retain or transmit editor content. */
internal object ContextPunctuation {
    private val ascii = mapOf("。" to ".", "，" to ",", "：" to ":", "；" to ";", "！" to "!", "？" to "?")
    private val domain = Regex("(?:[a-z0-9-]+\\.)+[a-z]{2,}(?:[/:?#].*)?", RegexOption.IGNORE_CASE)
    private val number = Regex("[+-]?[0-9]+")
    private val email = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]*")

    fun resolve(symbol: String, asciiField: Boolean, read: () -> String): String {
        val replacement = ascii[symbol] ?: return symbol
        if (asciiField) return replacement
        val context = read().takeLast(64)
        val token = context.takeLastWhile { it in '!'..'~' }
        if (token.isEmpty()) return symbol
        if (symbol == "。" && number.matches(token) && !context.dropLast(token.length).trimEnd().endsWith("第")) return "."
        if (symbol == "：" && token.lowercase() in setOf("http", "https", "ftp")) return ":"
        if (token.startsWith("https://", true) || token.startsWith("http://", true) ||
            token.equals("www", true) || email.matches(token) || domain.matches(token)) return replacement
        return symbol
    }
}
