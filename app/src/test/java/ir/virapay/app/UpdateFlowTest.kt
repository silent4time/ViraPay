package ir.virapay.app

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateFlowTest {
    @Test
    fun an_older_install_is_offered_the_public_release() {
        val json = """{"tag_name":"v2.5.0","draft":false,"prerelease":false,"assets":[
          {"name":"ViraPay-2.5.0.apk","size":10,"digest":"sha256:${"ab".repeat(32)}",
           "browser_download_url":"https://github.com/silent4time/ViraPay-releases/releases/download/v2.5.0/ViraPay-2.5.0.apk"}]}"""
        val release = Updater.parseRelease(json, pro = false)
        assertNotNull(release)
        assertTrue(SemVer.isNewer(release!!.version, "2.4.1"))
        assertTrue(SemVer.isNewer(release.version, "2.5.0-beta29"))
        assertFalse(SemVer.isNewer(release.version, "2.5.0"))
    }

    @Test
    fun cert_pin_rejects_a_different_certificate() {
        assertTrue(Updater.pinnedCert(Updater.PINNED_CERT_SHA256))
        assertFalse(Updater.pinnedCert("b".repeat(64)))
        val junk = File.createTempFile("not-an-apk", ".apk")
        junk.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(Updater.apkCertSha256(junk))
        junk.delete()
    }

    @Test
    fun wrong_zip_password_does_not_yield_an_apk() {
        val dir = File.createTempFile("zip", "dir")
        dir.delete()
        dir.mkdirs()
        val apk = File(dir, "ViraPayPro-2.5.0.apk")
        apk.writeBytes("not-a-real-apk".toByteArray())
        val zip = File(dir, "ViraPayPro-2.5.0.zip")
        val params = ZipParameters()
        params.encryptionMethod = EncryptionMethod.AES
        params.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        params.isEncryptFiles = true
        ZipFile(zip, "correct-pass".toCharArray()).addFile(apk, params)
        val out = File(dir, "out").apply { mkdirs() }
        var failed = false
        try {
            Updater.unzip(zip, "wrong-pass", out)
        } catch (e: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertTrue(out.listFiles().orEmpty().none { it.name.endsWith(".apk") })
        val opened = Updater.unzip(zip, "correct-pass", File(dir, "ok").apply { mkdirs() })
        assertEquals("not-a-real-apk", opened.readText())
        dir.deleteRecursively()
    }
}
