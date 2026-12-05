package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsOwnershipTest {
    @Test
    fun vitrinShopNameBelongsToItsShop() {
        assertTrue(Stats.belongsTo("سایت من", "", "", "سایت من"))
        assertTrue(Stats.belongsTo("ویترین «سایت من»", "", "", "سایت من"))   // older pipeline rows stored the label
        assertFalse(Stats.belongsTo("سایت دیگر", "", "", "سایت من"))
        assertFalse(Stats.belongsTo("", "", "", "سایت من"))
    }

    @Test
    fun usernameRulesAreUnchanged() {
        assertTrue(Stats.belongsTo("shopbot", "@ShopBot"))
        assertTrue(Stats.belongsTo("«فروشگاه» (@shopbot / بله @balebot)", "shopbot", "balebot"))
        assertFalse(Stats.belongsTo("shopbot2", "shopbot"))
    }

    private val card = Card("1", "6037990000001111", "h", "", "mehr", "b", "2001")

    @Test
    fun cardMatchesByNumberLastFourOrAccount() {
        assertTrue(Stats.cardMatches("6037990000001111", card))
        assertTrue(Stats.cardMatches("1111", card))
        assertTrue(Stats.cardMatches("2001", card))
        assertFalse(Stats.cardMatches("3333", card))
        assertFalse(Stats.cardMatches("", card))
        assertFalse(Stats.cardMatches("111", card))
    }

    @Test
    fun cardIdentifiersAndConflicts() {
        assertEquals(listOf("1111", "2001"), CardDigits.identifiers("6037990000001111", "2001"))
        assertEquals(listOf("1111"), CardDigits.identifiers("6037990000001111", ""))
        assertEquals(listOf("1111"), CardDigits.identifiers("6037990000001111", "1111"))
        val other = Card("2", "6037990000003333", "h", "", "Mehr", "b", "")
        assertTrue(CardDigits.conflicts(listOf(card), "b", "mehr", "2001"))        // same shop and sender
        assertTrue(CardDigits.conflicts(listOf(other), "b", "MEHR", "3333"))       // equals the other card's own last 4
        assertFalse(CardDigits.conflicts(listOf(card), "b", "saman", "2001"))      // other bank
        assertFalse(CardDigits.conflicts(listOf(card), "x", "mehr", "2001"))       // other shop
    }

    @Test
    fun cardDefaultsKeepOldCallsWorking() {
        val old = Card("id", "1111222233334444", "h", "", "s", "b")
        assertEquals("", old.accountLast4)
    }

    @Test
    fun dottedAccountIsStoredAsEnteredAndLastFourIsDerived() {
        val card = Card("1", "6063731313090012", "h", "", "mehr", "b", "4047.123.456789.1")
        assertEquals("4047.123.456789.1", card.accountNumber)
        assertEquals("40471234567891", CardDigits.accountDigits(card.accountNumber))
        assertEquals("7891", card.accountLast4)
        assertEquals(listOf("0012", "7891"), CardDigits.identifiers(card.number, card.accountNumber))
        assertTrue(Stats.cardMatches("7891", card))
        assertTrue(Stats.cardMatches("40471234567891", card))
        assertFalse(Stats.cardMatches("2001", card))
    }

    @Test
    fun persianDigitsAndSeparatorsNormalize() {
        val raw = "۴۰۴۷.۱۲۳.۴۵۶۷۸۹.۱"
        assertTrue(CardDigits.isAccountFormat(raw))
        assertEquals("40471234567891", CardDigits.accountDigits(raw))
        assertTrue(CardDigits.isAccountFormat("4047-123-456789/1"))
        assertTrue(CardDigits.isAccountFormat("4047 123 456789 1"))
        assertFalse(CardDigits.isAccountFormat("4047.abc.1"))
        assertFalse(CardDigits.isAccountFormat("حساب-4047"))
    }

    @Test
    fun fromJsonPrefersAccountNumberAndFallsBackToLastFour() {
        val legacy = org.json.JSONObject()
            .put("id", "1").put("number", "6063731313090012").put("holder", "h")
            .put("sample", "").put("sender", "mehr").put("bot", "b")
            .put("account_last4", "2001")
        val migrated = Card.fromJson(legacy)
        assertEquals("2001", migrated.accountNumber)
        assertEquals("2001", migrated.accountLast4)

        val fresh = org.json.JSONObject()
            .put("id", "2").put("number", "6063731313090012").put("holder", "h")
            .put("sample", "").put("sender", "mehr").put("bot", "b")
            .put("account_number", "4047.123.0002001")
            .put("account_last4", "9999")
        val current = Card.fromJson(fresh)
        assertEquals("4047.123.0002001", current.accountNumber)
        assertEquals("2001", current.accountLast4)
        val back = Card.fromJson(current.toJson())
        assertEquals("4047.123.0002001", back.accountNumber)
        assertFalse(current.toJson().has("account_last4"))
    }

    @Test
    fun uniquenessIsOnNormalizedDigitsOfTheSameShopAndBank() {
        val a = Card("1", "6063731313090012", "h", "", "mehr", "b", "4047.123.456789.1")
        assertTrue(CardDigits.conflicts(listOf(a), "b", "MEHR", "40471234567891"))
        assertTrue(CardDigits.conflicts(listOf(a), "b", "mehr", "4047-123-456789-1"))
        assertTrue(CardDigits.conflicts(listOf(a), "b", "mehr", "7891")) // legacy last-4 of the same account
        val long = Card("2", "6063731313090012", "h", "", "mehr", "b", "4047.123.0002001")
        assertTrue(CardDigits.conflicts(listOf(long), "b", "mehr", "2001"))
        val otherPrefix = Card("3", "6063730000003333", "h", "", "mehr", "b", "5058.999.0002001")
        // same last-4, different prefix: allowed (SMS 4047…2001 can tell them apart)
        assertFalse(CardDigits.conflicts(listOf(otherPrefix), "b", "mehr", "4047.123.0002001"))
        assertFalse(CardDigits.conflicts(listOf(a), "b", "saman", "40471234567891"))
        assertFalse(CardDigits.conflicts(listOf(a), "x", "mehr", "40471234567891"))
        val pan = Card("4", "6037990000003333", "h", "", "Mehr", "b", "")
        assertTrue(CardDigits.conflicts(listOf(pan), "b", "MEHR", "3333"))
        assertFalse(CardDigits.conflicts(listOf(pan), "b", "mehr", "4047.000.0003333"))
    }
}
