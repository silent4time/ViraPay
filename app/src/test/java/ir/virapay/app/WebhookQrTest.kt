package ir.virapay.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebhookQrTest {

    private val token = "tok-0123456789abcdef"

    private fun hook(
        v: Any? = 1, t: Any? = "virapay-hook", kind: Any? = "bot", name: Any? = "فروشگاه ربات",
        api: Any? = "https://bot.example.com/virapay/hook", token: Any? = this.token
    ): String {
        val o = JSONObject()
        if (v != null) o.put("v", v)
        if (t != null) o.put("t", t)
        if (kind != null) o.put("kind", kind)
        if (name != null) o.put("name", name)
        if (api != null) o.put("api", api)
        if (token != null) o.put("token", token)
        return o.toString()
    }

    private fun ok(raw: String?): WebhookQr.Hook {
        val r = WebhookQr.parse(raw)
        assertTrue("expected Ok, got $r", r is WebhookQr.Result.Ok)
        return (r as WebhookQr.Result.Ok).hook
    }

    private fun err(raw: String?): String {
        val r = WebhookQr.parse(raw)
        assertTrue("expected Error, got $r", r is WebhookQr.Result.Error)
        return (r as WebhookQr.Result.Error).messageFa
    }

    @Test
    fun validBotHook() {
        val h = ok(hook())
        assertEquals("bot", h.kind)
        assertEquals("فروشگاه ربات", h.name)
        assertEquals("https://bot.example.com/virapay/hook", h.api)
        assertEquals(token, h.token)
    }

    @Test
    fun validSiteHook() {
        val h = ok(hook(kind = "wc", name = "فروشگاه سایت", api = "https://shop.example.com/wp-json/viracard/v1/hook"))
        assertEquals("wc", h.kind)
        assertEquals("فروشگاه سایت", h.name)
        assertEquals("https://shop.example.com/wp-json/viracard/v1/hook", h.api)
    }

    @Test
    fun missingOrEmptyNameIsFine() {
        assertEquals("", ok(hook(name = null)).name)
        assertEquals("", ok(hook(name = JSONObject.NULL)).name)
        assertEquals("", ok(hook(name = "")).name)
        assertEquals("فروشگاه", ok(hook(name = "  فروشگاه  ")).name)
    }

    @Test
    fun nameRules() {
        assertEquals(40, ok(hook(name = "ن".repeat(40))).name.length)
        err(hook(name = "ن".repeat(41)))
        err(hook(name = 12))
    }

    @Test
    fun versionRules() {
        assertTrue(err(hook(v = 2)).contains("به‌روز"))
        assertTrue(err(hook(v = null)).contains("نسخه"))
        err(hook(v = 0))
        err(hook(v = "1"))
        err(hook(v = 1.5))
    }

    @Test
    fun wrongOrMissingType() {
        err(hook(t = "something-else"))
        err(hook(t = null))
        err(hook(t = 5))
    }

    @Test
    fun invalidKind() {
        err(hook(kind = "site"))
        err(hook(kind = "BOT"))
        err(hook(kind = null))
        err(hook(kind = 1))
    }

    @Test
    fun apiMustBeSafeHttps() {
        err(hook(api = "http://bot.example.com/hook"))
        err(hook(api = "bot.example.com/hook"))
        err(hook(api = "https://user:pw@bot.example.com/hook"))
        err(hook(api = "https://"))
        err(hook(api = null))
        err(hook(api = ""))
        err(hook(api = 42))
        assertEquals("https://bot.example.com:8443/hook?x=1", ok(hook(api = "https://bot.example.com:8443/hook?x=1")).api)
    }

    @Test
    fun tokenRules() {
        err(hook(token = null))
        err(hook(token = ""))
        err(hook(token = "short-token"))
        err(hook(token = "tok 0123456789abcdef"))
        err(hook(token = "tok\t0123456789abcdef"))
        err(hook(token = 1234567890123456789L))
        assertEquals("a".repeat(16), ok(hook(token = "a".repeat(16))).token)
    }

    @Test
    fun oversizedPayload() {
        val big = hook(api = "https://bot.example.com/" + "a".repeat(600))
        assertTrue(big.toByteArray(Charsets.UTF_8).size > 600)
        assertTrue(err(big).contains("اندازه"))
        // Persian letters count as bytes (2 each), not characters.
        val fa = hook(name = "ف".repeat(20), api = "https://bot.example.com/" + "ب".repeat(280))
        assertTrue(fa.toByteArray(Charsets.UTF_8).size > 600)
        assertTrue(err(fa).contains("اندازه"))
    }

    @Test
    fun invalidJsonOrEmpty() {
        err("not json")
        err("{\"v\":1,")
        err("[1,2,3]")
        err("")
        err("   ")
        err(null)
    }

    private fun dest(extra: Map<String, Any?> = emptyMap(), kind: String = "wc"): String {
        val o = JSONObject()
            .put("v", 1).put("t", "viracard-dest").put("kind", kind).put("store", "S12")
            .put("secret", "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST")
            .put("mac_len", 8).put("name", "سایت نمونه")
        for ((k, v) in extra) o.put(k, v)
        return o.toString()
    }

    @Test
    fun viracardDestWithApiAndTokenFillsWebhook() {
        val raw = dest(mapOf("api" to "https://shop.example.com/wp-json/viracard/v1/hook", "token" to token, "line" to "30001234"))
        val h = ok(raw)
        assertEquals("wc", h.kind)
        assertEquals("سایت نمونه", h.name)
        assertEquals("https://shop.example.com/wp-json/viracard/v1/hook", h.api)
        assertEquals(token, h.token)
        // The VP1 destination import still reads the same QR.
        assertTrue(DestinationQr.parse(raw) is DestinationQr.Result.Ok)
        assertEquals("bot", ok(dest(mapOf("api" to "https://bot.example.com/hook", "token" to token), kind = "bot")).kind)
    }

    @Test
    fun viracardDestWithoutApiOrTokenIsRejectedClearly() {
        assertTrue(err(dest()).contains("وب‌هوک"))
        err(dest(mapOf("api" to "https://shop.example.com/hook")))
        err(dest(mapOf("token" to token)))
        err(dest(mapOf("api" to "http://shop.example.com/hook", "token" to token)))
        err(dest(mapOf("api" to "https://shop.example.com/hook", "token" to "short")))
    }

    @Test
    fun errorsNeverRepeatTheTokenOrTheQr() {
        val secretToken = "SUPERSECRETTOKEN123"
        val msgs = listOf(
            err(hook(token = secretToken, api = "http://x.example.com")),
            err(hook(token = "$secretToken x")),
            err(hook(token = secretToken, v = 2)),
            err(hook(token = secretToken, kind = "x"))
        )
        for (m in msgs) assertTrue(m, !m.contains(secretToken))
    }
}
