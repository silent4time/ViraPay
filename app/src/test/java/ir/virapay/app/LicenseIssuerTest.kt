package ir.virapay.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LicenseIssuerTest {

    @Test
    fun pemAndBase64BodyParseToTheSameKeyAndMatchThatPublicKey() {
        val keys = ec()
        val body = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(keys.private.encoded)
        val pem = "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
        val compact = Base64.getEncoder().encodeToString(keys.private.encoded)
        assertArrayEquals(LicenseIssuer.parsePrivate(pem), LicenseIssuer.parsePrivate(compact))
        assertTrue(LicenseIssuer.matches(pem, keys.public))
        assertTrue(LicenseIssuer.matches(compact, keys.public))
    }

    @Test
    fun aDifferentPublicKeyOrGarbageIsRejected() {
        val keys = ec()
        val other = ec()
        val compact = Base64.getEncoder().encodeToString(keys.private.encoded)
        assertFalse(LicenseIssuer.matches(compact, other.public))
        assertFalse(LicenseIssuer.matchesEmbedded(compact))
        assertFalse(LicenseIssuer.matchesEmbedded("not-a-key"))
        assertNull(LicenseIssuer.parsePrivate(""))
        assertFalse(LicenseIssuer.matchesEmbedded(""))
    }

    @Test
    fun theSigningKeyIsNotCompiledIntoTheBuild() {
        assertEquals("", BuildConfig.LICENSE_SIGNING_KEY)
    }

    private fun ec() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
}
