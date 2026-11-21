package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {
    @Test fun normalize() {
        assertEquals("1.9.7", SemVer.normalize("v1.9.7"))
        assertEquals("1.9.7", SemVer.normalize(" V1.9.7 "))
    }
    @Test fun compare() {
        assertTrue(SemVer.compare("1.9.7", "1.9.6") > 0)
        assertTrue(SemVer.compare("1.10.0", "1.9.9") > 0)
        assertEquals(0, SemVer.compare("v1.9", "1.9.0"))
        assertTrue(SemVer.compare("2.0.0-beta", "2.0.0") < 0)
        assertTrue(SemVer.compare("1.9.6", "1.9.7") < 0)
    }
    @Test fun isNewer() {
        assertTrue(SemVer.isNewer("v1.9.8", "1.9.7"))
        assertFalse(SemVer.isNewer("v1.9.7", "1.9.7"))
        assertFalse(SemVer.isNewer("v1.9.5", "1.9.7"))
        assertFalse(SemVer.isNewer("latest", "1.9.7"))
    }
    @Test fun releaseParse() {
        val base = "https://lic.example.ir"
        val sha = "a".repeat(64)
        val json = """{"ok":true,"version":"1.9.9","body":"x","name":"ViraPay-1.9.9.apk","size":123,
          "sha256":"${sha.uppercase()}","expires":1700000000,"url":"/update/download?t=abc.def"}"""
        val r = Updater.parseRelease(json, base)!!
        assertEquals("1.9.9", r.version)
        assertEquals("$base/update/download?t=abc.def", r.apkUrl)
        assertEquals(123L, r.apkSize)
        assertEquals(sha, r.sha256)
        assertEquals(1700000000L, r.expires)
        assertEquals(null, Updater.parseRelease(json.replace("\"ok\":true", "\"ok\":false"), base))
        assertEquals(null, Updater.parseRelease(json.replace("ViraPay-1.9.9.apk", "evil.apk"), base))
        // a link to any other host is refused
        assertEquals(null, Updater.parseRelease(json.replace("/update/download", "https://evil.com/x"), base))
        assertEquals(null, Updater.parseRelease(json.replace("\"1.9.9\"", "\"latest\""), base))
    }

    @Test fun statusMapping() {
        assertEquals(Updater.Status.LICENSE_REQUIRED, Updater.statusFor(403, "license_required"))
        assertEquals(Updater.Status.RATE_LIMITED, Updater.statusFor(429, "rate_limited"))
        assertEquals(Updater.Status.NO_RELEASE, Updater.statusFor(404, "no_release"))
        assertEquals(Updater.Status.NOT_ACCESSIBLE, Updater.statusFor(503, "not_configured"))
        assertEquals(Updater.Status.NETWORK_ERROR, Updater.statusFor(502, "upstream"))
    }

    @Test fun serverUrlAndKey() {
        assertFalse(AppConfig.isUsableServerUrl("https://license.example.com"))
        assertFalse(AppConfig.isUsableServerUrl("http://any.invalid"))
        assertFalse(AppConfig.isUsableServerUrl(""))
        assertTrue(AppConfig.isUsableServerUrl("https://updates.invalid"))
        assertFalse(AppConfig.isUsablePublicKey("REPLACE_WITH_BASE64_X509_PUBLIC_KEY"))
        assertFalse(AppConfig.isUsablePublicKey("short"))
        assertTrue(AppConfig.isUsablePublicKey("A".repeat(88) + "=="))
    }

    @Test fun productionServerAndKeyConfigured() {
        assertEquals("https://virapay.silentping.site", BuildConfig.LICENSE_SERVER_URL)
        assertTrue(AppConfig.licenseServerConfigured())
        assertTrue(AppConfig.licensePublicKeyConfigured())
        assertEquals("https://virapay.silentping.site/update/latest", Updater.apiUrl)
        assertFalse(AppConfig.isUsableServerUrl("https://UPDATE-HOST.invalid"))
    }

    @Test fun lookalikeHostRefused() {
        val base = "https://updates.invalid"
        val json = """{"ok":true,"version":"2.0.3","name":"ViraPay-2.0.3.apk","size":1,
          "url":"https://updates.invalid.evil.com/update/download?t=a"}"""
        assertEquals(null, Updater.parseRelease(json, base))
    }
}
