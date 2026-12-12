package ir.virapay.app

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * Offline device-bound licensing (2.4.1).
 * A license is a signed token, not a short code checked on a server.
 * payload = {"dev","exp","v":2}, ECDSA P-256, public key embedded in the app.
 * Older tokens that this phone already stored (v1, no expiry) keep working offline.
 * AppConfig.LICENSE_ENABLED only gates feature limits (bots/cards).
 */
object LicenseManager {
    private const val PREFS = "ViraPayLicense"

    sealed class Result {
        object Ok : Result()
        data class Error(val code: String) : Result()
    }

    fun enabled(): Boolean = AppConfig.LICENSE_ENABLED

    fun maxBots(ctx: Context): Int =
        if (BuildConfig.IS_PRO || !enabled() || isLicensed(ctx)) Int.MAX_VALUE else AppConfig.FREE_MAX_BOTS

    fun maxCards(ctx: Context): Int =
        if (BuildConfig.IS_PRO || !enabled() || isLicensed(ctx)) Int.MAX_VALUE else AppConfig.FREE_MAX_CARDS

    /**
     * Unix seconds that do not go backwards when the user changes the phone clock.
     * License expiry is compared to this, never to the raw wall clock alone.
     */
    fun trustedNow(ctx: Context): Long {
        val wall = System.currentTimeMillis() / 1000L
        val elapsed = SystemClock.elapsedRealtime() / 1000L
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prev = if (!p.contains("clk_last")) null else TrustedTime.Stamp(
            p.getLong("clk_wall", 0L), p.getLong("clk_elapsed", 0L), p.getLong("clk_last", 0L)
        )
        val next = TrustedTime.advance(prev, wall, elapsed)
        if (next != prev) {
            p.edit().putLong("clk_wall", next.anchorWall).putLong("clk_elapsed", next.anchorElapsed)
                .putLong("clk_last", next.last).apply()
        }
        return next.last
    }

    /** Expiry unix time of the current offline license, or null when there is none (legacy has no exp). */
    fun expiresAt(ctx: Context): Long? {
        val token = storedToken(ctx) ?: return null
        val key = publicKey() ?: return null
        return when (val inspected = OfflineLicense.inspect(token, deviceHash(ctx), 0L, key)) {
            is OfflineLicense.Inspect.Valid -> inspected.exp
            else -> null
        }
    }

    /** Stable per-install-device identifier (hashed, never sent in clear). */
    fun deviceHash(ctx: Context): String {
        val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        return sha256Hex("$androidId|${ctx.packageName}")
    }

    /** Signed license token saved after activation (sent to the update server as proof). */
    fun storedToken(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)

    /**
     * The activated key, kept only in this app's private storage (allowBackup=false) so the
     * screen can show it masked. Null for phones activated by 2.0.2, which did not keep it.
     */
    fun storedKey(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("key", null)

    fun isLicensed(ctx: Context): Boolean {
        val token = storedToken(ctx) ?: return false
        val key = publicKey() ?: return false
        val now = trustedNow(ctx)
        return when (val inspected = OfflineLicense.inspect(token, deviceHash(ctx), now, key)) {
            is OfflineLicense.Inspect.Valid -> true
            is OfflineLicense.Inspect.Rejected -> false
            OfflineLicense.Inspect.Legacy -> legacyPayload(token, key)?.optString("dev") == deviceHash(ctx)
        }
    }

    /**
     * Paste the signed offline token. No network. The token must be signed for THIS device
     * and its exp must still be in the future.
     */
    fun activate(ctx: Context, licenseKey: String): Result {
        val key = publicKey() ?: return Result.Error("not_configured")
        val token = licenseKey.trim()
        val now = trustedNow(ctx)
        return when (val inspected = OfflineLicense.inspect(token, deviceHash(ctx), now, key)) {
            is OfflineLicense.Inspect.Valid -> {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString("token", token).putString("key", token).apply()
                Result.Ok
            }
            is OfflineLicense.Inspect.Rejected -> Result.Error(inspected.code)
            OfflineLicense.Inspect.Legacy -> Result.Error("bad_signature")
        }
    }

    private fun publicKey(): PublicKey? {
        if (!AppConfig.licensePublicKeyConfigured()) return null
        return try {
            KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.decode(AppConfig.LICENSE_PUBLIC_KEY, Base64.DEFAULT))
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Older stored token: signature must match, and payload.dev must be checked by the caller. */
    private fun legacyPayload(token: String, key: PublicKey): JSONObject? {
        return try {
            val parts = token.split(".")
            if (parts.size != 2) return null
            val payloadBytes = Base64.decode(parts[0], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val sigBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val sig = java.security.Signature.getInstance("SHA256withECDSA")
            sig.initVerify(key)
            sig.update(payloadBytes)
            if (!sig.verify(sigBytes)) return null
            JSONObject(String(payloadBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
