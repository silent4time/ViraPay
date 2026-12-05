package ir.virapay.app

/** Digits that identify a card inside a bank SMS: its own last 4 and the optional account last 4. */
object CardDigits {
    private val accountSeparators = setOf('.', ',', '/', '-', '–', '—', '_', ' ', '\t', '\u00A0', '٫')

    fun accountDigits(account: String): String = Digits.only(account)

    /** True when every character (after Persian/Arabic digit mapping) is a digit or a allowed separator. */
    fun isAccountFormat(raw: String): Boolean {
        if (raw.isBlank()) return true
        return Digits.normalize(raw).all { it.isDigit() || it in accountSeparators }
    }

    fun identifiers(number: String, account: String): List<String> {
        val ids = mutableListOf<String>()
        val n = Digits.only(number)
        if (n.length >= 4) ids.add(n.takeLast(4))
        val a = accountDigits(account)
        if (a.length >= 4) {
            val last = a.takeLast(4)
            if (last !in ids) ids.add(last)
        }
        return ids
    }

    /**
     * True when the new account cannot be told apart from another card of the same shop and SMS sender.
     * Same normalized digits (ignoring separators) conflict. A legacy last-4 also conflicts with a
     * longer account that ends with it. Two longer accounts that only share a last-4 do not, because
     * a printed prefix (مثل 4047…2001) can tell them apart.
     */
    fun conflicts(others: List<Card>, botId: String, sender: String, account: String): Boolean {
        val mine = accountDigits(account)
        if (mine.isEmpty()) return false
        return others.any { c ->
            c.botRef == botId && c.sender.trim().equals(sender.trim(), ignoreCase = true) &&
                conflictsWith(mine, c)
        }
    }

    /**
     * Beta8: cards are shared by shops and the engine routes an SMS across ALL cards of its sender,
     * so the account must be distinguishable from every other card of the same sender.
     */
    fun conflicts(others: List<Card>, sender: String, account: String): Boolean {
        val mine = accountDigits(account)
        if (mine.isEmpty()) return false
        return others.any { c -> c.sender.trim().equals(sender.trim(), ignoreCase = true) && conflictsWith(mine, c) }
    }

    private fun conflictsWith(mine: String, other: Card): Boolean {
        val theirs = accountDigits(other.accountNumber)
        if (theirs.isNotEmpty() && theirs == mine) return true
        if (theirs.isNotEmpty()) {
            val shorter = if (mine.length <= theirs.length) mine else theirs
            val longer = if (mine.length <= theirs.length) theirs else mine
            if (shorter.length <= 4 && longer.endsWith(shorter) && shorter != longer) return true
        }
        if (mine.length == 4) {
            val panLast = Digits.only(other.number).takeLast(4)
            if (panLast.length == 4 && mine == panLast) return true
            if (theirs.length >= 4 && mine == theirs.takeLast(4)) return true
        }
        return false
    }
}
