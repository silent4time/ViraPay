package ir.virapay.app

/** Many-to-many shop↔card links. A card row is independent; shops store the card ids. */
object Links {
    const val MAX_PER_SHOP = 10

    /** One-time: cards that still name a shop in botRef are linked to that shop, without dropping ids already stored. */
    fun migrate(bots: List<Bot>, cards: List<Card>): List<Bot> {
        return bots.map { bot ->
            val fromLegacy = cards.filter { it.botRef.isNotBlank() && it.botRef == bot.id }.map { it.id }
            val merged = LinkedHashSet(bot.cardIds)
            merged.addAll(fromLegacy)
            val ids = merged.toList()
            if (ids == bot.cardIds) bot else bot.copy(cardIds = ids)
        }
    }

    fun cardsOf(bot: Bot, cards: List<Card>): List<Card> {
        val byId = cards.associateBy { it.id }
        return bot.cardIds.distinct().mapNotNull { byId[it] }
    }

    fun shopsOf(cardId: String, bots: List<Bot>): List<Bot> = bots.filter { cardId in it.cardIds }

    fun unlink(bots: List<Bot>, cardId: String): List<Bot> {
        return bots.map { bot ->
            if (cardId !in bot.cardIds) bot
            else bot.copy(cardIds = bot.cardIds.filter { it != cardId })
        }
    }

    /** Returns null when checking a card would pass the per-shop cap. */
    fun toggle(selected: List<String>, cardId: String, checked: Boolean): List<String>? {
        if (checked) {
            if (cardId in selected) return selected
            if (selected.size >= MAX_PER_SHOP) return null
            return selected + cardId
        }
        return selected.filter { it != cardId }
    }

    fun validate(selected: List<String>, existingIds: Set<String>): String? {
        val known = selected.distinct().filter { it in existingIds }
        if (known.size > MAX_PER_SHOP) return "هر فروشگاه حداکثر ۱۰ کارت می‌تواند داشته باشد"
        return null
    }

    /** First [maxCards] unique cards, in list order. License cap, not the per-shop cap. */
    fun allowedCardIds(cards: List<Card>, maxCards: Int): Set<String> {
        val seen = LinkedHashSet<String>()
        val unique = ArrayList<Card>()
        for (card in cards) {
            if (seen.add(card.id)) unique.add(card)
        }
        return unique.take(maxCards.coerceAtLeast(0)).map { it.id }.toSet()
    }

    fun uniqueLinkedCount(bots: List<Bot>, cards: List<Card>): Int {
        val linked = bots.flatMap { it.cardIds }.toSet()
        return cards.count { it.id in linked }
    }
}
