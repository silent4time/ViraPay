package ir.virapay.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Beta8: independent cards linked to shops (up to 10 per shop, one card in many shops). */
class LinksTest {
    private fun bot(id: String, vararg cards: String) = Bot(id, "", "", "", cardIds = cards.toList())
    private fun card(id: String, owner: String = "", sender: String = "mehr", last: String = "1111") =
        Card(id, "603799000000$last", "دارنده", "+1,000", sender, owner)

    @Test
    fun migrationTurnsEachOwnerIntoALinkWithoutLosingAny() {
        val bots = listOf(bot("s1"), bot("s2"))
        val cards = listOf(card("c1", "s1"), card("c2", "s1", last = "2222"), card("c3", "s2", last = "3333"))
        val out = Links.migrate(bots, cards)
        assertEquals(listOf("c1", "c2"), out[0].cardIds)
        assertEquals(listOf("c3"), out[1].cardIds)
        cards.forEach { c -> assertEquals(listOf(c.botRef), Links.shopsOf(c.id, out).map { it.id }) }
    }

    @Test
    fun migrationIsIdempotentAndKeepsExistingLinks() {
        val bots = listOf(bot("s1", "c9"), bot("s2"))
        val cards = listOf(card("c1", "s1"), card("c9", "s2", last = "9999"))
        val once = Links.migrate(bots, cards)
        assertEquals(listOf("c9", "c1"), once[0].cardIds)
        assertEquals(listOf("c9"), once[1].cardIds)
        assertEquals(once, Links.migrate(once, cards))
    }

    @Test
    fun migrationKeepsMoreThanTenAndIgnoresMissingShops() {
        val cards = (1..12).map { card("c$it", "s1", last = it.toString().padStart(4, '0')) } + card("orphan", "gone")
        val out = Links.migrate(listOf(bot("s1")), cards)
        assertEquals(12, out[0].cardIds.size)        // lossless; the limit applies only when the form is saved
        assertTrue(Links.shopsOf("orphan", out).isEmpty())
    }

    @Test
    fun oneCardCanServeSeveralShops() {
        val bots = listOf(bot("s1", "c1"), bot("s2", "c1", "c2"), bot("s3"))
        val cards = listOf(card("c1"), card("c2", last = "2222"))
        assertEquals(listOf("s1", "s2"), Links.shopsOf("c1", bots).map { it.id })
        assertEquals(listOf("c1", "c2"), Links.cardsOf(bots[1], cards).map { it.id })
        assertEquals(2, Links.uniqueLinkedCount(bots, cards))  // c1 counted once
    }

    @Test
    fun deletingACardUnlinksItEverywhere() {
        val bots = listOf(bot("s1", "c1", "c2"), bot("s2", "c1"))
        val out = Links.unlink(bots, "c1")
        assertEquals(listOf("c2"), out[0].cardIds)
        assertTrue(out[1].cardIds.isEmpty())
    }

    @Test
    fun cardsOfSkipsDeletedCardsAndDuplicates() {
        val b = bot("s1", "c1", "gone", "c1")
        assertEquals(listOf("c1"), Links.cardsOf(b, listOf(card("c1"))).map { it.id })
    }

    @Test
    fun tenCardLimit() {
        var sel = emptyList<String>()
        for (i in 1..10) sel = Links.toggle(sel, "c$i", true)!!
        assertEquals(10, sel.size)
        assertNull(Links.toggle(sel, "c11", true))              // 11th refused
        assertEquals(sel, Links.toggle(sel, "c3", true))         // re-check is a no-op
        assertEquals(9, Links.toggle(sel, "c3", false)!!.size)
        val ids = (1..11).map { "c$it" }
        assertNull(Links.validate(sel, ids.toSet()))
        assertEquals("هر فروشگاه حداکثر 10 کارت می‌تواند داشته باشد", Links.validate(ids, ids.toSet()))
    }

    @Test
    fun licenseCountsUniqueCards() {
        val cards = listOf(card("c1"), card("c2", last = "2222"), card("c3", last = "3333"))
        assertEquals(setOf("c1"), Links.allowedCardIds(cards, 1))
        assertEquals(setOf("c1", "c2", "c3"), Links.allowedCardIds(cards, Int.MAX_VALUE))
        assertTrue(Links.allowedCardIds(cards, 0).isEmpty())
    }

    @Test
    fun jsonRoundTripAndOldSaves() {
        val b = Bot("s1", "1", "shopbot", "admin", cardIds = listOf("c1", "c2"))
        assertEquals(listOf("c1", "c2"), Bot.fromJson(b.toJson()).cardIds)
        val old = JSONObject().put("id", "s1").put("kind", "vitrin").put("sms_sender", "Mehr").put("sms_sample", "+1,000")
        val parsed = Bot.fromJson(old)
        assertTrue(parsed.cardIds.isEmpty())
        assertTrue(parsed.hasLegacySms())
        val newCard = JSONObject().put("id", "c1").put("number", "6037990000001111").put("sender", "mehr")
        assertEquals("", Card.fromJson(newCard).botRef)
        assertEquals("s1", Card.fromJson(card("c2", "s1").toJson()).botRef)
    }

    @Test
    fun accountConflictIsGlobalPerSender() {
        val a = Card("1", "6037990000001111", "h", "", "mehr", "s1", "2001")
        assertTrue(CardDigits.conflicts(listOf(a), "MEHR", "2001"))   // any shop, same sender
        assertFalse(CardDigits.conflicts(listOf(a), "saman", "2001"))
        assertFalse(CardDigits.conflicts(listOf(a), "mehr", ""))
    }
}
