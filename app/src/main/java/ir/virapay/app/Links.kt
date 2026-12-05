package ir.virapay.app

/**
 * Beta8: cards are an independent list and each shop picks up to [MAX_PER_SHOP] of them (Bot.cardIds).
 * One card may be linked to several shops. Pure helpers (no Android), unit tested.
 */
object Links {
    const val MAX_PER_SHOP = 10

    /**
     * Lossless upgrade from the beta7 model (Card.botRef = the one owning shop):
     * each card id is added to its old shop's links when that shop exists and the id is missing.
     * Links already present are kept in order; nothing is removed or trimmed here (the 10-card
     * limit is applied only when the shop form is saved). Idempotent.
     */
    fun migrate(bots: List<Bot>, cards: List<Card>): List<Bot> = bots.map { bot ->
        val legacy = cards.filter { it.botRef.isNotBlank() && it.botRef == bot.id }.map { it.id }
        val merged = LinkedHashSet(bot.cardIds).apply { addAll(legacy) }.toList()
        if (merged == bot.cardIds) bot else bot.copy(cardIds = merged)
    }

    /** This shop's linked cards that still exist, in link order. */
    fun cardsOf(bot: Bot, cards: List<Card>): List<Card> {
        val byId = cards.associateBy { it.id }
        return bot.cardIds.distinct().mapNotNull { byId[it] }
    }

    /** Shops a card is linked to, in shop order. */
    fun shopsOf(cardId: String, bots: List<Bot>): List<Bot> = bots.filter { cardId in it.cardIds }

    /** Removes a deleted card from every shop. */
    fun unlink(bots: List<Bot>, cardId: String): List<Bot> =
        bots.map { if (cardId in it.cardIds) it.copy(cardIds = it.cardIds.filter { id -> id != cardId }) else it }

    /** Toggle one card in a selection; refuses an 11th card. Returns null when the limit blocks it. */
    fun toggle(selected: List<String>, cardId: String, checked: Boolean): List<String>? {
        if (!checked) return selected.filter { it != cardId }
        if (cardId in selected) return selected
        if (selected.size >= MAX_PER_SHOP) return null
        return selected + cardId
    }

    /** Selection error for the shop form, or null when it may be saved. */
    fun validate(selected: List<String>, existingIds: Set<String>): String? {
        val ids = selected.distinct().filter { it in existingIds }
        if (ids.size > MAX_PER_SHOP) return "هر فروشگاه حداکثر $MAX_PER_SHOP کارت می‌تواند داشته باشد"
        return null
    }

    /** License: unique cards counted once however many shops share them. The first [maxCards] cards are allowed. */
    fun allowedCardIds(cards: List<Card>, maxCards: Int): Set<String> =
        cards.distinctBy { it.id }.take(maxCards.coerceAtLeast(0)).map { it.id }.toSet()

    /** Unique cards actually linked to at least one shop. */
    fun uniqueLinkedCount(bots: List<Bot>, cards: List<Card>): Int {
        val linked = bots.flatMap { it.cardIds }.toSet()
        return cards.count { it.id in linked }
    }
}
