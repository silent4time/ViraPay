package ir.virapay.app

/** Pure text helpers for the license screen (no Android dependencies, unit-tested). */
object LicenseFormat {
    const val BULLET = '•'
    private const val LRI = '\u2066' // LEFT-TO-RIGHT ISOLATE
    private const val PDI = '\u2069' // POP DIRECTIONAL ISOLATE

    /**
     * Shows only the first 4 and last 4 letters/digits; every other letter/digit becomes •,
     * separators (like -) stay. "CB37-1F2E-9D0C-A4B2" -> "CB37-••••-••••-A4B2".
     * Keys with 8 or fewer letters/digits are fully masked, so nothing leaks from short input.
     */
    fun maskKey(key: String): String {
        val k = key.trim().uppercase()
        val total = k.count { it.isLetterOrDigit() }
        if (total == 0) return ""
        var i = 0
        return buildString {
            for (c in k) {
                if (!c.isLetterOrDigit()) { append(c); continue }
                val show = total > 8 && (i < 4 || i >= total - 4)
                append(if (show) c else BULLET)
                i++
            }
        }
    }

    /** Placeholder for a phone that was activated before the key was kept (2.0.2). */
    const val UNKNOWN_MASK = "••••-••••-••••-••••"

    /** Wraps Latin text (key, device id) so it stays left-to-right inside a Persian sentence. */
    fun ltr(text: String): String = "$LRI$text$PDI"
}
