package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals("رسالت", BankCardHelper.detect("", "5041721205119325").name)
        assertEquals("عمومی", BankCardHelper.detect("unknown", "").name)
    }

    @Test fun mehrIranBinIsNotGeneric() {
        assertEquals("مهر ایران", BankCardHelper.detect("", "6063731313090012").name)
        assertEquals("مهر ایران", BankCardHelper.detect("مهر ایران", "").name)
        assertNotEquals("عمومی", BankCardHelper.detect("", "6063731313090012").name)
    }

    @Test fun mehrEqtesadIsSepahNotMehrIran() {
        assertEquals("سپه", BankCardHelper.detect("", "6393700000000000").name)
        assertEquals("سپه", BankCardHelper.detect("مهر اقتصاد", "").name)
    }

    @Test fun mergedBinsResolveToSuccessor() {
        assertEquals("سپه", BankCardHelper.detect("", "6395990000000000").name) // قوامین
        assertEquals("سپه", BankCardHelper.detect("", "6369490000000000").name) // حکمت
        assertEquals("سپه", BankCardHelper.detect("", "5058010000000000").name) // کوثر
        assertEquals("ملی", BankCardHelper.detect("", "5076770000000000").name) // نور
        assertEquals("سپه", BankCardHelper.detect("قوامین", "").name)
        assertEquals("ملی", BankCardHelper.detect("نور", "").name)
    }

    @Test fun majorBankBins() {
        assertEquals("اقتصاد نوین", BankCardHelper.detect("", "6274120000000000").name)
        assertEquals("ایران زمین", BankCardHelper.detect("", "5057850000000000").name)
        assertEquals("مسکن", BankCardHelper.detect("", "6280230000000000").name)
        assertEquals("پست بانک", BankCardHelper.detect("", "6277600000000000").name)
        assertEquals("شهر", BankCardHelper.detect("", "5028060000000000").name)
        assertEquals("شهر", BankCardHelper.detect("", "5047060000000000").name)
        assertEquals("دی", BankCardHelper.detect("", "5029380000000000").name)
        assertEquals("سینا", BankCardHelper.detect("", "6393460000000000").name)
        assertEquals("سرمایه", BankCardHelper.detect("", "6396070000000000").name)
        assertEquals("گردشگری", BankCardHelper.detect("", "5054160000000000").name)
        assertEquals("گردشگری", BankCardHelper.detect("", "5054260000000000").name)
        assertEquals("کارآفرین", BankCardHelper.detect("", "6274880000000000").name)
        assertEquals("کارآفرین", BankCardHelper.detect("", "5029100000000000").name)
        assertEquals("خاورمیانه", BankCardHelper.detect("", "5859470000000000").name)
        assertEquals("ملل", BankCardHelper.detect("", "6062560000000000").name)
        assertEquals("توسعه تعاون", BankCardHelper.detect("", "5029080000000000").name)
        assertEquals("توسعه صادرات", BankCardHelper.detect("", "6276480000000000").name)
        assertEquals("توسعه صادرات", BankCardHelper.detect("", "2071770000000000").name)
        assertEquals("صنعت و معدن", BankCardHelper.detect("", "6279610000000000").name)
        assertEquals("توسعه", BankCardHelper.detect("", "6281570000000000").name)
        assertEquals("پارسیان", BankCardHelper.detect("", "6391940000000000").name)
        assertEquals("آینده", BankCardHelper.detect("", "6362140000000000").name)
    }

    @Test fun toseeSaderatSenderIsNotSaderat() {
        assertEquals("توسعه صادرات", BankCardHelper.detect("توسعه صادرات", "").name)
        assertEquals("صادرات", BankCardHelper.detect("صادرات", "").name)
    }

    @Test fun overrideUsesManualName() {
        val auto = BankCardHelper.detect("", "6063731313090012", "")
        assertEquals("مهر ایران", auto.name)
        val custom = BankCardHelper.detect("", "6063731313090012", "حساب فروشگاه")
        assertEquals("حساب فروشگاه", custom.name)
        assertEquals(auto.color, custom.color)
        val named = BankCardHelper.detect("", "1111111111111111", "رسالت")
        assertEquals("رسالت", named.name)
        assertEquals(BankCardHelper.detect("", "5041720000000000").color, named.color)
    }

    @Test fun existingColorsUnchanged() {
        assertEquals(0xFF00897B.toInt(), BankCardHelper.detect("", "5041720000000000").color)
        assertEquals(0xFFC62828.toInt(), BankCardHelper.detect("", "6104330000000000").color)
        assertEquals(0xFFB71C1C.toInt(), BankCardHelper.detect("", "5892100000000000").color)
        assertEquals(0xFF6D4C41.toInt(), BankCardHelper.detect("", "6221060000000000").color)
        assertEquals(0xFF37474F.toInt(), BankCardHelper.GENERIC.color)
    }
}

class CardNumberFormatTest {
    @Test fun groupedShowsAllDigits() {
        val card = Card("id", "1111222233334444", "دارنده", "", "sender", "bot")
        assertEquals("1111 2222 3333 4444", card.grouped())
        assertFalse(card.grouped().contains("•"))
    }

    @Test fun bankOverrideRoundTrip() {
        val card = Card("id", "6063731313090012", "دارنده", "", "QMBank", "bot", "", "حساب فروشگاه")
        val back = Card.fromJson(card.toJson())
        assertEquals("حساب فروشگاه", back.bankOverride)
        assertEquals("حساب فروشگاه", BankCardHelper.detect(back.sender, back.number, back.bankOverride).name)
    }
}
