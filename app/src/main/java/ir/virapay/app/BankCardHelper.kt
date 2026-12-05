package ir.virapay.app

/**
 * Iranian Shetab card BIN (first 6 digits) and SMS-sender names.
 *
 * Sources (cross-checked December 2026 / آذر ۱۴۰۵; a BIN is included only
 * when at least two of these lists agree):
 * - https://pishkhanak.com/tools/iran-banks-directory
 * - https://kart360.ir/blog/iranian-bank-card-prefixes/
 * - https://bank.khanesarmaye.com/blog/bank-sheba-codes/
 *
 * Merged issuers keep their old BINs but resolve to the successor bank:
 * Ansar, Qavamin, Hekmat, Mehr Eqtesad and Kosar → Sepah;
 * Noor → Melli. Ayandeh (636214) is still shown as آینده because current
 * lists still publish that BIN under that name.
 */
object BankCardHelper {
    data class BankInfo(val name: String, val color: Int)

    private data class Bank(
        val name: String,
        val color: Int,
        val bins: List<String>,
        val keywords: List<String>,
    )

    val GENERIC = BankInfo("عمومی", 0xFF37474F.toInt())

    private val BANKS: List<Bank> = listOf(
        Bank("ملت", 0xFFC62828.toInt(), listOf("610433", "991975"), listOf("mellat", "ملت")),
        Bank("ملی", 0xFF1565C0.toInt(), listOf("603799", "507677"), listOf("melli", "ملی", "noor", "نور")),
        Bank("پارسیان", 0xFF6D4C41.toInt(), listOf("622106", "627884", "639194"), listOf("parsian", "پارسیان")),
        Bank("سامان", 0xFF0277BD.toInt(), listOf("621986"), listOf("saman", "سامان")),
        Bank("پاسارگاد", 0xFF1B5E20.toInt(), listOf("502229", "639347"), listOf("pasargad", "پاسارگاد")),
        Bank("توسعه تعاون", 0xFF00838F.toInt(), listOf("502908"), listOf("توسعه تعاون", "tosee taavon", "toseetaavon")),
        Bank("توسعه صادرات", 0xFF546E7A.toInt(), listOf("627648", "207177"), listOf("توسعه صادرات", "tosee saderat")),
        Bank("صادرات", 0xFF0D47A1.toInt(), listOf("603769"), listOf("saderat", "صادرات")),
        Bank("تجارت", 0xFF283593.toInt(), listOf("627353", "585983"), listOf("tejarat", "تجارت")),
        Bank("کشاورزی", 0xFF2E7D32.toInt(), listOf("603770", "639217"), listOf("keshavarzi", "کشاورزی")),
        Bank("رفاه", 0xFF00695C.toInt(), listOf("589463"), listOf("refah", "رفاه")),
        Bank("رسالت", 0xFF00897B.toInt(), listOf("504172"), listOf("resalat", "رسالت")),
        Bank("آینده", 0xFFF9A825.toInt(), listOf("636214"), listOf("ayandeh", "آینده")),
        // Ansar / Qavamin / Hekmat / Mehr Eqtesad / Kosar were merged into Sepah.
        Bank(
            "سپه",
            0xFFB71C1C.toInt(),
            listOf("589210", "627381", "639599", "636949", "639370", "505801"),
            listOf(
                "sepah", "سپه",
                "ansar", "انصار",
                "qavamin", "قوامین",
                "hekmat", "حکمت",
                "مهر اقتصاد", "mehreqtesad", "mehr eghtesad",
                "kosar", "کوثر",
            ),
        ),
        Bank("مهر ایران", 0xFF43A047.toInt(), listOf("606373"), listOf("مهر ایران", "mehriran", "mehr iran")),
        Bank("اقتصاد نوین", 0xFFE65100.toInt(), listOf("627412"), listOf("اقتصاد نوین", "eghtesad novin", "eghtesadnovin")),
        Bank("مسکن", 0xFF01579B.toInt(), listOf("628023"), listOf("maskan", "مسکن")),
        Bank("پست بانک", 0xFF9E9D24.toInt(), listOf("627760"), listOf("postbank", "post bank", "پست بانک", "پست‌بانک")),
        Bank("صنعت و معدن", 0xFF5D4037.toInt(), listOf("627961"), listOf("صنعت و معدن", "sanatmadan", "sanat va madan")),
        Bank("شهر", 0xFF5E35B5.toInt(), listOf("502806", "504706"), listOf("shahr", "شهر")),
        Bank("دی", 0xFFAD1457.toInt(), listOf("502938"), listOf("daybank", "بانک دی")),
        Bank("سینا", 0xFF1A237E.toInt(), listOf("639346"), listOf("sina", "سینا")),
        Bank("سرمایه", 0xFF4A148C.toInt(), listOf("639607"), listOf("sarmayeh", "سرمایه")),
        Bank("گردشگری", 0xFF006064.toInt(), listOf("505416", "505426"), listOf("gardeshgari", "گردشگری")),
        Bank("ایران زمین", 0xFFBF360C.toInt(), listOf("505785"), listOf("ایران زمین", "iranzamin", "iran zamin")),
        Bank("کارآفرین", 0xFF33691E.toInt(), listOf("627488", "502910"), listOf("karafarin", "کارآفرین", "كارآفرين")),
        Bank("خاورمیانه", 0xFF004D40.toInt(), listOf("585947"), listOf("خاورمیانه", "khavarmianeh", "middle east")),
        Bank("ملل", 0xFF8E24AA.toInt(), listOf("606256"), listOf("melal", "ملل")),
        Bank("توسعه", 0xFF455A64.toInt(), listOf("628157"), listOf("موسسه توسعه", "اعتباری توسعه", "tosee credit")),
    )

    fun detect(sender: String, number: String, override: String = ""): BankInfo {
        val auto = detectAuto(sender, number)
        val trimmed = override.trim()
        if (trimmed.isEmpty()) return auto
        val named = findNamed(trimmed)
        return if (named != null) BankInfo(named.name, named.color) else BankInfo(trimmed, auto.color)
    }

    private fun findNamed(label: String): Bank? {
        val lower = label.lowercase()
        return BANKS.firstOrNull { bank ->
            bank.name == label || bank.keywords.any { it.lowercase() == lower || it == label }
        }
    }

    private fun detectAuto(sender: String, number: String): BankInfo {
        val s = sender.lowercase()
        val n = number.filter { it.isDigit() }
        // More specific Mehr Eqtesad must win over a later «مهر ایران» keyword.
        for (bank in BANKS) {
            if (bank.keywords.any { it.lowercase() in s } || bank.bins.any { n.startsWith(it) }) {
                return BankInfo(bank.name, bank.color)
            }
        }
        return GENERIC
    }
}
