package com.typefree.ime.ime

/**
 * Commit both halves in one editor batch. InputConnection's cursor position 0 is
 * relative to the start of the inserted text, not the editor's absolute cursor.
 * Avoid querying selection after a commit: some editors report the old selection
 * until the batch ends, and extracted/surrounding text may be windowed.
 */
internal fun commitPairedSymbolAtCursor(
    open: String,
    close: String,
    selected: String,
    commitText: (CharSequence, Int) -> Boolean
): Boolean {
    if (selected.isNotEmpty()) {
        return commitText(open + selected + close, 1)
    }
    if (open.isNotEmpty() && !commitText(open, 1)) return false
    return close.isEmpty() || commitText(close, 0)
}
