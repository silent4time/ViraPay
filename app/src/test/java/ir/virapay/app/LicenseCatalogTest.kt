package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseCatalogTest {
    @Test
    fun plansAreMonthlyAndSorted() {
        val months = LicenseCatalog.PLANS.map { it.months }
        assertEquals(listOf(1, 3, 6, 12), months)
        assertEquals(months.sorted(), months)
        assertTrue(LicenseCatalog.PLANS.all { it.rial > 0 && it.rial % 10 == 0L })
    }
}
