package ir.virapay.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.3.0: bot shops use the site webhook; old Telegram/Bale bot saves must still load. */
class BotWebhookMigrationTest {

    private val legacyBot = JSONObject(
        """{"id":"b1","bot_id":"123456","username":"old_shop_bot","admin":"admin_user",
            "bale_bot_id":"998877","bale_username":"old_bale_bot","prefer":"telegram","name":"فروشگاه رباتی",
            "detection_phrase":"آیا سند واریزی فوق مورد تایید است","confirm_button":"تایید","kind":"kiosk",
            "api_url":"","api_token":"","sms_sender":"","sms_sample":"","card_ids":["c1","c2","c1",""],
            "dest":{"kind":"bot","store":"B9QX","secret":"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST",
                    "api":"https://bot.example.com/deposit_api.php","token":"vbdep_aaaaaaaaaaaaaaaaaaaa"}}"""
    )

    @Test
    fun legacyTelegramBaleBotLoadsAndKeepsNameAndCards() {
        val bot = Bot.fromJson(legacyBot)
        assertEquals("b1", bot.id)
        assertEquals("فروشگاه رباتی", bot.name)
        assertFalse(bot.isVitrin())
        assertEquals(listOf("c1", "c2"), bot.cardIds)
        assertEquals("old_shop_bot", bot.legacyTelegram)
        assertEquals("old_bale_bot", bot.legacyBale)
        assertNull("the old bot QR (confirm_by_deposit) is dropped", bot.dest)
    }

    @Test
    fun legacyBotStaysOffUntilAWebhookIsEntered() {
        val bot = Bot.fromJson(legacyBot)
        assertTrue(bot.needsWebhook())
        assertFalse(bot.isReady())
        val fixed = bot.copy(apiUrl = "https://bot.example.com/virapay/hook", apiToken = "tok-0123456789abcdef")
        assertFalse(fixed.needsWebhook())
        assertTrue(fixed.isReady())
        assertFalse(fixed.copy(apiUrl = "http://bot.example.com/hook").isReady())
        assertFalse(fixed.copy(apiUrl = "https://user:pw@bot.example.com/hook").isReady())
        assertFalse(fixed.copy(cardIds = emptyList()).isReady())
    }

    @Test
    fun savedJsonHasNoTelegramOrBaleConfirmFieldsButKeepsHistoryNames() {
        val out = Bot.fromJson(legacyBot).toJson()
        for (key in listOf("bot_id", "admin", "bale_bot_id", "prefer", "detection_phrase", "confirm_button", "dest")) {
            assertFalse(key, out.has(key))
        }
        assertEquals("kiosk", out.getString("kind"))
        assertEquals("old_shop_bot", out.getString("username"))
        val again = Bot.fromJson(out)
        assertEquals(Bot.fromJson(legacyBot), again)
    }

    @Test
    fun siteAndBotHaveTheSameWebhookShape() {
        val site = Bot("s", "سایت", Bot.KIND_SITE, "https://shop.example.com/wp-json/viracard/v1/hook", "t1", cardIds = listOf("c1"))
        val bot = Bot("r", "ربات", Bot.KIND_BOT, "https://bot.example.com/virapay/hook", "t2", cardIds = listOf("c1"))
        val siteKeys = site.toJson().keys().asSequence().toSet()
        val botKeys = bot.toJson().keys().asSequence().toSet()
        assertEquals(siteKeys, botKeys)
        assertTrue(site.isReady() && bot.isReady())
        assertEquals("سایت", site.kindLabel())
        assertEquals("ربات (ویرابات)", bot.kindLabel())
    }

    @Test
    fun aShopWithoutIdOrWithGarbageKindStillLoads() {
        val arr = JSONArray("""[{"name":"بدون شناسه","kind":"telegram"},{"id":"x","kind":"vitrin","api_url":"https://a.example.com/hook","api_token":"t","sms_sender":"Mellat","sms_sample":"واریز +1,000"}]""")
        val first = Bot.fromJson(arr.getJSONObject(0))
        assertTrue(first.id.isNotBlank())
        assertEquals(first.id, Bot.fromJson(arr.getJSONObject(0)).id)
        assertEquals(Bot.KIND_BOT, first.kind)
        val site = Bot.fromJson(arr.getJSONObject(1))
        assertTrue(site.isVitrin())
        assertTrue("old site sender+sample pair still counts", site.isReady())
    }
}
