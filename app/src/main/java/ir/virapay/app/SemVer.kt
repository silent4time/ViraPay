package ir.virapay.app

/** Minimal SemVer helpers (pure Kotlin, unit-tested). Mirrors version_compare() usage in Carunit Updater.php. */
object SemVer {
    /** "v1.9.7" -> "1.9.7" (trims spaces and a leading v/V). */
    fun normalize(tag: String): String = tag.trim().removePrefix("v").removePrefix("V").trim()

    /** Returns <0, 0, >0. Missing parts count as 0; a pre-release (-beta) is lower than the plain release. */
    fun compare(a: String, b: String): Int {
        val (ca, pa) = split(normalize(a))
        val (cb, pb) = split(normalize(b))
        val n = maxOf(ca.size, cb.size)
        for (i in 0 until n) {
            val x = ca.getOrElse(i) { 0 }
            val y = cb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return when {
            pa == pb -> 0
            pa.isEmpty() -> 1
            pb.isEmpty() -> -1
            else -> pa.compareTo(pb)
        }
    }

    fun isNewer(remote: String, current: String): Boolean =
        isValid(remote) && compare(remote, current) > 0

    fun isValid(v: String): Boolean = Regex("^\\d+(\\.\\d+)*(-[0-9A-Za-z.-]+)?$").matches(normalize(v))

    private fun split(v: String): Pair<List<Int>, String> {
        val core = v.substringBefore('-').substringBefore('+')
        val pre = if (v.contains('-')) v.substringAfter('-').substringBefore('+') else ""
        return core.split('.').map { it.toIntOrNull() ?: 0 } to pre
    }
}
