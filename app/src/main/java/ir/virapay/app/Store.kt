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

    /** Cards linked to this shop (beta8 links). */
    fun cardsOf(ctx: Context, botId: String): List<Card> {
        val bot = bots(ctx).firstOrNull { it.id == botId } ?: return emptyList()
        return Links.cardsOf(bot, cards(ctx))
    }

    /** Shops this card is linked to. */
    fun shopsOf(ctx: Context, cardId: String): List<Bot> = Links.shopsOf(cardId, bots(ctx))

    /**
     * One-time, lossless move from "card belongs to one shop" (Card.botRef) to shop links (Bot.cardIds).
     * Runs once; Card.botRef is kept so an older version still reads its data.
     */
    fun migrateLinks(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean(MIGRATED_V8, false)) return
        val bots = read(ctx, "bots") { Bot.fromJson(it) }
        val migrated = Links.migrate(bots, cards(ctx))
        if (migrated != bots) saveBots(ctx, migrated)
        p.edit().putBoolean(MIGRATED_V8, true).apply()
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

    /** Deleting a shop keeps the cards: they are independent and may serve other shops. */
    fun deleteBot(ctx: Context, botId: String) {
        saveBots(ctx, bots(ctx).filter { it.id != botId })
    }

    fun upsertCard(ctx: Context, card: Card) {
        val list = cards(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == card.id }
        if (i >= 0) list[i] = card else list.add(card)
        saveCards(ctx, list)
    }

    /** Deleting a card also removes it from every shop that linked it. */
    fun deleteCard(ctx: Context, cardId: String) {
        saveBots(ctx, Links.unlink(bots(ctx), cardId))
        saveCards(ctx, cards(ctx).filter { it.id != cardId })
    }

    /**
     * JSON handed to the Python engine. Respects the license limits
     * (pass Int.MAX_VALUE for "unlimited").
     */
    fun configJson(ctx: Context, maxBots: Int, maxCards: Int): String {
        val allCards = cards(ctx)
        // License: a card shared by several shops counts once.
        val allowed = Links.allowedCardIds(allCards, maxCards)
        val botsArr = JSONArray()
        for (bot in bots(ctx).take(maxBots)) {
            val mine = Links.cardsOf(bot, allCards).filter { it.id in allowed }.take(Links.MAX_PER_SHOP)
            val vitrinReady = bot.isReadyVitrin() && (mine.isNotEmpty() || bot.hasLegacySms())
            if (mine.isEmpty() && !vitrinReady) continue
            val cardsArr = JSONArray()
            mine.forEach {
                cardsArr.put(
                    JSONObject().put("id", it.id).put("number", it.number).put("holder", it.holder)
                        .put("sample", it.sampleSms).put("sender", it.sender)
                        .put("account_number", it.accountNumber)
                        .put("bank_override", it.bankOverride)
                )
            }
            botsArr.put(
                JSONObject().put("id", bot.id).put("bot_id", bot.botId)
                    .put("username", bot.username).put("admin", bot.admin)
                    .put("name", bot.name)
                    .put("detection_phrase", bot.detectionPhrase)
                    .put("confirm_button", bot.confirmButton)
                    .put("bale_bot_id", bot.baleBotId)
                    .put("bale_username", bot.baleUsername)
                    .put("prefer", bot.prefer)
                    .put("kind", if (bot.isVitrin()) "vitrin" else "kiosk")
                    .put("api_url", bot.apiUrl)
                    .put("api_token", bot.apiToken)
                    .put("sms_sender", bot.smsSender)
                    .put("sms_sample", bot.smsSample)
                    .put("cards", cardsArr)
                    .also { o -> bot.dest?.let { o.put("dest", it.toJson()) } }
            )
        }
        return JSONObject().put("bots", botsArr).put("app_version", BuildConfig.VERSION_NAME).toString()
    }
}
