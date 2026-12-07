package ir.virapay.app

/** Digits that identify a card inside a bank SMS: its own last 4 and the account number's last 4. */
object CardDigits {
    private val accountSeparators = setOf(
        '.', ',', '/', '-', '–', '—', '_', ' ', '\t', '\u00A0', '،'
    )

    fun accountDigits(account: String): String = Digits.only(account)

    /** Empty is allowed. Otherwise only digits and the separators banks print in an account number. */
    fun isAccountFormat(raw: String): Boolean {
        if (raw.isBlank()) return true
        val text = Digits.normalize(raw)
        return text.all { it.isDigit() || it in accountSeparators }
    }

    fun identifiers(number: String, account: String): List<String> {
        val ids = ArrayList<String>()
        val pan = Digits.only(number)
        if (pan.length >= 4) ids.add(pan.takeLast(4))
        val acc = accountDigits(account)
        if (acc.length >= 4) {
            val last = acc.takeLast(4)
            if (last !in ids) ids.add(last)
        }
        return ids
    }

    fun conflicts(others: List<Card>, botId: String, sender: String, account: String): Boolean {
        val mine = accountDigits(account)
        if (mine.isEmpty()) return false
        return others.any { card ->
            card.botRef == botId &&
                card.sender.trim().equals(sender.trim(), ignoreCase = true) &&
                conflictsWith(mine, card)
        }
    }

    fun conflicts(others: List<Card>, sender: String, account: String): Boolean {
        val mine = accountDigits(account)
        if (mine.isEmpty()) return false
        return others.any { card ->
            card.sender.trim().equals(sender.trim(), ignoreCase = true) &&
                conflictsWith(mine, card)
        }
    }

    private fun conflictsWith(mine: String, other: Card): Boolean {
        val accountDigits = accountDigits(other.accountNumber)
        if (accountDigits.isNotEmpty() && accountDigits == mine) return true
        if (accountDigits.isNotEmpty()) {
            val shorter = if (mine.length <= accountDigits.length) mine else accountDigits
            val longer = if (mine.length <= accountDigits.length) accountDigits else mine
            if (shorter.length <= 4 && longer.endsWith(shorter) && shorter != longer) return true
        }
        if (mine.length == 4) {
            val panLast = Digits.only(other.number).takeLast(4)
            if (panLast.length == 4 && mine == panLast) return true
            if (accountDigits.length >= 4 && mine == accountDigits.takeLast(4)) return true
        }
        return false
    }
}
