package ir.virapay.app

/**
 * مدت و قیمت لایسنس. قیمت به ریال است و فقط همین‌جا (و همان اعداد در license-server) عوض می‌شود.
 * هر ماه سی روز است و از زمان رسیدن پیامک واریز حساب می‌شود، نه از ساعت گوشی خریدار.
 */
object LicenseCatalog {
    data class Plan(val months: Int, val rial: Long) {
        val toman: Long get() = rial / 10
    }

    val PLANS: List<Plan> = listOf(
        Plan(1, 5_000_000L),
        Plan(3, 12_000_000L),
        Plan(6, 20_000_000L),
        Plan(12, 35_000_000L),
    ).sortedBy { it.months }

    fun byMonths(months: Int): Plan? = PLANS.firstOrNull { it.months == months }
}
