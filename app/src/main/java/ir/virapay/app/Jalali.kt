package ir.virapay.app

import java.util.Calendar
import java.util.TimeZone

/**
 * Solar Hijri (جلالی) calendar for every date the app shows the user.
 *
 * Algorithm: Kazimierz M. Borkowski, "The Persian calendar for 3000 years" (1996),
 * the same one used by jalaali-js. Exact for Jalali years -61…3177.
 *
 * Display times use Asia/Tehran. Stored timestamps, wire formats and SMS parsing
 * are left as Unix / Gregorian values.
 */
object Jalali {
    val TEHRAN: TimeZone = TimeZone.getTimeZone("Asia/Tehran")

    private val breaks = intArrayOf(
        -61, 9, 38, 199, 426, 686, 756, 818, 1111, 1181, 1210,
        1635, 2060, 2097, 2192, 2262, 2324, 2394, 2456, 3178
    )
    private const val FA_DIGITS = "۰۱۲۳۴۵۶۷۸۹"

    data class Parts(
        val year: Int, val month: Int, val day: Int,
        val hour: Int, val minute: Int, val second: Int
    )

    /** Gregorian civil date → Jalali civil date. */
    fun toJalali(gy: Int, gm: Int, gd: Int): IntArray {
        val jdn = g2d(gy.toLong(), gm.toLong(), gd.toLong())
        val gy2 = d2g(jdn)[0]
        var jy = (gy2 - 621).toInt()
        val cal = jalCal(jy)
        val sinceLeap = yearsSinceLeap(cal.jump, cal.n)
        var k = jdn - g2d(cal.gy.toLong(), 3, cal.march.toLong())
        if (k >= 0) {
            if (k <= 185) {
                return intArrayOf(jy, 1 + div(k, 31).toInt(), (mod(k, 31) + 1).toInt())
            }
            k -= 186
        } else {
            jy -= 1
            k += 179
            if (sinceLeap == 1) k += 1
        }
        return intArrayOf(jy, 7 + div(k, 30).toInt(), (mod(k, 30) + 1).toInt())
    }

    /** True when Jalali year [jy] has 30 days in Esfand. */
    fun isLeap(jy: Int): Boolean {
        val cal = jalCal(jy)
        return yearsSinceLeap(cal.jump, cal.n) == 0
    }

    fun parts(epochMillis: Long, zone: TimeZone = TEHRAN): Parts {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = epochMillis
        val j = toJalali(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        return Parts(
            j[0], j[1], j[2],
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)
        )
    }

    /**
     * User-visible stamp, e.g. `۱۴۰۵/۰۹/۱۴ ۱۶:۰۳` or with seconds `۱۴۰۵/۰۹/۱۴ ۱۶:۰۳:۱۲`.
     */
    fun format(epochMillis: Long, withSeconds: Boolean = false, persianDigits: Boolean = true, zone: TimeZone = TEHRAN): String {
        val p = parts(epochMillis, zone)
        val raw = if (withSeconds) {
            String.format("%04d/%02d/%02d %02d:%02d:%02d", p.year, p.month, p.day, p.hour, p.minute, p.second)
        } else {
            String.format("%04d/%02d/%02d %02d:%02d", p.year, p.month, p.day, p.hour, p.minute)
        }
        return if (persianDigits) persianDigits(raw) else raw
    }

    fun formatDate(gy: Int, gm: Int, gd: Int, persianDigits: Boolean = true): String {
        val j = toJalali(gy, gm, gd)
        val raw = String.format("%04d/%02d/%02d", j[0], j[1], j[2])
        return if (persianDigits) persianDigits(raw) else raw
    }

    fun persianDigits(text: String): String = buildString(text.length) {
        for (ch in text) {
            append(if (ch in '0'..'9') FA_DIGITS[ch - '0'] else ch)
        }
    }

    // --- Borkowski internals (integer, truncation toward zero) ---

    private data class Cycle(val gy: Int, val march: Int, val jump: Int, val n: Int)

    private fun div(a: Long, b: Long): Long = a / b

    private fun mod(a: Long, b: Long): Long = a - div(a, b) * b

    private fun g2d(gy: Long, gm: Long, gd: Long): Long {
        var d = div((gy + div(gm - 8, 6) + 100100) * 1461, 4) +
            div(153 * mod(gm + 9, 12) + 2, 5) + gd - 34840408
        d = d - div(div(gy + 100100 + div(gm - 8, 6), 100) * 3, 4) + 752
        return d
    }

    private fun d2g(jdn: Long): LongArray {
        var j = 4 * jdn + 139361631
        j = j + div(div(4 * jdn + 183187720, 146097) * 3, 4) * 4 - 3908
        val i = div(mod(j, 1461), 4) * 5 + 308
        val gd = div(mod(i, 153), 5) + 1
        val gm = mod(div(i, 153), 12) + 1
        val gy = div(j, 1461) - 100100 + div(8 - gm, 6)
        return longArrayOf(gy, gm, gd)
    }

    private fun jalCal(jy: Int): Cycle {
        val gy = jy + 621
        var leapJ = -14L
        var jp = breaks[0]
        var jump = 0
        for (i in 1 until breaks.size) {
            val jm = breaks[i]
            jump = jm - jp
            if (jy < jm) break
            leapJ = leapJ + div(jump.toLong(), 33) * 8 + div(mod(jump.toLong(), 33), 4)
            jp = jm
        }
        val n = jy - jp
        leapJ = leapJ + div(n.toLong(), 33) * 8 + div(mod(n.toLong(), 33) + 3, 4)
        if (mod(jump.toLong(), 33) == 4L && jump - n == 4) leapJ += 1
        val leapG = div(gy.toLong(), 4) - div((div(gy.toLong(), 100) + 1) * 3, 4) - 150
        val march = (20 + leapJ - leapG).toInt()
        return Cycle(gy, march, jump, n)
    }

    private fun yearsSinceLeap(jump: Int, n: Int): Int {
        var adjusted = n
        if (jump - n < 6) {
            adjusted = n - jump + div((jump + 4).toLong(), 33).toInt() * 33
        }
        var leap = mod(mod((adjusted + 1).toLong(), 33) - 1, 4).toInt()
        if (leap == -1) leap = 4
        return leap
    }
}
