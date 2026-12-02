package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BankCardHelperTest {
    @Test fun ansarNameAndBinAreSepah() {
        assertEquals("سپه", BankCardHelper.detect("Ansar", "").name)
        assertEquals("سپه", BankCardHelper.detect("انصار", "").name)
        assertEquals("سپه", BankCardHelper.detect("", "6273810000000000").name)
        assertEquals("سپه", BankCardHelper.detect("Sepah", "").name)
        assertEquals("سپه", BankCardHelper.detect("", "5892100000000000").name)
    }

    @Test fun noSeparateAnsarBank() {
        val names = listOf(
            BankCardHelper.detect("انصار", "").name,
            BankCardHelper.detect("ansar", "").name,
            BankCardHelper.detect("", "6273810000000000").name,
        )
        assertFalse(names.any { it.contains("انصار") })
    }

    @Test fun otherBanksStayDistinct() {
        assertEquals("ملت", BankCardHelper.detect("Mellat", "").name)
        assertEquals("ملی", BankCardHelper.detect("", "6037990000000000").name)
        assertEquals("رسالت", BankCardHelper.detect("ResalatBank", "").name)
        assertEquals("عمومی", BankCardHelper.detect("unknown", "").name)
    }
}

class CardNumberFormatTest {
    @Test fun groupedShowsAllDigits() {
        val card = Card("id", "1111222233334444", "دارنده", "", "sender", "bot")
        assertEquals("1111 2222 3333 4444", card.grouped())
        assertFalse(card.grouped().contains("•"))
    }
}
