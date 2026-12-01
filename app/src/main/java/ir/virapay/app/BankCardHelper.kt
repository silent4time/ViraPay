package ir.virapay.app

object BankCardHelper {
    data class BankInfo(val name: String, val drawable: Int)

    private val banks = listOf(
        BankInfo("ملت", R.drawable.card_mellat),
        BankInfo("ملی", R.drawable.card_melli),
        BankInfo("پارسیان", R.drawable.card_parsian),
        BankInfo("سامان", R.drawable.card_saman),
        BankInfo("پاسارگاد", R.drawable.card_pasargad),
        BankInfo("صادرات", R.drawable.card_saderat),
        BankInfo("تجارت", R.drawable.card_tejarat),
        BankInfo("کشاورزی", R.drawable.card_keshavarzi),
        BankInfo("رفاه", R.drawable.card_refah),
        BankInfo("سپه", R.drawable.card_sepah),
        BankInfo("آینده", R.drawable.card_ayandeh),
        BankInfo("انصار", R.drawable.card_ansar)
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
            s.contains("tejarat") || s.contains("تجارت") || n.startsWith("627353") || n.startsWith("585983") -> banks[6]
            s.contains("keshavarzi") || s.contains("کشاورزی") || n.startsWith("603770") || n.startsWith("639217") -> banks[7]
            s.contains("refah") || s.contains("رفاه") || n.startsWith("589463") -> banks[8]
            s.contains("sepah") || s.contains("سپه") || n.startsWith("589210") || n.startsWith("627381") -> banks[9]
            s.contains("ayandeh") || s.contains("آینده") || n.startsWith("636214") -> banks[10]
            s.contains("ansar") || s.contains("انصار") || n.startsWith("627381") -> banks[11]
            else -> BankInfo("عمومی", R.drawable.card_generic)
        }
    }
}
