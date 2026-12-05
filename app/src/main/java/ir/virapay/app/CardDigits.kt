package ir.virapay.app

/** Digits that identify a card inside a bank SMS: its own last 4 and the optional account last 4. */
object CardDigits {
    fun identifiers(number: String, accountLast4: String): List<String> {
        val ids = mutableListOf<String>()
        val n = number.filter { it.isDigit() }
        if (n.length >= 4) ids.add(n.takeLast(4))
        val a = accountLast4.filter { it.isDigit() }
        if (a.length == 4 && a !in ids) ids.add(a)
        return ids
    }

    /**
     * True when the new account digits equal an identifier of another card of the same shop and the same
     * SMS sender: the app could not tell those two cards apart from an SMS.
     */
    fun conflicts(others: List<Card>, botId: String, sender: String, account: String): Boolean {
        val mine = listOf(account.filter { it.isDigit() })
        return others.any { c ->
            c.botRef == botId && c.sender.trim().equals(sender.trim(), ignoreCase = true) &&
                identifiers(c.number, c.accountLast4).any { it in mine }
        }
    }
}
