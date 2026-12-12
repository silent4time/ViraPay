package ir.virapay.app

/**
 * Wall clock the user can roll backward. Elapsed time since boot cannot.
 * The value returned never goes backwards, so putting the phone's clock back
 * does not add days to a license. A reboot rebases the anchor but still
 * refuses to step before the last trusted instant.
 */
object TrustedTime {
    data class Stamp(val anchorWall: Long, val anchorElapsed: Long, val last: Long)

    fun advance(prev: Stamp?, wall: Long, elapsed: Long): Stamp {
        if (prev == null || prev.last <= 0L) return Stamp(wall, elapsed, wall)
        val rebooted = elapsed < prev.anchorElapsed
        val mono = if (rebooted) prev.last else prev.anchorWall + (elapsed - prev.anchorElapsed)
        val trusted = maxOf(prev.last, mono, if (wall > prev.last) wall else prev.last)
        val rebase = rebooted || wall > mono
        return if (rebase) Stamp(trusted, elapsed, trusted) else prev.copy(last = trusted)
    }
}
