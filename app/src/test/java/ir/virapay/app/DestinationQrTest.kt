package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationQrTest {
    private val secret = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"

    // SPEC §2.2 example payload
    private val example = """{"v":1,"t":"viracard-dest","kind":"bot","store":"B9QX","secret":"$secret","mac_len":8,"name":"فروشگاه تلگرام","api":"https://bot.example.com/deposit_api.php","token":"vbdep_0123456789abcdef0123456789abcdef","line":"500012345678"}"""

    private fun err(json: String): String = (DestinationQr.parse(json) as DestinationQr.Result.Error).messageFa

    @Test
    fun parsesSpecExample() {
        val r = DestinationQr.parse(example) as DestinationQr.Result.Ok
        val d = r.dest
        assertEquals("bot", d.kind)
        assertEquals("B9QX", d.store)
        assertEquals(secret, d.secret)
        assertEquals(8, d.macLen)
        assertEquals("فروشگاه تلگرام", d.name)
        assertEquals("https://bot.example.com/deposit_api.php", d.api)
        assertEquals("500012345678", d.linePrimary)
        assertEquals("https", d.deliver)      // VP1 stays off until the user turns it on
        assertFalse(d.vp1Enabled)
        assertEquals("ABCD…QRST", d.maskedSecret())
    }

    @Test
    fun optionalFieldsMayBeMissing() {
        val r = DestinationQr.parse("""{"v":1,"t":"viracard-dest","kind":"wc","store":"W7K2","secret":"$secret","mac_len":10}""")
        assertTrue(r is DestinationQr.Result.Ok)
        assertEquals(10, (r as DestinationQr.Result.Ok).dest.macLen)
    }

    @Test
    fun rejectsEveryBadField() {
        assertTrue(err(example.replace("\"v\":1", "\"v\":2")).contains("به‌روز"))
        assertTrue(DestinationQr.parse(example.replace("\"viracard-dest\"", "\"other\"")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("\"kind\":\"bot\"", "\"kind\":\"x\"")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("\"B9QX\"", "\"b9qx\"")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace(secret, secret.dropLast(1))) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace(secret, secret.dropLast(1) + "1")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("\"mac_len\":8", "\"mac_len\":6")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("https://bot", "http://bot")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("https://bot", "https://user@bot")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("vbdep_0123456789abcdef0123456789abcdef", "short")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("500012345678", "50-0012")) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse(example.replace("فروشگاه تلگرام", "x".repeat(41))) is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse("not json") is DestinationQr.Result.Error)
        assertTrue(DestinationQr.parse("") is DestinationQr.Result.Error)
        assertTrue(err(example.replace("vbdep_0123456789abcdef0123456789abcdef", "x".repeat(700))).contains("اندازه"))
    }

    @Test
    fun rotationAndConflicts() {
        val a = (DestinationQr.parse(example) as DestinationQr.Result.Ok).dest
        val rotated = a.copy(secret = "7QWERTYUIOPASDFGHJKLZXCVBNM234567QWERTYUIOPASDFGHJKL")
        assertEquals("new", DestinationQr.compare(a, null, emptyList()))
        assertEquals("same", DestinationQr.compare(a, a, emptyList()))
        assertEquals("rotate", DestinationQr.compare(rotated, a, emptyList()))
        assertEquals("conflict", DestinationQr.compare(rotated, null, listOf(a)))
    }

    @Test
    fun destinationJsonRoundTrip() {
        val a = (DestinationQr.parse(example) as DestinationQr.Result.Ok).dest.copy(deliver = "both", vp1Enabled = true, lineBackup = "30001234")
        assertEquals(a, Destination.fromJson(a.toJson()))
        assertEquals("https", Destination.fromJson(a.toJson().put("deliver", "weird")).deliver)
    }
}
