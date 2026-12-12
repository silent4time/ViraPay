package ir.virapay.app

/**
 * When the gateway may start by itself (after an update, a reboot, a bank SMS or when the app is opened).
 * Pure Kotlin so every combination is unit-tested.
 */
object AutoStartPolicy {
    const val PREFS = "ViraPayPrefs"
    /** The user turned the gateway on and has not turned it off. */
    const val KEY_DESIRED = "gateway_desired_running"
    /** The gateway was running when the app was updated and has not come back yet. */
    const val KEY_PENDING = "pending_auto_start"

    /**
     * @param desiredRunning the user left the gateway switched on
     * @param pendingAfterUpdate it was running at the update and has not been restarted yet
     * @param isRunning the service is already up (then there is nothing to do)
     * @param hasLicense the license allows running (a free install counts: it runs with the free limits)
     * @param hasSmsPermission SMS read and receive permissions are granted
     * @param hasReadyShop at least one shop has a webhook, a token and a card
     */
    fun shouldStart(
        desiredRunning: Boolean,
        pendingAfterUpdate: Boolean,
        isRunning: Boolean,
        hasLicense: Boolean,
        hasSmsPermission: Boolean,
        hasReadyShop: Boolean
    ): Boolean {
        if (isRunning) return false
        // An explicit stop wins: stopGateway() clears both flags, so nothing is left to restart.
        if (!desiredRunning && !pendingAfterUpdate) return false
        return hasLicense && hasSmsPermission && hasReadyShop
    }
}
