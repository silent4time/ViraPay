package ir.virapay.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * A purchase is posted to Pro. Pro signs the license and posts it back
 * to that phone. The old license server is not asked.
 */
object LicenseWire {
    private const val PREFS = "virapay_orders"
    private const val TTL = 30 * 60L
    private val random = SecureRandom()

    data class Card(val number: String, val holder: String)
    data class Order(
        val id: String,
        val device: String,
        val pub: String,
        val months: Int,
        val rial: Long,
        val at: Long,
        val base: Long,
        var state: String,
    )

    fun publishCard(ctx: Context) {
        if (!BuildConfig.IS_PRO || !SupportMail.ready()) return
        val card = Store.cardsOf(ctx, LicenseShop.ID).firstOrNull() ?: return
        val box = SupportMail.sealAes(SupportMail.topicKey(), JSONObject()
            .put("number", card.number)
            .put("holder", card.holder)
            .toString()) ?: return
        SupportMail.post(JSONObject().put("k", "c").put("iv", box.iv).put("ct", box.ct))
    }

    fun latestCard(): Card? {
        if (!SupportMail.ready()) return null
        var found: Card? = null
        for (row in SupportMail.pull()) {
            val msg = row.optJSONObject("body") ?: continue
            if (msg.optString("k") != "c") continue
            val text = SupportMail.openAes(SupportMail.topicKey(), msg.optString("iv"), msg.optString("ct")) ?: continue
            val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val number = o.optString("number").filter { it.isDigit() }
            if (number.length == 16) found = Card(number, o.optString("holder"))
        }
        return found
    }

    fun place(ctx: Context, months: Int, rial: Long, base: Long): String? {
        if (!SupportMail.ready()) return null
        val (pub, _) = SupportMail.deviceKeys(ctx)
        val id = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val plain = JSONObject()
            .put("id", id)
            .put("dev", LicenseManager.deviceHash(ctx))
            .put("pub", pub)
            .put("months", months)
            .put("rial", rial)
            .put("base", base)
            .put("at", System.currentTimeMillis() / 1000L)
            .toString()
        val box = SupportMail.seal(BuildConfig.SUPPORT_PUBLIC_KEY, plain) ?: return null
        val body = JSONObject()
            .put("k", "o")
            .put("iv", box.iv)
            .put("ct", box.ct)
            .put("wk", box.wk)
        return if (SupportMail.post(body) != null) id else null
    }

    fun waitingToken(ctx: Context, orderId: String): String? {
        if (!SupportMail.ready()) return null
        val dev = LicenseManager.deviceHash(ctx)
        val (_, priv) = SupportMail.deviceKeys(ctx)
        for (row in SupportMail.pull()) {
            val msg = row.optJSONObject("body") ?: continue
            if (msg.optString("k") != "l" || msg.optString("dev") != dev) continue
            val text = SupportMail.open(priv, msg.optString("wk"), msg.optString("iv"), msg.optString("ct")) ?: continue
            val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
            if (o.optString("id") == orderId && o.optString("token").isNotBlank()) return o.optString("token")
        }
        return null
    }

    fun settle(ctx: Context, rial: Long, smsId: String, occurred: Long): String {
        val key = signingKey(ctx)
        if (key.isBlank()) return JSONObject().put("ok", false).put("error", "no_key").toString()
        absorb(ctx)
        val now = System.currentTimeMillis() / 1000L
        val whenAt = if (occurred <= 0) now else occurred
        val matched = load(ctx).filter { it.state == "pending" && it.rial == rial && now - it.at <= TTL && it.at <= whenAt + 120 }
        if (matched.isEmpty()) return JSONObject().put("ok", true).put("result", "no_invoice").toString()
        if (matched.size > 1) {
            save(ctx, load(ctx).map { row ->
                if (matched.any { it.id == row.id }) row.copy(state = "review") else row
            })
            val arr = JSONArray()
            for (row in matched) {
                arr.put(JSONObject().put("id", row.id).put("months", row.months).put("device", row.device.take(8))
                    .put("created_at", row.at).put("rial", row.rial))
            }
            return JSONObject().put("ok", true).put("result", "review").put("orders", arr)
                .put("sms_id", smsId).put("occurred_at", whenAt).toString()
        }
        return signOne(ctx, matched[0].id, smsId, whenAt, key)
    }

    fun confirm(ctx: Context, orderId: String, smsId: String, occurred: Long): String {
        val key = signingKey(ctx)
        if (key.isBlank()) return JSONObject().put("ok", false).put("error", "no_key").toString()
        return signOne(ctx, orderId, smsId, if (occurred <= 0) System.currentTimeMillis() / 1000L else occurred, key)
    }

    private fun signOne(ctx: Context, orderId: String, smsId: String, occurred: Long, key: String): String {
        val row = load(ctx).firstOrNull { it.id == orderId && it.state != "confirmed" }
            ?: return JSONObject().put("ok", false).put("error", "not_found").toString()
        if (load(ctx).any { it.state == "confirmed" && it.id != orderId && prefsSms(ctx, it.id) == smsId && smsId.isNotBlank() }) {
            return JSONObject().put("ok", false).put("error", "sms_used").toString()
        }
        val start = if (row.base > occurred) row.base else occurred
        val token = LicenseIssuer.issue(row.device, row.months, key, start)
            ?: return JSONObject().put("ok", false).put("error", "bad_key").toString()
        val plain = JSONObject().put("id", row.id).put("token", token).toString()
        val box = SupportMail.seal(row.pub, plain) ?: return JSONObject().put("ok", false).put("error", "send").toString()
        val sent = SupportMail.post(JSONObject()
            .put("k", "l")
            .put("dev", row.device)
            .put("iv", box.iv)
            .put("ct", box.ct)
            .put("wk", box.wk))
        if (sent == null) return JSONObject().put("ok", false).put("error", "send").toString()
        save(ctx, load(ctx).map { if (it.id == row.id) it.copy(state = "confirmed") else it })
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("sms_" + row.id, smsId).apply()
        return JSONObject().put("ok", true).put("result", "confirmed")
            .put("order_id", row.id).put("device", row.device).put("months", row.months).put("token", token).toString()
    }

    private fun prefsSms(ctx: Context, id: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("sms_$id", "")

    private fun absorb(ctx: Context) {
        if (!SupportMail.ready() || BuildConfig.SUPPORT_PRIVATE_KEY.isBlank()) return
        val known = load(ctx).associateBy { it.id }.toMutableMap()
        for (row in SupportMail.pull()) {
            val msg = row.optJSONObject("body") ?: continue
            if (msg.optString("k") != "o") continue
            val text = SupportMail.open(
                BuildConfig.SUPPORT_PRIVATE_KEY, msg.optString("wk"), msg.optString("iv"), msg.optString("ct")
            ) ?: continue
            val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val id = o.optString("id")
            if (id.length != 16 || id in known) continue
            val dev = o.optString("dev")
            if (dev.length != 64) continue
            known[id] = Order(
                id, dev, o.optString("pub"), o.optInt("months"), o.optLong("rial"),
                o.optLong("at"), o.optLong("base"), "pending",
            )
        }
        save(ctx, known.values.toList())
    }

    private fun signingKey(ctx: Context): String {
        val saved = ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).getString("key", "").orEmpty()
        return saved.ifBlank { BuildConfig.LICENSE_SIGNING_KEY }
    }

    private fun load(ctx: Context): List<Order> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("rows", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Order>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Order(
                o.optString("id"), o.optString("dev"), o.optString("pub"), o.optInt("months"),
                o.optLong("rial"), o.optLong("at"), o.optLong("base"), o.optString("state").ifBlank { "pending" },
            ))
        }
        return out
    }

    private fun save(ctx: Context, rows: List<Order>) {
        val arr = JSONArray()
        for (row in rows.takeLast(80)) {
            arr.put(JSONObject()
                .put("id", row.id).put("dev", row.device).put("pub", row.pub)
                .put("months", row.months).put("rial", row.rial).put("at", row.at)
                .put("base", row.base).put("state", row.state))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("rows", arr.toString()).apply()
    }
}
