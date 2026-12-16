package com.mbafford.notifire

/**
 * Finds the one-time code in a text message ("123456 is your verification code", "Your
 * Example code: 482-913", "G-582913 is your Google verification code").
 *
 * A message only counts if it talks about a code somewhere (see [KEYWORD]), so "Your order
 * 123456 has shipped" finds nothing. Prices, times, decimals, phone numbers and URLs are
 * skipped. Among the candidates, the one closest to a keyword wins.
 */
object Codes {
    private val KEYWORD = Regex(
        "code|passcode|\\bpin\\b|\\botp\\b|one[- ]?time|verif|authenticat|\\b2fa\\b|\\bmfa\\b|" +
            "security|log ?in|sign[- ]?in|password|token|confirm",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 4-8 digits, or 3+3 split by a space or dash. Not part of a longer number, price, time,
     * decimal, URL or phone number (a digit-dash before or after), but "G-123456" is fine.
     */
    private val DIGITS = Regex("(?<![\\d$€£¥.,:/#@=])(?<!\\d-)(\\d{3}[- ]\\d{3}|\\d{4,8})(?![\\d%]|[-.,:/]\\d)")

    /** Mixed letters and digits, all caps, e.g. "K7Q2PX": only taken right after a keyword. */
    private val ALNUM = Regex("\\b(?=[A-Z0-9]*\\d)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{5,8}\\b")

    /** Android hides codes from notification listeners that aren't trusted (Android 15+). */
    private val REDACTED = Regex("sensitive notification content hidden|content hidden", RegexOption.IGNORE_CASE)

    fun isRedacted(text: String) = REDACTED.containsMatchIn(text)

    /** The code in [text], with any space or dash taken out, or null if there isn't one. */
    fun find(text: String): String? {
        val keywords = KEYWORD.findAll(text).map { it.range }.toList()
        if (keywords.isEmpty()) return null
        val urls = Regex("\\S*(?:https?://|www\\.)\\S*|\\S+\\.(?:com|net|org|io|co|me|ly)/\\S*", RegexOption.IGNORE_CASE)
            .findAll(text).map { it.range }.toList()
        fun inUrl(r: IntRange) = urls.any { r.first >= it.first && r.last <= it.last }
        fun distance(r: IntRange) = keywords.minOf { k ->
            when {
                r.first > k.last -> r.first - k.last
                k.first > r.last -> k.first - r.last
                else -> 0
            }
        }

        val digits = DIGITS.findAll(text).map { it.groups[1]!! }
            .filterNot { inUrl(it.range) || looksLikeYear(it.value, text, it.range) }
            .toList()
        val alnum = ALNUM.findAll(text).filterNot { inUrl(it.range) }
            .filter { distance(it.range) <= 12 }
            .toList()

        val best = (digits.map { it.value to it.range } + alnum.map { it.value to it.range })
            .minByOrNull { (value, range) ->
                // Closest to a keyword; 6-digit codes break ties, then the earlier one.
                distance(range) * 10 + (if (value.filter(Char::isDigit).length == 6) 0 else 5)
            } ?: return null
        return best.first.replace(" ", "").replace("-", "")
    }

    /** "in 2026", "Dec 15, 2026": a 4-digit 19xx/20xx next to a month or date words. */
    private fun looksLikeYear(value: String, text: String, range: IntRange): Boolean {
        if (value.length != 4 || !(value.startsWith("19") || value.startsWith("20"))) return false
        val before = text.substring(maxOf(0, range.first - 12), range.first)
        return Regex("(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)\\w*\\.?\\s+\\d{0,2},?\\s*$|\\b(in|since|of|year)\\s+$", RegexOption.IGNORE_CASE)
            .containsMatchIn(before)
    }

    /** "482913" shown as "482 913" so it's easy to read off the screen. */
    fun pretty(code: String): String =
        if (code.length >= 6 && code.all(Char::isDigit)) code.chunked(if (code.length == 8) 4 else 3).joinToString(" ")
        else code
}
