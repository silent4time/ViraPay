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
        val sha = "a".repeat(64)
        val json = githubRelease("v2.5.0", "ViraPay-2.5.0.apk", sha)
        val r = Updater.parseRelease(json, pro = false)!!
        assertEquals("2.5.0", r.version)
        assertTrue(r.apkUrl.startsWith("https://github.com/silent4time/ViraPay-releases/releases/download/v2.5.0/"))
        assertEquals(123L, r.apkSize)
        assertEquals(sha, r.sha256)
        assertTrue(SemVer.isNewer(r.version, "2.4.9"))
        assertFalse(SemVer.isNewer(r.version, "2.5.0"))
        assertEquals(null, Updater.parseRelease(json.replace("\"prerelease\":false", "\"prerelease\":true"), pro = false))
        assertEquals(null, Updater.parseRelease(json.replace("ViraPay-2.5.0.apk", "evil.apk"), pro = false))
        assertEquals(null, Updater.parseRelease(json.replace("https://github.com/silent4time/ViraPay-releases/releases/download/", "https://evil.com/"), pro = false))
        assertEquals(null, Updater.parseRelease(json.replace("\"v2.5.0\"", "\"latest\""), pro = false))
        val pro = Updater.parseRelease(githubRelease("v2.5.0", "ViraPayPro-2.5.0.zip", sha), pro = true)
        assertEquals("ViraPayPro-2.5.0.zip", pro!!.apkUrl.substringAfterLast('/'))
        assertEquals(null, Updater.parseRelease(githubRelease("v2.5.0", "ViraPayPro-2.5.0.zip", sha), pro = false))
    }

    private fun githubRelease(tag: String, asset: String, sha: String) = """
        {"tag_name":"$tag","draft":false,"prerelease":false,"body":"x","assets":[
          {"name":"$asset","size":123,"digest":"sha256:$sha",
           "browser_download_url":"https://github.com/silent4time/ViraPay-releases/releases/download/$tag/$asset"}]}
    """.trimIndent()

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
        assertEquals("https://api.github.com/repos/silent4time/ViraPay-releases/releases/latest", Updater.apiUrl)
        assertFalse(AppConfig.isUsableServerUrl("https://UPDATE-HOST.invalid"))
    }

    @Test fun lookalikeHostRefused() {
        val json = """{"tag_name":"v2.0.3","draft":false,"prerelease":false,"assets":[
          {"name":"ViraPay-2.0.3.apk","size":1,
           "browser_download_url":"https://github.com/silent4time/ViraPay-releases.evil/releases/download/v2.0.3/ViraPay-2.0.3.apk"}]}"""
        assertEquals(null, Updater.parseRelease(json, pro = false))
    }
}
