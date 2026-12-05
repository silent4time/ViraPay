package ir.virapay.app

/**
 * Real outcome of one deposit SMS. Only CONFIRMED means the site confirmed an order.
 * Rows written by older builds have no status: ok=true is shown as LEGACY_OK (unverified), ok=false as FAILED.
 */
object TxStatus {
    const val CONFIRMED = "confirmed"   // the site confirmed the order
    const val NO_MATCH = "no_match"     // the site stored the deposit, no matching open order
    const val REVIEW = "review"         // the site raised manual review
    const val SENT = "sent"             // delivered, the site said nothing more
    const val FAILED = "failed"         // not delivered yet (retried while the SMS is fresh)
    const val EXPIRED = "expired"       // the SMS got older than 30 minutes before delivery
    const val LEGACY_OK = "legacy_ok"   // older build: counted as success, never verified by the site

    const val RETRY_WINDOW_MS = 30 * 60 * 1000L

    /** The status to show now: a FAILED row older than the 30-minute retry window is EXPIRED. */
    fun effective(tx: Tx, now: Long): String {
        if (tx.status.isEmpty()) return if (tx.ok) LEGACY_OK else FAILED
        if (tx.status == FAILED && now - tx.time > RETRY_WINDOW_MS) return EXPIRED
        return tx.status
    }

    fun isSuccess(tx: Tx, now: Long): Boolean = effective(tx, now).let { it == CONFIRMED || it == LEGACY_OK }

    fun isFailure(tx: Tx, now: Long): Boolean = effective(tx, now).let { it == FAILED || it == EXPIRED }

    fun isKnown(status: String): Boolean =
        status in setOf(CONFIRMED, NO_MATCH, REVIEW, SENT, FAILED, EXPIRED)
}
