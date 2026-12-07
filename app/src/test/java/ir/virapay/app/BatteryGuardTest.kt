package ir.virapay.app

import org.junit.Assert.assertEquals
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
}
