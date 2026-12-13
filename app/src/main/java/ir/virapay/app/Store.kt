package ir.virapay.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Bots and cards live here as JSON inside private SharedPreferences. */
object Store {
    private const val PREFS = "ViraPayData"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun <T> read(ctx: Context, key: String, parse: (JSONObject) -> T): List<T> {
        val raw = prefs(ctx).getString(key, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private const val MIGRATED_V8 = "links_migrated_v8"

    fun bots(ctx: Context): List<Bot> {
        migrateLinks(ctx)
        return read(ctx, "bots") { Bot.fromJson(it) }
    }

    fun cards(ctx: Context): List<Card> = read(ctx, "cards") { Card.fromJson(it) }

    fun cardsOf(ctx: Context, botId: String): List<Card> {
        val bot = bots(ctx).firstOrNull { it.id == botId } ?: return emptyList()
        return Links.cardsOf(bot, cards(ctx))
    }

    fun shopsOf(ctx: Context, cardId: String): List<Bot> = Links.shopsOf(cardId, bots(ctx))

    fun migrateLinks(ctx: Context) {
        val prefs = prefs(ctx)
        if (prefs.getBoolean(MIGRATED_V8, false)) return
        val current = read(ctx, "bots") { Bot.fromJson(it) }
        val migrated = Links.migrate(current, cards(ctx))
        if (migrated != current) saveBots(ctx, migrated)
        prefs.edit().putBoolean(MIGRATED_V8, true).apply()
    }

    private fun saveBots(ctx: Context, list: List<Bot>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("bots", arr.toString()).apply()
    }

    private fun saveCards(ctx: Context, list: List<Card>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("cards", arr.toString()).apply()
    }

    fun upsertBot(ctx: Context, bot: Bot) {
        val list = bots(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == bot.id }
        if (i >= 0) list[i] = bot else list.add(bot)
        saveBots(ctx, list)
    }

    /** Cards stay; only this shop and its links go away. The Pro license shop cannot be removed. */
    fun deleteBot(ctx: Context, botId: String) {
        if (botId == LicenseShop.ID) return
        saveBots(ctx, bots(ctx).filter { it.id != botId })
    }

    fun upsertCard(ctx: Context, card: Card) {
        val list = cards(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == card.id }
        if (i >= 0) list[i] = card else list.add(card)
        saveCards(ctx, list)
    }

    fun deleteCard(ctx: Context, cardId: String) {
        saveBots(ctx, Links.unlink(bots(ctx), cardId))
        saveCards(ctx, cards(ctx).filter { it.id != cardId })
    }

    /** Shops that can run now: a webhook (site or bot) and at least one card. */
    fun readyShops(ctx: Context): List<Bot> = bots(ctx).filter { it.isReady() }

    /**
     * JSON handed to the Python engine. Respects the license limits
     * (pass Int.MAX_VALUE for "unlimited").
     */
    fun configJson(ctx: Context, maxBots: Int, maxCards: Int): String {
        val allCards = cards(ctx)
        val allowed = Links.allowedCardIds(allCards, maxCards)
        val botsArr = JSONArray()
        for (bot in bots(ctx).take(maxBots)) {
            val mine = Links.cardsOf(bot, allCards).filter { it.id in allowed }.take(Links.MAX_PER_SHOP)
            // A shop without cards (and without the old site sender pair) has nothing to confirm.
            if (mine.isEmpty() && !bot.hasLegacySms()) continue
            val cardsArr = JSONArray()
            mine.forEach {
                cardsArr.put(
                    JSONObject().put("id", it.id).put("number", it.number).put("holder", it.holder)
                        .put("sample", it.sampleSms).put("sender", it.sender)
                        .put("account_number", it.accountNumber)
                        .put("bank_override", it.bankOverride)
                )
            }
            // Site and bot: the same webhook fields. A shop without a webhook is sent too, so the engine
            // can say in the live log that it stays off until an address and token are entered.
            botsArr.put(
                JSONObject().put("id", bot.id)
                    .put("name", bot.name)
                    .put("kind", if (bot.isVitrin()) Bot.KIND_SITE else Bot.KIND_BOT)
                    .put("api_url", bot.apiUrl)
                    .put("api_token", bot.apiToken)
                    .put("sms_sender", bot.smsSender)
                    .put("sms_sample", bot.smsSample)
                    .put("backup_telegram", bot.backupTelegram)
                    .put("backup_bale", bot.backupBale)
                    .put("cards", cardsArr)
                    .also { o -> bot.dest?.let { o.put("dest", it.toJson()) } }
            )
        }
        return JSONObject().put("bots", botsArr).put("app_version", BuildConfig.VERSION_NAME)
            .put("license_archive", archiveChannels(ctx)).toString()
    }

    private fun archiveChannels(ctx: Context): JSONObject {
        val p = ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE)
        return JSONObject()
            .put("tg", p.getString("tg", "").orEmpty())
            .put("tg_chat", p.getString("tg_chat", "").orEmpty())
            .put("bale", p.getString("bale", "").orEmpty())
            .put("bale_chat", p.getString("bale_chat", "").orEmpty())
    }
}
