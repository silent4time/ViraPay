package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxStatusTest {
    private val now = 10_000_000_000L
    private fun tx(status: String = "", ok: Boolean = false, time: Long = now, smsId: String = "", bot: String = "shop") =
        Tx(time, bot, "", 500_000, ok, smsId = smsId, status = status)

    @Test
    fun legacyRowsKeepTheirMeaning() {
        assertEquals(TxStatus.LEGACY_OK, TxStatus.effective(tx(ok = true), now))
        assertEquals(TxStatus.FAILED, TxStatus.effective(tx(ok = false, time = now - 5 * 3_600_000L), now))
        assertTrue(TxStatus.isSuccess(tx(ok = true), now))
        assertTrue(TxStatus.isFailure(tx(ok = false), now))
    }

    @Test
    fun onlyConfirmedAndLegacyCountAsSuccess() {
        for (st in listOf(TxStatus.NO_MATCH, TxStatus.REVIEW, TxStatus.SENT, TxStatus.FAILED, TxStatus.EXPIRED)) {
            assertFalse(st, TxStatus.isSuccess(tx(st), now))
        }
        assertTrue(TxStatus.isSuccess(tx(TxStatus.CONFIRMED, ok = true), now))
    }

    @Test
    fun noMatchReviewAndSentAreNeitherSuccessNorFailure() {
        for (st in listOf(TxStatus.NO_MATCH, TxStatus.REVIEW, TxStatus.SENT)) {
            assertFalse(TxStatus.isFailure(tx(st), now))
        }
    }

    @Test
    fun failedRowExpiresAfterThirtyMinutes() {
        val fresh = tx(TxStatus.FAILED, time = now - 29 * 60_000L)
        val old = tx(TxStatus.FAILED, time = now - 31 * 60_000L)
        assertEquals(TxStatus.FAILED, TxStatus.effective(fresh, now))
        assertEquals(TxStatus.EXPIRED, TxStatus.effective(old, now))
        assertTrue(TxStatus.isFailure(old, now))
        // a delivered row never expires
        assertEquals(TxStatus.NO_MATCH, TxStatus.effective(tx(TxStatus.NO_MATCH, time = now - 99 * 60_000L), now))
    }

    @Test
    fun mergeUpdatesTheRowOfTheSameSms() {
        val first = tx(TxStatus.FAILED, smsId = "41")
        val other = tx(TxStatus.SENT, smsId = "42")
        val update = Tx(now + 5, "shop", "6037990000003333", 500_000, true, smsId = "41", status = TxStatus.CONFIRMED, detail = "ok")
        val merged = Stats.merge(listOf(first, other), update)
        assertEquals(2, merged.size)
        assertEquals(TxStatus.CONFIRMED, merged[0].status)
        assertTrue(merged[0].ok)
        assertEquals("6037990000003333", merged[0].card)
        assertEquals(first.time, merged[0].time)     // the row keeps the time it first appeared
        assertEquals("ok", merged[0].detail)
        assertEquals(other, merged[1])
    }

    @Test
    fun mergeAppendsWhenSmsIsNewOrHasNoId() {
        val a = tx(TxStatus.FAILED, smsId = "41")
        assertEquals(2, Stats.merge(listOf(a), tx(TxStatus.FAILED, smsId = "99")).size)
        assertEquals(2, Stats.merge(listOf(a), tx(TxStatus.CONFIRMED, smsId = "")).size)
        // the same SMS id under another shop is another row
        assertEquals(2, Stats.merge(listOf(a), tx(TxStatus.FAILED, smsId = "41", bot = "other")).size)
    }

    @Test
    fun mergeKeepsKnownCardWhenUpdateHasNone() {
        val a = Tx(now, "shop", "6037990000001111", 500_000, false, smsId = "7", status = TxStatus.FAILED)
        val merged = Stats.merge(listOf(a), Tx(now + 1, "shop", "", 500_000, false, smsId = "7", status = TxStatus.EXPIRED))
        assertEquals("6037990000001111", merged[0].card)
        assertEquals(TxStatus.EXPIRED, merged[0].status)
    }
}
