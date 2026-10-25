package ir.virapay.app

import android.content.Context

/**
 * Unlock state. Kept in memory and also persisted as a timestamp so that a
 * process restart within [GRACE_MS] of the last unlock / activity does not
 * ask for the PIN again. Outside that window the PIN is required as before.
 */
object Session {
    private const val PREFS = "ViraPayPrefs"
    private const val KEY_LAST_UNLOCK = "last_unlock_at"
    const val GRACE_MS = 5 * 60 * 1000L

    @Volatile var unlocked = false
    @Volatile var failedAttempts = 0
    @Volatile var lockedUntil = 0L

    /** True when unlocked in this process, or unlocked/active less than 5 minutes ago. */
    fun isUnlocked(ctx: Context): Boolean {
        if (unlocked) return true
        val last = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_UNLOCK, 0L)
        val age = System.currentTimeMillis() - last
        if (last > 0L && age in 0..GRACE_MS) {
            unlocked = true
            return true
        }
        return false
    }

    /** Call after a successful PIN entry (or after setting a new PIN). */
    fun markUnlocked(ctx: Context) {
        unlocked = true
        failedAttempts = 0
        touch(ctx)
    }

    /** Refreshes the persisted activity timestamp while unlocked. */
    fun touch(ctx: Context) {
        if (!unlocked) return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_UNLOCK, System.currentTimeMillis())
            .apply()
    }
}
