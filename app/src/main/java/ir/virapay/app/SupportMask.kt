package ir.virapay.app

/**
 * A support message must not carry a card number or a bank SMS.
 * Version, phone model and the app log are allowed after this filter.
 */
object SupportMask {
    private val card = Regex("(?:\\d[\\s-]*){16,}")

    fun clean(text: String): String {
        val kept = text.lineSequence().filter { line ->
            val digits = line.count { it.isDigit() }
            val bank = line.contains("واریز") || line.contains("برداشت") ||
                line.contains("مانده") || line.contains("موجودی")
            !(bank && digits >= 8)
        }.joinToString("\n")
        return card.replace(kept, "••••")
    }
}
