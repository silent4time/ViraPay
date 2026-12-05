package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryGuardTest {

    @Test
    fun familyOfKnownMakers() {
        assertEquals("xiaomi", BatteryGuard.familyOf("Xiaomi", "Redmi", "2201117TG"))
        assertEquals("xiaomi", BatteryGuard.familyOf("POCO", "POCO", "M5"))
        assertEquals("huawei", BatteryGuard.familyOf("HUAWEI", "HUAWEI", "ANE-LX1"))
        assertEquals("huawei", BatteryGuard.familyOf("HONOR", "HONOR", "ANY-LX3"))
        assertEquals("oppo", BatteryGuard.familyOf("OPPO", "OPPO", "CPH2269"))
        assertEquals("oppo", BatteryGuard.familyOf("realme", "realme", "RMX3085"))
        assertEquals("oppo", BatteryGuard.familyOf("OnePlus", "OnePlus", "IN2023"))
        assertEquals("vivo", BatteryGuard.familyOf("vivo", "vivo", "V2027"))
        assertEquals("vivo", BatteryGuard.familyOf("iQOO", "iQOO", "I2012"))
        assertEquals("samsung", BatteryGuard.familyOf("samsung", "samsung", "SM-A525F"))
        assertNull(BatteryGuard.familyOf("Google", "google", "Pixel 8"))
        assertNull(BatteryGuard.familyOf("", "", ""))
    }

    @Test
    fun oemSpecsExistOnlyForKnownFamilies() {
        for (family in listOf("xiaomi", "huawei", "oppo", "vivo", "samsung")) {
            val specs = BatteryGuard.oemSpecsFor(family)
            assertTrue(family, specs.isNotEmpty())
            assertTrue(family, specs.all { it.packageName.isNotBlank() })
        }
        assertTrue(BatteryGuard.oemSpecsFor(null).isEmpty())
        assertTrue(BatteryGuard.oemSpecsFor("google").isEmpty())
    }

    @Test
    fun xiaomiSpecsIncludeAutostartAction() {
        val specs = BatteryGuard.oemSpecsFor("xiaomi")
        assertTrue(specs.any { it.className?.contains("AutoStart") == true })
        assertTrue(specs.any { it.action == "miui.intent.action.OP_AUTO_START" })
    }

    private fun snap(
        ignoring: Boolean,
        bgRestricted: Boolean = false,
        family: String? = null,
        oemConfirmed: Boolean = false
    ) = BatteryGuard.Snapshot(ignoring, bgRestricted, family, oemConfirmed)

    @Test
    fun hardWarningOnlyUsesReadableSystemFlags() {
        val restricted = snap(ignoring = false)
        assertTrue(restricted.hardRestricted)
        assertEquals(BatteryGuard.Level.RESTRICTED, restricted.level)
        assertTrue(restricted.shouldPromptOnStart)
        assertFalse(restricted.fullyOk)

        val bg = snap(ignoring = true, bgRestricted = true)
        assertTrue(bg.hardRestricted)
        assertEquals(BatteryGuard.Level.RESTRICTED, bg.level)
        assertTrue(bg.shouldPromptOnStart)

        val ok = snap(ignoring = true, bgRestricted = false)
        assertFalse(ok.hardRestricted)
        assertEquals(BatteryGuard.Level.OK, ok.level)
        assertFalse(ok.shouldPromptOnStart)
        assertTrue(ok.fullyOk)
    }

    @Test
    fun oemAutostartIsPendingUntilConfirmedAndIsNotAHardWarning() {
        val pending = snap(ignoring = true, family = "xiaomi", oemConfirmed = false)
        assertFalse(pending.hardRestricted)
        assertFalse(pending.shouldPromptOnStart)
        assertTrue(pending.shouldAskOemConfirm)
        assertEquals(BatteryGuard.Level.OEM_PENDING, pending.level)
        assertFalse(pending.fullyOk)
        assertEquals(R.string.battery_oem_pending, BatteryGuard.statusLabelRes(pending))
        assertEquals(R.color.vp_gold, BatteryGuard.statusColorRes(pending))

        val confirmed = pending.copy(oemConfirmed = true)
        assertEquals(BatteryGuard.Level.OK, confirmed.level)
        assertTrue(confirmed.fullyOk)
        assertFalse(confirmed.shouldAskOemConfirm)
        assertEquals(R.string.battery_unrestricted, BatteryGuard.statusLabelRes(confirmed))
        assertEquals(R.color.vp_success, BatteryGuard.statusColorRes(confirmed))
    }

    @Test
    fun noOemFamilyDoesNotStayPending() {
        val none = snap(ignoring = true, family = null, oemConfirmed = false)
        assertEquals(BatteryGuard.Level.OK, none.level)
        assertTrue(none.fullyOk)
        assertFalse(none.shouldAskOemConfirm)
    }

    @Test
    fun hardRestrictionWinsOverUnconfirmedOem() {
        val both = snap(ignoring = false, family = "huawei", oemConfirmed = false)
        assertEquals(BatteryGuard.Level.RESTRICTED, both.level)
        assertTrue(both.shouldPromptOnStart)
        assertFalse(both.shouldAskOemConfirm) // confirm only after the readable limits are clear
        assertEquals(R.string.battery_restricted, BatteryGuard.statusLabelRes(both))
        assertEquals(R.color.vp_error, BatteryGuard.statusColorRes(both))
    }
}
