package ir.virapay.app

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Solar Hijri dates for display. Same Borkowski breaks as jalali.py. Asia/Tehran. */
object Jalali {
    private const val FA_DIGITS = "۰۱۲۳۴۵۶۷۸۹"
    val TEHRAN: TimeZone = TimeZone.getTimeZone("Asia/Tehran")
    private val breaks = intArrayOf(
        -61, 9, 38, 199, 426, 686, 756, 818, 1111, 1181, 1210,
        1635, 2060, 2097, 2192, 2262, 2324, 2394, 2456, 3178
    )

    data class Parts(
        val year: Int, val month: Int, val day: Int,
        val hour: Int, val minute: Int, val second: Int
    )

    fun toJalali(gy: Int, gm: Int, gd: Int): IntArray {
        val jdn = g2d(gy.toLong(), gm.toLong(), gd.toLong())
        var jy = (d2g(jdn)[0] - 621).toInt()
        val cycle = jalCal(jy)
        val since = yearsSinceLeap(cycle.jump, cycle.n)
        var k = jdn - g2d(cycle.gy.toLong(), 3, cycle.march.toLong())
        if (k >= 0) {
            if (k <= 185) return intArrayOf(jy, (div(k, 31) + 1).toInt(), (mod(k, 31) + 1).toInt())
            k -= 186
        } else {
            jy -= 1
            k += 179
            if (since == 1) k += 1
        }
        return intArrayOf(jy, (div(k, 30) + 7).toInt(), (mod(k, 30) + 1).toInt())
    }

    fun isLeap(jy: Int): Boolean {
        val cycle = jalCal(jy)
        return yearsSinceLeap(cycle.jump, cycle.n) == 0
    }

    fun parts(epochMillis: Long, zone: TimeZone = TEHRAN): Parts {
        val calendar = Calendar.getInstance(zone)
        calendar.timeInMillis = epochMillis
        val j = toJalali(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH))
        return Parts(
            j[0], j[1], j[2],
            calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND)
        )
    }

    fun format(
        epochMillis: Long,
        withSeconds: Boolean = false,
        persianDigits: Boolean = true,
        zone: TimeZone = TEHRAN
    ): String {
        val p = parts(epochMillis, zone)
        val text = if (withSeconds) {
            String.format(Locale.US, "%04d/%02d/%02d %02d:%02d:%02d", p.year, p.month, p.day, p.hour, p.minute, p.second)
        } else {
            String.format(Locale.US, "%04d/%02d/%02d %02d:%02d", p.year, p.month, p.day, p.hour, p.minute)
        }
        return if (persianDigits) persianDigits(text) else text
    }

    fun formatDate(gy: Int, gm: Int, gd: Int, persianDigits: Boolean = true): String {
        val j = toJalali(gy, gm, gd)
        val text = String.format(Locale.US, "%04d/%02d/%02d", j[0], j[1], j[2])
        return if (persianDigits) persianDigits(text) else text
    }

    fun persianDigits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(if (ch in '0'..'9') FA_DIGITS[ch - '0'] else ch)
        }
        return sb.toString()
    }

    private data class Cycle(val gy: Int, val march: Int, val jump: Int, val n: Int)

    private fun div(a: Long, b: Long): Long = a / b

    private fun mod(a: Long, b: Long): Long = a - div(a, b) * b

    private fun g2d(gy: Long, gm: Long, gd: Long): Long {
        var d = div((gy + div(gm - 8, 6) + 100100) * 1461, 4) + div(153 * mod(gm + 9, 12) + 2, 5) + gd - 34840408
        d = d - div(div(gy + 100100 + div(gm - 8, 6), 100) * 3, 4) + 752
        return d
    }

    private fun d2g(jdn: Long): LongArray {
        var j = 4 * jdn + 139361631
        j += div(div(4 * jdn + 183187720, 146097) * 3, 4) * 4 - 3908
        val i = div(mod(j, 1461), 4) * 5 + 308
        val gd = div(mod(i, 153), 5) + 1
        val gm = mod(div(i, 153), 12) + 1
        val gy = div(j, 1461) - 100100 + div(8 - gm, 6)
        return longArrayOf(gy, gm, gd)
    }

    private fun jalCal(jy: Int): Cycle {
        val gy = jy + 621
        var leapJ = -14
        var jp = breaks[0]
        var jump = 0
        for (jm in breaks.copyOfRange(1, breaks.size)) {
            jump = jm - jp
            if (jy < jm) break
            leapJ += div(jump.toLong(), 33).toInt() * 8 + div(mod(jump.toLong(), 33), 4).toInt()
            jp = jm
        }
        val n = jy - jp
        leapJ += div(n.toLong(), 33).toInt() * 8 + div(mod(n.toLong(), 33) + 3, 4).toInt()
        if (mod(jump.toLong(), 33) == 4L && jump - n == 4) leapJ += 1
        val leapG = div(gy.toLong(), 4) - div((div(gy.toLong(), 100) + 1) * 3, 4) - 150
        val march = (20 + leapJ - leapG).toInt()
        return Cycle(gy, march, jump, n)
    }

    private fun yearsSinceLeap(jump: Int, n: Int): Int {
        var adjusted = n
        if (jump - n < 6) adjusted = (n - jump) + div((jump + 4).toLong(), 33).toInt() * 33
        var leap = mod(mod((adjusted + 1).toLong(), 33) - 1, 4).toInt()
        if (leap == -1) leap = 4
        return leap
    }
}
