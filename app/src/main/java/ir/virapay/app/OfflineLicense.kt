package ir.virapay.app

import org.json.JSONObject
import java.security.PublicKey
import java.security.Signature

/**
 * Offline license (2.4.1). The token is base64url(payload) + "." + base64url(ECDSA-P-256 signature).
 * payload bytes are exactly {"dev":"<64 hex>","exp":<unix>,"v":2} — key order is alphabetical, no spaces.
 * The public key only verifies. Nothing here contacts a server.
 */
object OfflineLicense {
    const val VERSION = 2

    sealed class Inspect {
        data class Valid(val exp: Long) : Inspect()
        data class Rejected(val code: String) : Inspect()
        /** Signature is fine but this is not an offline v2 license (older server token). */
        object Legacy : Inspect()
    }

    fun canonical(device: String, exp: Long): ByteArray =
        "{\"dev\":\"$device\",\"exp\":$exp,\"v\":2}".toByteArray(Charsets.UTF_8)

    fun inspect(token: String, device: String, nowEpochSec: Long, publicKey: PublicKey): Inspect {
        val parts = token.trim().split('.')
        if (parts.size != 2) return Inspect.Rejected("bad_signature")
        val payloadBytes = try {
            decodeB64Url(parts[0])
        } catch (e: Exception) {
            return Inspect.Rejected("bad_signature")
        }
        val sigBytes = try {
            decodeB64Url(parts[1])
        } catch (e: Exception) {
            return Inspect.Rejected("bad_signature")
        }
        try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(payloadBytes)
            if (!sig.verify(sigBytes)) return Inspect.Rejected("bad_signature")
        } catch (e: Exception) {
            return Inspect.Rejected("bad_signature")
        }
        val payload = try {
            JSONObject(String(payloadBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            return Inspect.Rejected("bad_signature")
        }
        if (payload.optInt("v") != VERSION) return Inspect.Legacy
        if (payload.optString("dev") != device) return Inspect.Rejected("wrong_device")
        val exp = payload.optLong("exp", 0L)
        if (exp <= nowEpochSec) return Inspect.Rejected("expired")
        return Inspect.Valid(exp)
    }

    /** Standard base64url, no padding required. Works below Android API 26. */
    internal fun decodeB64Url(input: String): ByteArray {
        val s = input.trim().replace('-', '+').replace('_', '/')
        if (s.isEmpty() || s.any { it != '=' && alphabet.indexOf(it) < 0 }) {
            throw IllegalArgumentException("bad base64")
        }
        val pad = (4 - s.length % 4) % 4
        val full = s + "=".repeat(pad)
        val out = ArrayList<Byte>(full.length * 3 / 4)
        var i = 0
        while (i < full.length) {
            val c0 = full[i]
            val c1 = full[i + 1]
            val c2 = full[i + 2]
            val c3 = full[i + 3]
            val n = (value(c0) shl 18) or (value(c1) shl 12) or (value(c2) shl 6) or value(c3)
            out.add((n shr 16).toByte())
            if (c2 != '=') out.add((n shr 8).toByte())
            if (c3 != '=') out.add(n.toByte())
            i += 4
        }
        return out.toByteArray()
    }

    private const val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun value(c: Char): Int {
        if (c == '=') return 0
        val i = alphabet.indexOf(c)
        if (i < 0) throw IllegalArgumentException("bad base64")
        return i
    }
}
