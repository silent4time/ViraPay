package ir.virapay.app

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** Signs an offline license on the Pro phone. The ordinary app checks it. No server. */
object LicenseIssuer {

    fun issue(device: String, months: Int, privateKeyText: String, startSec: Long = 0L): String? {
        val dev = device.trim().lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
        if (dev.length != 64 || months <= 0) return null
        val pk = parsePrivate(privateKeyText) ?: return null
        val now = System.currentTimeMillis() / 1000L
        val start = if (startSec > now) startSec else now
        val exp = start + months * 30L * 86400L
        val raw = OfflineLicense.canonical(dev, exp)
        val token = try {
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pk))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(key)
            sig.update(raw)
            b64u(raw) + "." + b64u(sig.sign())
        } catch (e: Exception) {
            return null
        }
        val pub = publicKey() ?: return null
        val ok = OfflineLicense.inspect(token, dev, System.currentTimeMillis() / 1000L, pub)
        return if (ok is OfflineLicense.Inspect.Valid) token else null
    }

    fun parsePrivate(text: String): ByteArray? {
        val body = text.trim()
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")
        if (body.isEmpty()) return null
        return try {
            Base64.decode(body, Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
    }

    /** True when this private key signs a license the embedded public key accepts. */
    fun matchesEmbedded(privateKeyText: String): Boolean {
        val pub = publicKey() ?: return false
        return matches(privateKeyText, pub)
    }

    fun matches(privateKeyText: String, publicKey: PublicKey): Boolean {
        val pk = parsePrivate(privateKeyText) ?: return false
        return try {
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pk))
            val raw = OfflineLicense.canonical("ab".repeat(32), 4_102_444_800L)
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(key)
            sig.update(raw)
            val signed = sig.sign()
            sig.initVerify(publicKey)
            sig.update(raw)
            sig.verify(signed)
        } catch (e: Exception) {
            false
        }
    }

    fun sendArchive(which: String, token: String, chat: String, text: String): Boolean {
        val base = when (which) {
            "telegram" -> "https://api.telegram.org/bot"
            "bale" -> "https://tapi.bale.ai/bot"
            else -> return false
        }
        if (token.isBlank() || chat.isBlank() || text.isBlank()) return false
        return try {
            val c = URL(base + token.trim() + "/sendMessage").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject().put("chat_id", chat.trim()).put("text", text.take(3500)).toString()
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            c.responseCode in 200..299
        } catch (e: Exception) {
            false
        }
    }

    private fun publicKey() = try {
        KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(AppConfig.LICENSE_PUBLIC_KEY, Base64.DEFAULT))
        )
    } catch (e: Exception) {
        null
    }

    private fun b64u(data: ByteArray): String {
        val s = Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return s.trimEnd('=')
    }
}
