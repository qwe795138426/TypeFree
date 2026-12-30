package com.typefree.ime.ime

/** One short optimistic suffix while a host is catching up with the last letter. */
internal class PendingEnglishContext(private val nanos: () -> Long = System::nanoTime) {
    private var suffix = ""
    private var session = 0
    private var inline = false
    private var recordedAt = 0L

    fun record(text: String, token: Int, isInline: Boolean) {
        suffix = text.takeLast(32)
        session = token
        inline = isInline
        recordedAt = nanos()
    }

    fun resolve(actual: String, token: Int, isInline: Boolean): String {
        if (suffix.isEmpty()) return actual
        if (token != session || isInline != inline || nanos() - recordedAt !in 0L..600_000_000L ||
            actual.isEmpty() || !suffix.startsWith(actual) || actual.length >= suffix.length
        ) {
            clear()
            return actual
        }
        return suffix
    }

    fun clear() { suffix = "" }
}
