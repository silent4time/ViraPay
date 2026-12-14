package ir.virapay.app

import android.util.Base64
import java.security.Key
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** AES-GCM for chat chunks. The RSA wrap matches SupportMail so Pro can open it. */
internal object ChatCrypto {
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun encrypt(key: ByteArray, plain: ByteArray): Pair<String, ByteArray>? {
        return try {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey(key), GCMParameterSpec(128, iv))
            b64(iv) to cipher.doFinal(plain)
        } catch (e: Exception) {
            null
        }
    }

    fun decrypt(key: ByteArray, ivB64: String, ct: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey(key), GCMParameterSpec(128, b64d(ivB64)))
            cipher.doFinal(ct)
        } catch (e: Exception) {
            null
        }
    }

    fun wrap(pubB64: String, key: ByteArray): String? {
        return try {
            val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            rsa.init(
                Cipher.ENCRYPT_MODE,
                KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(b64d(pubB64))),
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
            b64(rsa.doFinal(key))
        } catch (e: Exception) {
            null
        }
    }

    fun unwrap(privB64: String, wk: String): ByteArray? {
        return try {
            val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            rsa.init(
                Cipher.DECRYPT_MODE,
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(b64d(privB64))),
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
            rsa.doFinal(b64d(wk))
        } catch (e: Exception) {
            null
        }
    }

    private fun aesKey(raw: ByteArray): Key = object : javax.crypto.SecretKey {
        override fun getAlgorithm() = "AES"
        override fun getFormat() = "RAW"
        override fun getEncoded() = raw
    }

    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun b64d(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
