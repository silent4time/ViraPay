package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class OfflineLicenseTest {
    private val device = "ab".repeat(32)
    private val exp = 1_893_456_000L

    @Test
    fun canonicalBytesMatchTheIssuer() {
        val raw = String(OfflineLicense.canonical(device, exp), Charsets.US_ASCII)
        assertEquals("""{"dev":"$device","exp":1893456000,"v":2}""", raw)
    }

    @Test
    fun aSignedTokenIsValidOnlyForThatDeviceAndUntilExp() {
        val keys = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val raw = OfflineLicense.canonical(device, exp)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keys.private)
        signer.update(raw)
        val token = b64(raw) + "." + b64(signer.sign())

        assertTrue(OfflineLicense.inspect(token, device, exp - 10, keys.public) is OfflineLicense.Inspect.Valid)
        assertEquals(
            "expired",
            (OfflineLicense.inspect(token, device, exp, keys.public) as OfflineLicense.Inspect.Rejected).code
        )
        assertEquals(
            "wrong_device",
            (OfflineLicense.inspect(token, "cd".repeat(32), exp - 10, keys.public) as OfflineLicense.Inspect.Rejected).code
        )
        assertEquals(
            "bad_signature",
            (OfflineLicense.inspect(token.dropLast(2) + "aa", device, exp - 10, keys.public) as OfflineLicense.Inspect.Rejected).code
        )
    }

    @Test
    fun backupTokenAndChannelRoundTrip() {
        assertEquals("", Bot.cleanUser("  "))
        assertEquals(null, Bot.cleanUser("a"))
        val token = "123456789:abcDEF_token-ok"
        val bot = Bot(
            id = "b",
            name = "فروش",
            kind = Bot.KIND_BOT,
            telegramUser = "ShopBot",
            baleUser = "ShopBaleBot",
            backupTelegram = token
        )
        val again = Bot.fromJson(bot.toJson())
        assertEquals("ShopBot", again.telegramUser)
        assertEquals("ShopBaleBot", again.baleUser)
        assertEquals("ربات تلگرام و بله", again.kindLabel())
        assertTrue(again.hasBackup())
    }

    private fun b64(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)
}
