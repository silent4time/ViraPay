package ir.virapay.app

object BankCardHelper {
    data class BankInfo(val name: String, val drawable: Int)

    // Simple mapping based on common Iranian bank SMS senders or BIN prefixes
    private val banks = listOf(
        BankInfo("ملت", R.drawable.card_mellat),
        BankInfo("ملی", R.drawable.card_melli),
        BankInfo("پارسیان", R.drawable.card_parsian),
        BankInfo("سامان", R.drawable.card_saman),
        BankInfo("پاسارگاد", R.drawable.card_pasargad),
        BankInfo("صادرات", R.drawable.card_saderat)
    )

    fun detect(sender: String, number: String): BankInfo {
        val s = sender.lowercase()
        val n = number.filter { it.isDigit() }
        return when {
            s.contains("mellat") || s.contains("ملت") || n.startsWith("610433") || n.startsWith("991975") -> banks[0]
            s.contains("melli") || s.contains("ملی") || n.startsWith("603799") || n.startsWith("589210") -> banks[1]
            s.contains("parsian") || s.contains("پارسیان") || n.startsWith("622106") || n.startsWith("627884") -> banks[2]
            s.contains("saman") || s.contains("سامان") || n.startsWith("621986") -> banks[3]
            s.contains("pasargad") || s.contains("پاسارگاد") || n.startsWith("502229") || n.startsWith("639347") -> banks[4]
            s.contains("saderat") || s.contains("صادرات") || n.startsWith("603769") -> banks[5]
            else -> BankInfo("عمومی", R.drawable.card_generic)
        }
    }
}
