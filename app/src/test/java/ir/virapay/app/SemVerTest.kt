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
        val json = """{"tag_name":"v1.9.8","draft":false,"prerelease":false,"body":"x","html_url":"h",
          "assets":[{"name":"other.zip","browser_download_url":"z","size":1},
                    {"name":"ViraPay-1.9.8.apk","browser_download_url":"u","size":123,
                     "digest":"sha256:ABCDEF"}]}"""
        val r = Updater.parseRelease(json)!!
        assertEquals("1.9.8", r.version)
        assertEquals("u", r.apkUrl)
        assertEquals(123L, r.apkSize)
        assertEquals("abcdef", r.sha256)
        assertEquals(null, Updater.parseRelease(json.replace("\"draft\":false", "\"draft\":true")))
        assertEquals(null, Updater.parseRelease(json.replace("\"prerelease\":false", "\"prerelease\":true")))
    }
    @Test fun privateAssetUsesApiUrl() {
        val json = """{"tag_name":"v2.0.1","draft":false,"prerelease":false,"body":"","html_url":"h",
          "assets":[{"name":"ViraPay-2.0.1.apk",
            "url":"https://api.github.com/repos/silent4time/ViraPay/releases/assets/9",
            "browser_download_url":"https://github.com/silent4time/ViraPay/releases/download/v2.0.1/ViraPay-2.0.1.apk",
            "size":10,"digest":"sha256:aa"}]}"""
        val r = Updater.parseRelease(json)!!
        assertEquals("https://api.github.com/repos/silent4time/ViraPay/releases/assets/9", r.apkUrl)
    }
    @Test fun tokenStaysOffTheFileHost() {
        assertEquals(null, Updater.authorizationValue(""))
        assertEquals(null, Updater.authorizationValue("bad token"))
        assertEquals("Bearer abc", Updater.authorizationValue(" abc "))
        assertTrue(Updater.hostAllowsAuth("api.github.com"))
        assertTrue(Updater.hostAllowsAuth("github.com"))
        assertFalse(Updater.hostAllowsAuth("objects.githubusercontent.com"))
        assertFalse(Updater.hostAllowsAuth("release-assets.githubusercontent.com"))
        assertEquals(
            "https://objects.githubusercontent.com/a",
            Updater.nextUrl("https://api.github.com/repos/silent4time/ViraPay/releases/assets/9", "https://objects.githubusercontent.com/a")
        )
    }
}
