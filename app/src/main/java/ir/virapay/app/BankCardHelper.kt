package ir.virapay.app

object BankCardHelper {
    data class BankInfo(val name: String, val color: Int)

    private val mellat = BankInfo("ملت", 0xFFC62828.toInt())
    private val melli = BankInfo("ملی", 0xFF1565C0.toInt())
    private val parsian = BankInfo("پارسیان", 0xFF6D4C41.toInt())
    private val saman = BankInfo("سامان", 0xFF0277BD.toInt())
    private val pasargad = BankInfo("پاسارگاد", 0xFF1B5E20.toInt())
    private val saderat = BankInfo("صادرات", 0xFF0D47A1.toInt())
    private val tejarat = BankInfo("تجارت", 0xFF283593.toInt())
    private val keshavarzi = BankInfo("کشاورزی", 0xFF2E7D32.toInt())
    private val refah = BankInfo("رفاه", 0xFF00695C.toInt())
    /** Ansar was merged into Sepah. Its old name and BIN resolve here, not to a separate bank. */
    private val sepah = BankInfo("سپه", 0xFFB71C1C.toInt())
    private val ayandeh = BankInfo("آینده", 0xFFF9A825.toInt())
    private val resalat = BankInfo("رسالت", 0xFF00897B.toInt())
    private val generic = BankInfo("عمومی", 0xFF37474F.toInt())

    fun detect(sender: String, number: String): BankInfo {
        val s = sender.lowercase()
        val n = number.filter { it.isDigit() }
        return when {
            s.contains("mellat") || s.contains("ملت") || n.startsWith("610433") || n.startsWith("991975") -> mellat
            s.contains("melli") || s.contains("ملی") || n.startsWith("603799") -> melli
            s.contains("parsian") || s.contains("پارسیان") || n.startsWith("622106") || n.startsWith("627884") -> parsian
            s.contains("saman") || s.contains("سامان") || n.startsWith("621986") -> saman
            s.contains("pasargad") || s.contains("پاسارگاد") || n.startsWith("502229") || n.startsWith("639347") -> pasargad
            s.contains("saderat") || s.contains("صادرات") || n.startsWith("603769") -> saderat
            s.contains("tejarat") || s.contains("تجارت") || n.startsWith("627353") || n.startsWith("585983") -> tejarat
            s.contains("keshavarzi") || s.contains("کشاورزی") || n.startsWith("603770") || n.startsWith("639217") -> keshavarzi
            s.contains("refah") || s.contains("رفاه") || n.startsWith("589463") -> refah
            s.contains("resalat") || s.contains("رسالت") || n.startsWith("504172") -> resalat
            s.contains("ayandeh") || s.contains("آینده") || n.startsWith("636214") -> ayandeh
            s.contains("sepah") || s.contains("سپه") || s.contains("ansar") || s.contains("انصار")
                || n.startsWith("589210") || n.startsWith("627381") -> sepah
            else -> generic
        }
    }
}
