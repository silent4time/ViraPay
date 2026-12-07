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
}
