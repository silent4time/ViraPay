package ir.virapay.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Buy / renew against the license server. The phone never signs a license.
 * Pro publishes the shop card; a normal phone opens an order and polls until the
 * Pro gateway has confirmed the bank SMS.
 */
object LicenseTrade {
    data class Offer(val orderId: String, val rial: Long, val card: String, val holder: String, val months: Int)
    data class Status(val state: String, val token: String?)

    private fun base() = AppConfig.LICENSE_SERVER_URL.trimEnd('/')

    fun publishCard(number: String, holder: String): Boolean {
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty() || number.length < 16) return false
        val body = JSONObject().put("number", number).put("holder", holder).toString()
        val (code, _) = post("/license/desk", body, token)
        return code == 200
    }

    /** Offer on success. On failure the second value is the server error code, if any. */
    fun openOrder(ctx: Context, months: Int): Pair<Offer?, String> {
        val card = LicenseWire.latestCard() ?: return null to "card_missing"
        val plan = LicenseCatalog.byMonths(months) ?: return null to "bad_request"
        val base = LicenseManager.expiresAt(ctx) ?: 0L
        val id = LicenseWire.place(ctx, months, plan.rial, base) ?: return null to "network"
        ctx.getSharedPreferences("virapay_buy", Context.MODE_PRIVATE)
            .edit().putLong(id, System.currentTimeMillis() / 1000L).apply()
        return Offer(id, plan.rial, card.number, card.holder, months) to ""
    }

    fun poll(ctx: Context, orderId: String): Status? {
        val token = LicenseWire.waitingToken(ctx, orderId)
        if (!token.isNullOrBlank()) return Status("confirmed", token)
        val at = ctx.getSharedPreferences("virapay_buy", Context.MODE_PRIVATE).getLong(orderId, 0L)
        if (at > 0 && System.currentTimeMillis() / 1000L - at > 30 * 60) return Status("expired", null)
        return Status("pending", null)
    }

    fun plans(): List<LicenseCatalog.Plan>? {
        val (code, text) = get("/license/plans")
        if (code != 200 || text.isNullOrBlank()) return null
        val arr = JSONObject(text).optJSONArray("plans") ?: return null
        val out = ArrayList<LicenseCatalog.Plan>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val months = row.optInt("months")
            val rial = row.optLong("rial")
            if (months > 0 && rial > 0) out.add(LicenseCatalog.Plan(months, rial))
        }
        return out.sortedBy { it.months }.ifEmpty { null }
    }

    fun publishPrices(plans: List<LicenseCatalog.Plan>): Boolean {
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty()) return false
        val arr = org.json.JSONArray()
        for (plan in plans) arr.put(JSONObject().put("months", plan.months).put("rial", plan.rial))
        val (code, _) = post("/license/prices", JSONObject().put("plans", arr).toString(), token)
        return code == 200
    }

    /** Ticket id, or null. The second value is a short error code. */
    fun sendSupport(body: JSONObject): Pair<String?, String> {
        val (code, text) = post("/support/message", body.toString(), null)
        val err = text?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
        if (code != 200 || text.isNullOrBlank()) return null to err.ifBlank { "network" }
        val ticket = JSONObject(text).optString("ticket")
        return if (ticket.isBlank()) null to "bad" else ticket to ""
    }

    data class Mail(val ticket: String, val text: String, val note: String, val filename: String, val at: Long)
    data class Note(val ticket: String, val text: String)
    data class Inbox(val messages: List<Mail>, val replies: List<Note>)

    fun inbox(): Inbox? {
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty()) return null
        val (code, text) = get("/support/inbox", token)
        if (code != 200 || text.isNullOrBlank()) return null
        val root = JSONObject(text)
        val arr = root.optJSONArray("messages") ?: return Inbox(emptyList(), emptyList())
        val out = ArrayList<Mail>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            out.add(Mail(
                row.optString("ticket"),
                row.optString("text"),
                row.optString("license_note"),
                row.optString("filename"),
                row.optLong("created_at"),
            ))
        }
        val notes = ArrayList<Note>()
        val replies = root.optJSONArray("replies")
        if (replies != null) {
            for (i in 0 until replies.length()) {
                val row = replies.optJSONObject(i) ?: continue
                notes.add(Note(row.optString("ticket"), row.optString("text")))
            }
        }
        return Inbox(out, notes)
    }

    fun reply(ticket: String, text: String): Boolean {
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty()) return false
        val body = JSONObject().put("ticket", ticket).put("text", text).toString()
        return post("/support/reply", body, token).first == 200
    }

    fun broadcast(text: String): Boolean {
        val token = BuildConfig.LICENSE_SHOP_TOKEN.trim()
        if (token.isEmpty()) return false
        val body = JSONObject().put("text", text).toString()
        return post("/support/broadcast", body, token).first == 200
    }

    private fun post(path: String, json: String, bearer: String?): Pair<Int, String?> {
        return call(path, bearer) { c ->
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }
    }

    private fun get(path: String, bearer: String? = null): Pair<Int, String?> = call(path, bearer) { }

    private fun call(path: String, bearer: String?, prepare: (HttpURLConnection) -> Unit): Pair<Int, String?> {
        return try {
            val c = URL(base() + path).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
            if (!bearer.isNullOrBlank()) c.setRequestProperty("Authorization", "Bearer $bearer")
            prepare(c)
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }
            code to text
        } catch (e: Exception) {
            0 to null
        }
    }
}
