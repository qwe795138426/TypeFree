package com.typefree.ime.ime

internal object QuickPastePolicy {
    private val secretHint = Regex(
        "验证码|驗證碼|校验码|动态码|動態碼|密码|密碼|口令|私钥|私鑰|助记词|助記詞|" +
            "password|passcode|verification[ -]?code|one[ -]?time|security code|\\botp\\b|" +
            "private key|api[_ -]?key|access[_ -]?token|bearer\\s|(?:token|secret|auth|code)=|sk-[a-z0-9]",
        RegexOption.IGNORE_CASE
    )
    private val standaloneCode = Regex("[0-9]{4,8}")
    private val longNumber = Regex("(?<![0-9])(?:[0-9][ -]?){10,19}(?![0-9])")
    private val opaque = Regex("[a-zA-Z0-9_+/=-]{28,}")

    fun sensitive(text: String): Boolean {
        if (secretHint.containsMatchIn(text) || standaloneCode.matches(text) || longNumber.containsMatchIn(text) ||
            opaque.containsMatchIn(text) || com.typefree.ime.ime.clipboard.ClipboardSmartExtractor.containsVerificationCode(text)) return true
        return text.length >= 6 && text.none(Char::isWhitespace) && text.all { it in '!'..'~' } &&
            text.any(Char::isLetter) && text.any(Char::isDigit) && !text.startsWith("https://", true)
    }

    fun remainingMs(copiedAt: Long, now: Long): Long {
        if (copiedAt <= 0 || copiedAt > now) return 0
        return (45_000L - (now - copiedAt)).coerceAtLeast(0L)
    }
}
