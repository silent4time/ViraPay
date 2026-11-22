package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseFormatTest {
    @Test fun masksMiddleOfStandardKey() {
        assertEquals("CB37-••••-••••-A4B2", LicenseFormat.maskKey("CB37-1F2E-9D0C-A4B2"))
    }

    @Test fun normalizesCaseAndSpaces() {
        assertEquals("CB37-••••-••••-A4B2", LicenseFormat.maskKey("  cb37-1f2e-9d0c-a4b2 "))
    }

    @Test fun middleCharactersNeverLeak() {
        val masked = LicenseFormat.maskKey("AAAA-1234-5678-ZZZZ")
        listOf('1', '2', '3', '4', '5', '6', '7', '8').forEach { assertFalse(masked.contains(it)) }
        assertEquals(19, masked.length)
    }

    @Test fun shortOrEmptyInputFullyMasked() {
        assertEquals("••••-••••", LicenseFormat.maskKey("ABCD-EFGH"))
        assertEquals("", LicenseFormat.maskKey("   "))
        assertEquals("ABCD••••WXYZ", LicenseFormat.maskKey("ABCDEFGHWXYZ"))
    }

    @Test fun ltrIsolation() {
        val s = LicenseFormat.ltr("b2c4d5e6f7a8b9c0")
        assertTrue(s.startsWith("\u2066") && s.endsWith("\u2069"))
        assertEquals("b2c4d5e6f7a8b9c0", s.substring(1, s.length - 1))
    }
}
