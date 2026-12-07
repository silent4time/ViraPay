package ir.virapay.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Transaction history used for the statistics screen (last 1000 entries). */
object Stats {
    private const val PREFS = "ViraPayData"
    private const val KEY = "tx"
    private const val MAX = 1000

    @Synchronized
    fun record(ctx: Context, bot: String, card: String, rial: Long, ok: Boolean,
               source: String = "", bank: String = "", userId: String = "") {
        val tx = Tx(System.currentTimeMillis(), bot, card, rial, ok, source, bank, userId,
            status = if (ok) TxStatus.CONFIRMED else TxStatus.FAILED)
        save(ctx, trim(all(ctx) + tx))
    }

    /** One row per bank SMS: the first result creates it, every later result updates the same row. */
    @Synchronized
    fun upsert(ctx: Context, smsId: String, bot: String, card: String, rial: Long, status: String,
               source: String = "", bank: String = "", userId: String = "", detail: String = "") {
        val incoming = Tx(System.currentTimeMillis(), bot, card, rial, status == TxStatus.CONFIRMED,
            source, bank, userId, smsId, status, detail)
        save(ctx, trim(merge(all(ctx), incoming)))
    }

    /** Pure: replace the row of the same SMS (and shop) or append a new one. */
    fun merge(list: List<Tx>, incoming: Tx): List<Tx> {
        if (incoming.smsId.isBlank()) return list + incoming
        val i = list.indexOfLast { it.smsId == incoming.smsId && it.bot == incoming.bot }
        if (i < 0) return list + incoming
        val old = list[i]
        val merged = old.copy(
            card = incoming.card.ifBlank { old.card },
            rial = incoming.rial,
            ok = incoming.ok,
            source = incoming.source.ifBlank { old.source },
            bank = incoming.bank.ifBlank { old.bank },
            userId = incoming.userId.ifBlank { old.userId },
            status = incoming.status,
            detail = incoming.detail
        )
        return list.toMutableList().also { it[i] = merged }
    }

    private fun trim(list: List<Tx>): List<Tx> = if (list.size > MAX) list.takeLast(MAX) else list

    private fun save(ctx: Context, list: List<Tx>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("t", it.time)
                    .put("b", it.bot)
                    .put("c", it.card)
                    .put("r", it.rial)
                    .put("ok", it.ok)
                    .put("src", it.source)
                    .put("bank", it.bank)
                    .put("uid", it.userId)
                    .put("sid", it.smsId)
                    .put("st", it.status)
                    .put("d", it.detail)
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun all(ctx: Context): List<Tx> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Tx(
                    o.getLong("t"),
                    o.getString("b"),
                    o.getString("c"),
                    o.getLong("r"),
                    o.getBoolean("ok"),
                    o.optString("src", ""),
                    o.optString("bank", ""),
                    o.optString("uid", ""),
                    o.optString("sid", ""),
                    o.optString("st", ""),
                    o.optString("d", "")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Delete one row (the «حذف» action). Matches the exact stored row. */
    @Synchronized
    fun remove(ctx: Context, tx: Tx) {
        val list = all(ctx)
        val i = list.indexOf(tx)
        if (i >= 0) save(ctx, list.toMutableList().also { it.removeAt(i) })
    }

    @Synchronized
    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    /**
     * A transaction belongs to a shop when it was stored under that shop's username (Telegram or Bale)
     * or, for a vitrin shop, under its shop name. Older builds stored the display label, which still
     * contains @username or «shop name».
     */
    fun belongsTo(txBot: String, username: String, baleUsername: String = "", shopName: String = ""): Boolean {
        val key = txBot.trim()
        if (key.isEmpty()) return false
        if (sameName(key, username) || sameName(key, baleUsername)) return true
        if (mentions(key, username) || mentions(key, baleUsername)) return true
        val name = shopName.trim()
        if (name.isNotEmpty() && (key.equals(name, ignoreCase = true) || key.contains("«$name»"))) return true
        return false
    }

    /** A row's card is the full number, the full account, or only its last 4 digits. */
    fun cardMatches(txCard: String, card: Card): Boolean {
        val only = Digits.only(txCard)
        if (only.isEmpty()) return false
        val pan = Digits.only(card.number)
        if (only == pan) return true
        val accountDigits = CardDigits.accountDigits(card.accountNumber)
        if (accountDigits.isNotEmpty() && only == accountDigits) return true
        if (only.length != 4) return false
        return (pan.length >= 4 && pan.endsWith(only)) ||
            (accountDigits.length >= 4 && accountDigits.endsWith(only))
    }

    private fun sameName(key: String, name: String): Boolean {
        val want = name.trim().removePrefix("@")
        return want.isNotEmpty() && key.equals(want, ignoreCase = true)
    }

    private fun mentions(text: String, name: String): Boolean {
        val user = name.trim().removePrefix("@")
        if (user.isEmpty()) return false
        val hay = text.lowercase()
        val needle = "@" + user.lowercase()
        var from = 0
        while (from < hay.length) {
            val at = hay.indexOf(needle, from)
            if (at < 0) return false
            val end = at + needle.length
            val next = if (end < hay.length) hay[end] else ' '
            if (!next.isLetterOrDigit() && next != '_') return true
            from = end
        }
        return false
    }
}
