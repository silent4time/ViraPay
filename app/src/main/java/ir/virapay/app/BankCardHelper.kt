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
    /** Ansar, Ghavamin, Hekmat, Mehr Eghtesad and Kosar were merged into Sepah. */
    private val sepah = BankInfo("سپه", 0xFFB71C1C.toInt())
    private val ayandeh = BankInfo("آینده", 0xFFF9A825.toInt())
    private val resalat = BankInfo("رسالت", 0xFF00897B.toInt())
    private val taavon = BankInfo("توسعه تعاون", 0xFF006064.toInt())
    private val toseeSaderat = BankInfo("توسعه صادرات", 0xFF004D40.toInt())
    private val mehrIran = BankInfo("مهر ایران", 0xFF2E7D32.toInt())
    private val eghtesad = BankInfo("اقتصاد نوین", 0xFF6A1B9A.toInt())
    private val maskan = BankInfo("مسکن", 0xFFE65100.toInt())
    private val post = BankInfo("پست بانک", 0xFF1565C0.toInt())
    private val sanat = BankInfo("صنعت و معدن", 0xFF455A64.toInt())
    private val shahr = BankInfo("شهر", 0xFFD32F2F.toInt())
    private val day = BankInfo("دی", 0xFF00838F.toInt())
    private val sina = BankInfo("سینا", 0xFF5D4037.toInt())
    private val sarmayeh = BankInfo("سرمایه", 0xFF37474F.toInt())
    private val gardeshgari = BankInfo("گردشگری", 0xFFAD1457.toInt())
    private val iranZamin = BankInfo("ایران زمین", 0xFF6D4C41.toInt())
    private val karafarin = BankInfo("کارآفرین", 0xFF283593.toInt())
    private val khavar = BankInfo("خاورمیانه", 0xFF827717.toInt())
    private val melal = BankInfo("ملل", 0xFF00695C.toInt())
    private val toseeCredit = BankInfo("توسعه", 0xFF4E342E.toInt())
    private val generic = BankInfo("عمومی", 0xFF37474F.toInt())

    private data class Row(val info: BankInfo, val names: List<String>, val bins: List<String>)

    /** Same order as deposit_route._BANKS so the picture and the advisory code agree. */
    private val rows = listOf(
        Row(mellat, listOf("mellat", "ملت"), listOf("610433", "991975")),
        Row(melli, listOf("melli", "ملی", "noor", "نور"), listOf("603799", "507677")),
        Row(parsian, listOf("parsian", "پارسیان"), listOf("622106", "627884", "639194")),
        Row(saman, listOf("saman", "سامان"), listOf("621986")),
        Row(pasargad, listOf("pasargad", "پاسارگاد"), listOf("502229", "639347")),
        Row(taavon, listOf("توسعه تعاون", "tosee taavon", "toseetaavon"), listOf("502908")),
        Row(toseeSaderat, listOf("توسعه صادرات", "tosee saderat"), listOf("627648", "207177")),
        Row(saderat, listOf("saderat", "صادرات"), listOf("603769")),
        Row(tejarat, listOf("tejarat", "تجارت"), listOf("627353", "585983")),
        Row(keshavarzi, listOf("keshavarzi", "کشاورزی"), listOf("603770", "639217")),
        Row(refah, listOf("refah", "رفاه"), listOf("589463")),
        Row(resalat, listOf("resalat", "رسالت"), listOf("504172")),
        Row(ayandeh, listOf("ayandeh", "آینده"), listOf("636214")),
        Row(sepah, listOf(
            "sepah", "سپه", "ansar", "انصار", "qavamin", "قوامین", "hekmat", "حکمت",
            "مهر اقتصاد", "mehreqtesad", "mehr eghtesad", "kosar", "کوثر"
        ), listOf("589210", "627381", "639599", "636949", "639370", "505801")),
        Row(mehrIran, listOf("مهر ایران", "mehriran", "mehr iran"), listOf("606373")),
        Row(eghtesad, listOf("اقتصاد نوین", "eghtesad novin", "eghtesadnovin"), listOf("627412")),
        Row(maskan, listOf("maskan", "مسکن"), listOf("628023")),
        Row(post, listOf("postbank", "post bank", "پست بانک", "پست\u200cبانک"), listOf("627760")),
        Row(sanat, listOf("صنعت و معدن", "sanatmadan", "sanat va madan"), listOf("627961")),
        Row(shahr, listOf("shahr", "شهر"), listOf("502806", "504706")),
        Row(day, listOf("daybank", "بانک دی"), listOf("502938")),
        Row(sina, listOf("sina", "سینا"), listOf("639346")),
        Row(sarmayeh, listOf("sarmayeh", "سرمایه"), listOf("639607")),
        Row(gardeshgari, listOf("gardeshgari", "گردشگری"), listOf("505416", "505426")),
        Row(iranZamin, listOf("ایران زمین", "iranzamin", "iran zamin"), listOf("505785")),
        Row(karafarin, listOf("karafarin", "کارآفرین", "كارآفرين"), listOf("627488", "502910")),
        Row(khavar, listOf("خاورمیانه", "khavarmianeh", "middle east"), listOf("585947")),
        Row(melal, listOf("melal", "ملل"), listOf("606256")),
        Row(toseeCredit, listOf("موسسه توسعه", "اعتباری توسعه", "tosee credit"), listOf("628157")),
    )

    fun names(): List<String> = rows.map { it.info.name }

    /** Bank of a card: the manual choice if set, otherwise detected from the SMS sender and the card number. */
    fun forCard(card: Card): BankInfo =
        detect(if (card.bankOverride.isNotBlank()) card.bankOverride else card.sender, card.number)

    fun detect(sender: String, number: String): BankInfo {
        val s = sender.lowercase()
        val n = number.filter { it.isDigit() }
        for (row in rows) {
            if (row.names.any { it in s } || row.bins.any { n.startsWith(it) }) return row.info
        }
        return generic
    }
}
