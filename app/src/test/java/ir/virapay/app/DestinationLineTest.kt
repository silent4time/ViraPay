package ir.virapay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationLineTest {
    @Test
    fun emptyOrNinePlusDigitsAreFine() {
        assertFalse(Destination.isShortPanelLine(""))
        assertFalse(Destination.isShortPanelLine("   "))
        assertFalse(Destination.isShortPanelLine("500012345"))          // 9
        assertFalse(Destination.isShortPanelLine("500012345678"))       // 12
        assertFalse(Destination.isShortPanelLine("20009166045821"))     // Faraz 14
        assertFalse(Destination.isShortPanelLine("200093365762901"))    // Faraz 15
        assertFalse(Destination.isShortPanelLine("+98 2000 9166 0458 21"))
    }

    @Test
    fun fewerThanNineDigitsWarnsIncludingPersianDigits() {
        assertTrue(Destination.isShortPanelLine("1234"))
        assertTrue(Destination.isShortPanelLine("12345678"))
        assertTrue(Destination.isShortPanelLine("700792"))
        assertTrue(Destination.isShortPanelLine("۱۲۳۴۵۶۷۸"))
        assertTrue(Destination.isShortPanelLine("+123 4567"))
        assertFalse(Destination.isShortPanelLine("123456789"))
    }
}
