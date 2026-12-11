package ir.virapay.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrImageDecoderTest {

    private class Img(val w: Int, val h: Int, val px: IntArray)

    /** Black modules on white, with a [margin]-pixel white border added around the symbol; [scale] pixels per module. */
    private fun qr(text: String, scale: Int = 6, margin: Int = 0, inverted: Boolean = false, pad: Int = 0, level: ErrorCorrectionLevel = ErrorCorrectionLevel.M): Img {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to margin,
            EncodeHintType.ERROR_CORRECTION to level
        )
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val w = m.width * scale + pad * 2
        val h = m.height * scale + pad * 2
        val dark = if (inverted) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val light = if (inverted) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val px = IntArray(w * h) { light }
        for (y in 0 until m.height) for (x in 0 until m.width) {
            if (!m.get(x, y)) continue
            for (dy in 0 until scale) for (dx in 0 until scale) px[(y * scale + dy + pad) * w + x * scale + dx + pad] = dark
        }
        return Img(w, h, px)
    }

    private fun decode(i: Img) = QrImageDecoder.decodePixels(i.w, i.h, i.px)

    private val hookJson = """{"v":1,"t":"virapay-hook","kind":"bot","name":"فروشگاه رباتی","api":"https://bot.example.com/virapay/hook","token":"tok-0123456789abcdef"}"""

    @Test
    fun decodesANormalQr() {
        assertEquals("https://example.com/a?b=1", decode(qr("https://example.com/a?b=1")))
    }

    @Test
    fun decodesAnInvertedDarkModeQr() {
        assertEquals("hello-virapay", decode(qr("hello-virapay", inverted = true, margin = 4)))
    }

    @Test
    fun decodesWithQuietZoneAndPadding() {
        assertEquals("with padding", decode(qr("with padding", margin = 4, pad = 80)))
        assertEquals("tiny quiet zone", decode(qr("tiny quiet zone", margin = 1, pad = 30)))
    }

    @Test
    fun decodesPersianUtf8HookPayloadAndTheParserAcceptsIt() {
        val text = decode(qr(hookJson, scale = 5, margin = 4))
        assertEquals(hookJson, text)
        val r = WebhookQr.parse(text)
        assertTrue(r is WebhookQr.Result.Ok)
        assertEquals("فروشگاه رباتی", (r as WebhookQr.Result.Ok).hook.name)
    }

    @Test
    fun decodesAHookWrittenOnADarkBackground() {
        assertEquals(hookJson, decode(qr(hookJson, scale = 5, margin = 4, inverted = true, pad = 20)))
    }

    @Test
    fun blankAndNonQrImagesGiveNull() {
        assertNull(decode(Img(300, 300, IntArray(300 * 300) { 0xFFFFFFFF.toInt() })))
        assertNull(decode(Img(300, 300, IntArray(300 * 300) { 0xFF000000.toInt() })))
        val noise = java.util.Random(7)
        assertNull(decode(Img(200, 200, IntArray(200 * 200) { if (noise.nextBoolean()) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() })))
        val stripes = IntArray(240 * 240) { if ((it % 240) / 12 % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        assertNull(decode(Img(240, 240, stripes)))
    }

    @Test
    fun badInputNeverThrows() {
        assertNull(QrImageDecoder.decodePixels(0, 0, IntArray(0)))
        assertNull(QrImageDecoder.decodePixels(10, 10, IntArray(5)))
        assertNull(QrImageDecoder.decodePixels(-1, 5, IntArray(5)))
    }

    @Test
    fun sampleSizeKeepsBigPhotosSmall() {
        assertEquals(1, QrImageDecoder.sampleSizeFor(800, 600))
        assertEquals(1, QrImageDecoder.sampleSizeFor(1600, 1200))
        assertEquals(2, QrImageDecoder.sampleSizeFor(3000, 2000))
        assertEquals(4, QrImageDecoder.sampleSizeFor(4000, 3000))
        assertEquals(8, QrImageDecoder.sampleSizeFor(12000, 9000))
        for ((w, h) in listOf(4032 to 3024, 6000 to 8000, 1601 to 10, 100000 to 10)) {
            val s = QrImageDecoder.sampleSizeFor(w, h)
            assertTrue("$w x $h -> $s", maxOf(w, h) / s <= QrImageDecoder.MAX_SIDE + 1)
        }
    }

    // ---- manifest and call-site audit (the scanner must follow the phone and be the only scanner) ----

    private fun srcFile(path: String): File {
        val f = File(path)
        return if (f.exists()) f else File("app/$path")
    }

    @Test
    fun manifestDeclaresOurScannerFollowingThePhone() {
        val manifest = srcFile("src/main/AndroidManifest.xml").readText()
        val block = Regex("<activity\\s[^>]*android:name=\"\\.QrScanActivity\"[^>]*/?>", RegexOption.DOT_MATCHES_ALL).find(manifest)
        assertNotNull("QrScanActivity must be declared", block)
        assertTrue(block!!.value.contains("android:screenOrientation=\"user\""))
        assertFalse(block.value.contains("landscape", ignoreCase = true))
        assertFalse(block.value.contains("sensorLandscape", ignoreCase = true))
        // The library's landscape-forced scanner is removed from the merged manifest.
        assertTrue(manifest.contains("com.journeyapps.barcodescanner.CaptureActivity"))
        assertTrue(Regex("CaptureActivity\"\\s+tools:node=\"remove\"").containsMatchIn(manifest))
        assertFalse(Regex("screenOrientation=\"[a-zA-Z]*[lL]andscape").containsMatchIn(manifest))
    }

    @Test
    fun everyScanButtonUsesQrScanActivityAndTheOrientationIsNotLocked() {
        val dir = srcFile("src/main/java/ir/virapay/app")
        val files = dir.listFiles { f -> f.extension == "kt" }!!.toList()
        assertTrue(files.isNotEmpty())
        val launches = files.filter { it.readText().contains("scanLauncher.launch") }
        assertTrue("BotsActivity has the scan buttons", launches.any { it.name == "BotsActivity.kt" })
        for (f in files) {
            val t = f.readText()
            if (f.name != "QrScanActivity.kt") {
                assertFalse("${f.name} builds its own ScanOptions", t.contains("ScanOptions()"))
                assertFalse("${f.name} uses the stock CaptureActivity", Regex("(?<![A-Za-z])CaptureActivity").containsMatchIn(t.replace("QrScanActivity", "")))
                assertFalse("${f.name} uses IntentIntegrator", t.contains("IntentIntegrator"))
            }
        }
        for (f in launches) {
            val t = f.readText()
            val calls = Regex("scanLauncher\\.launch\\(([^\\n]*)").findAll(t).toList()
            assertTrue(calls.isNotEmpty())
            for (c in calls) assertTrue(c.value, c.groupValues[1].contains("QrScanActivity.options("))
        }
        val scan = File(dir, "QrScanActivity.kt").readText()
        assertTrue(scan.contains(".setOrientationLocked(false)"))
        assertTrue(scan.contains(".setCaptureActivity(QrScanActivity::class.java)"))
        assertTrue(scan.contains("GetContent()"))
        assertTrue(scan.contains("\"image/*\""))
    }

    @Test
    fun scannerLayoutsHaveTheGalleryButtonInPortraitAndLandscape() {
        for (p in listOf("src/main/res/layout/activity_qr_scan.xml", "src/main/res/layout-land/activity_qr_scan.xml")) {
            val x = srcFile(p).readText()
            assertTrue(p, x.contains("@+id/btnGallery"))
            assertTrue(p, x.contains("@+id/btnClose"))
            assertTrue(p, x.contains("@+id/zxing_barcode_scanner"))
            assertTrue(p, x.contains("@string/qr_gallery_button"))
        }
        val strings = srcFile("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("انتخاب از گالری"))
        assertTrue(strings.contains("بارکد QR در این تصویر پیدا نشد"))
    }
}
