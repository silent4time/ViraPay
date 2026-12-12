package ir.virapay.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoStartPolicyTest {

    private fun go(
        desired: Boolean = true, pending: Boolean = false, running: Boolean = false,
        license: Boolean = true, sms: Boolean = true, shop: Boolean = true
    ) = AutoStartPolicy.shouldStart(desired, pending, running, license, sms, shop)

    @Test
    fun startsAfterUpdateWhenTheUserLeftItOn() {
        assertTrue(go())
        assertTrue(go(desired = true, pending = true))
    }

    @Test
    fun pendingAfterUpdateAloneStillStarts() {
        // The flag was written right before the installer; it must be enough even if the other flag is lost.
        assertTrue(go(desired = false, pending = true))
    }

    @Test
    fun explicitStopStaysStopped() {
        assertFalse(go(desired = false, pending = false))
        assertFalse(go(desired = false, pending = false, license = true, sms = true, shop = true))
    }

    @Test
    fun alreadyRunningIsANoOp() {
        assertFalse(go(running = true))
        assertFalse(go(running = true, pending = true))
        assertFalse(go(running = true, desired = false, pending = true))
    }

    @Test
    fun missingLicenseSmsPermissionOrShopStaysStopped() {
        assertFalse(go(license = false))
        assertFalse(go(sms = false))
        assertFalse(go(shop = false))
        assertFalse(go(pending = true, license = false))
        assertFalse(go(pending = true, sms = false))
        assertFalse(go(pending = true, shop = false))
        assertFalse(go(license = false, sms = false, shop = false))
    }

    @Test
    fun allSixtyFourCombinationsFollowTheRule() {
        var starts = 0
        for (m in 0 until 64) {
            val d = m and 1 != 0
            val p = m and 2 != 0
            val r = m and 4 != 0
            val l = m and 8 != 0
            val s = m and 16 != 0
            val h = m and 32 != 0
            val expected = !r && (d || p) && l && s && h
            assertEquals("mask $m", expected, AutoStartPolicy.shouldStart(d, p, r, l, s, h))
            if (expected) starts++
        }
        // not running (32) x one of the two wishes (3 of 4) x the three requirements all true (1 of 8) = 3 of 64... counted below
        assertEquals(3, starts)
    }

    // ---- wiring audit: the pieces that must exist for the update -> auto-start chain ----

    private fun src(name: String): String {
        val f = File("src/main/java/ir/virapay/app/$name")
        return (if (f.exists()) f else File("app/src/main/java/ir/virapay/app/$name")).readText()
    }

    @Test
    fun updaterFlushesTheFlagsWithCommitBeforeTheInstaller() {
        val auto = src("AutoStart.kt")
        val mark = auto.substringAfter("fun markBeforeInstall").substringBefore("fun markStopped")
        assertTrue(mark.contains("KEY_DESIRED, true"))
        assertTrue(mark.contains("KEY_PENDING, true"))
        assertTrue(mark.contains(".commit()"))
        assertFalse(mark.contains(".apply()"))
        assertTrue(src("Updater.kt").contains("fun prepareAutoStartBeforeInstall"))
        val about = src("AboutActivity.kt")
        val launch = about.substringAfter("private fun launchInstaller").substringBefore("private fun faDigits")
        assertTrue(launch.indexOf("prepareAutoStartBeforeInstall") in 0 until launch.indexOf("installIntent"))
    }

    @Test
    fun explicitStopClearsBothFlags() {
        val auto = src("AutoStart.kt")
        val stop = auto.substringAfter("fun markStopped").substringBefore("fun onServiceStarted")
        assertTrue(stop.contains("KEY_DESIRED, false"))
        assertTrue(stop.contains("KEY_PENDING, false"))
        assertTrue(src("MainActivity.kt").substringAfter("private fun stopGateway").substringBefore("private fun hasSmsPermission")
            .contains("AutoStart.markStopped(this)"))
    }

    @Test
    fun receiversAndServiceUseThePolicy() {
        val rcv = src("AutoStartReceiver.kt")
        assertTrue(rcv.contains("ACTION_MY_PACKAGE_REPLACED"))
        assertTrue(rcv.contains("ACTION_BOOT_COMPLETED"))
        assertTrue(rcv.contains("AutoStart.tryStart"))
        assertTrue(src("SmsReceivedReceiver.kt").contains("AutoStart.tryStart"))
        assertTrue(src("AutoStart.kt").contains("AutoStartPolicy.shouldStart"))
        val svc = src("GatewayService.kt")
        assertTrue(svc.contains("AutoStart.onServiceStarted"))
        assertTrue(svc.contains("AutoStart.blocked"))
        val main = src("MainActivity.kt")
        assertTrue(main.contains("autoStartIfNeeded()"))
        assertTrue(main.substringAfter("override fun onResume").substringBefore("private fun refreshBatteryStatus").contains("autoStartIfNeeded()"))
    }

    @Test
    fun fallbackNotificationIsPersianAndNeverCarriesSecrets() {
        val strings = File(if (File("src/main/res/values/strings.xml").exists()) "src/main/res/values/strings.xml" else "app/src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("ویراپی به‌روزرسانی شد — برای فعال‌سازی درگاه ضربه بزنید"))
        val auto = src("AutoStart.kt")
        assertFalse(auto.contains("apiToken"))
        assertFalse(auto.contains("apiUrl"))
    }
}
