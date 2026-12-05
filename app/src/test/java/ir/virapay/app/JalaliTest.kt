package ir.virapay.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class JalaliTest {

    @Test
    fun knownCivilDatesIncludingNowruzAndLeapEsfand() {
        val cases = arrayOf(
            intArrayOf(2026, 12, 5, 1405, 9, 14),   // the requested display example
            intArrayOf(2026, 3, 21, 1405, 1, 1),    // Nowruz 1405
            intArrayOf(2026, 3, 20, 1404, 12, 29),  // day before Nowruz; 1404 is common
            intArrayOf(2025, 3, 21, 1404, 1, 1),
            intArrayOf(2025, 3, 20, 1403, 12, 30),  // 1403 is leap — last day of Esfand
            intArrayOf(2024, 3, 20, 1403, 1, 1),    // Nowruz 1403 (20 March)
            intArrayOf(2024, 3, 19, 1402, 12, 29),
            intArrayOf(2023, 3, 21, 1402, 1, 1),
            intArrayOf(2020, 3, 20, 1399, 1, 1),
            intArrayOf(2020, 3, 19, 1398, 12, 29),
            intArrayOf(2020, 2, 29, 1398, 12, 10),  // Gregorian leap day
            intArrayOf(2016, 4, 11, 1395, 1, 23),   // jalaali-js vector
            intArrayOf(1970, 1, 1, 1348, 10, 11),   // Unix epoch date
            intArrayOf(1979, 3, 21, 1358, 1, 1),
            intArrayOf(1996, 3, 20, 1375, 1, 1),
            intArrayOf(2000, 3, 20, 1379, 1, 1),
            intArrayOf(2026, 9, 22, 1405, 6, 31),   // last day of Shahrivar
            intArrayOf(2026, 9, 23, 1405, 7, 1),    // first day of Mehr
            intArrayOf(2026, 1, 1, 1404, 10, 11),
            intArrayOf(2025, 12, 31, 1404, 10, 10)
        )
        for (c in cases) {
            assertArrayEquals(
                "${c[0]}-${c[1]}-${c[2]}",
                intArrayOf(c[3], c[4], c[5]),
                Jalali.toJalali(c[0], c[1], c[2])
            )
        }
    }

    @Test
    fun leapYearsAroundRecentNowruz() {
        val leaps = setOf(1391, 1395, 1399, 1403, 1408)
        for (y in 1390..1408) {
            assertEquals(y.toString(), y in leaps, Jalali.isLeap(y))
        }
        assertFalse(Jalali.isLeap(1402))
        assertTrue(Jalali.isLeap(1403))
        assertFalse(Jalali.isLeap(1404))
        assertFalse(Jalali.isLeap(1405))
    }

    @Test
    fun displayUsesPersianDigitsAndTehranTime() {
        // 5 Dec 2026 16:03:00 in Asia/Tehran = 12:33:00 UTC
        val tehran = TimeZone.getTimeZone("Asia/Tehran")
        val c = Calendar.getInstance(tehran)
        c.clear()
        c.set(2026, Calendar.DECEMBER, 5, 16, 3, 0)
        c.set(Calendar.MILLISECOND, 0)
        assertEquals("۱۴۰۵/۰۹/۱۴ ۱۶:۰۳", Jalali.format(c.timeInMillis))
        assertEquals("۱۴۰۵/۰۹/۱۴ ۱۶:۰۳:۰۰", Jalali.format(c.timeInMillis, withSeconds = true))
        assertEquals("1405/09/14 16:03", Jalali.format(c.timeInMillis, persianDigits = false))
        assertEquals("۱۴۰۵/۰۹/۱۴", Jalali.formatDate(2026, 12, 5))
    }

    @Test
    fun tehranNowruzBoundaryUsesAsiaTehranNotUtc() {
        val tehran = TimeZone.getTimeZone("Asia/Tehran")
        val c = Calendar.getInstance(tehran)
        // 20 March 2026 23:59:00 Tehran is still 1404/12/29; 21 March 00:00 is Nowruz 1405.
        c.clear(); c.set(2026, Calendar.MARCH, 20, 23, 59, 0); c.set(Calendar.MILLISECOND, 0)
        assertEquals("۱۴۰۴/۱۲/۲۹ ۲۳:۵۹", Jalali.format(c.timeInMillis))
        c.clear(); c.set(2026, Calendar.MARCH, 21, 0, 0, 0); c.set(Calendar.MILLISECOND, 0)
        assertEquals("۱۴۰۵/۰۱/۰۱ ۰۰:۰۰", Jalali.format(c.timeInMillis))
        // The same Nowruz instant is still 20 March 20:30 UTC — must not stay on 1404.
        assertEquals("۱۴۰۵/۰۱/۰۱ ۰۰:۰۰", Jalali.format(c.timeInMillis, zone = tehran))
        val utc = TimeZone.getTimeZone("UTC")
        val u = Calendar.getInstance(utc)
        u.clear(); u.set(2026, Calendar.MARCH, 20, 20, 30, 0); u.set(Calendar.MILLISECOND, 0)
        assertEquals("۱۴۰۵/۰۱/۰۱ ۰۰:۰۰", Jalali.format(u.timeInMillis))
        u.clear(); u.set(2026, Calendar.MARCH, 20, 20, 29, 0); u.set(Calendar.MILLISECOND, 0)
        assertEquals("۱۴۰۴/۱۲/۲۹ ۲۳:۵۹", Jalali.format(u.timeInMillis))
    }
}
