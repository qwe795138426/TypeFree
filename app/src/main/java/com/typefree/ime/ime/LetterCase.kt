package com.typefree.ime.ime

/** An automatic capital is not a physical Shift tap. Only two consecutive user taps lock. */
internal data class LetterCase(
    val mode: ShiftKeyState = ShiftKeyState.OFF,
    private val automatic: Boolean = false,
    private val firstTap: Long? = null
) {
    fun auto(enabled: Boolean): LetterCase = when {
        enabled && mode == ShiftKeyState.OFF && firstTap == null -> LetterCase(ShiftKeyState.ONCE, true)
        !enabled && automatic -> LetterCase()
        else -> this
    }

    fun tap(uptime: Long): LetterCase {
        if (mode == ShiftKeyState.CAPS_LOCK) return LetterCase()
        if (firstTap != null && uptime - firstTap in 0L..ImeLogic.DOUBLE_TAP_SHIFT_MS) {
            return LetterCase(ShiftKeyState.CAPS_LOCK)
        }
        // At sentence start the first tap *disables* automatic ONCE. It still counts.
        val next = ImeLogic.nextShiftState(mode, Long.MAX_VALUE)
        return LetterCase(next, firstTap = uptime)
    }

    fun hold() = if (mode == ShiftKeyState.CAPS_LOCK) LetterCase() else LetterCase(ShiftKeyState.CAPS_LOCK)
    fun afterLetter() = if (mode == ShiftKeyState.ONCE || firstTap != null) LetterCase() else this
    fun interrupt() = if (firstTap != null) copy(firstTap = null) else this
    fun text(lower: String) = if (mode == ShiftKeyState.OFF) lower else lower.uppercase()
}
