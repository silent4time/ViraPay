package ir.virapay.app

import org.json.JSONObject

/**
 * Parses and validates the `viracard-dest` v1 QR payload (SPEC §2.2). Pure Kotlin + org.json so it is unit-tested.
 * Every rule of the SPEC table is enforced; failures return a Persian message and nothing is imported.
 */
object DestinationQr {
    private val STORE = Regex("^[A-Z0-9]{2,8}$")
    private val SECRET = Regex("^[A-Z2-7]{52}$")
    private val LINE = Regex("^[0-9+]{5,16}$")
    private const val MAX_BYTES = 600

    sealed class Result {
        data class Ok(val dest: Destination) : Result()
        data class Error(val messageFa: String) : Result()
    }

    fun parse(raw: String?): Result {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Result.Error("متنی برای خواندن پیدا نشد")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return Result.Error("کد QR بیش از اندازهٔ مجاز است")
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            return Result.Error("این کد QR مقصد ویراپی نیست (JSON نامعتبر)")
        }
        val v = o.opt("v")
        if (v !is Int) return Result.Error("نسخهٔ کد QR مشخص نیست")
        if (v > 1) return Result.Error("این کد برای نسخهٔ جدیدتر ویراپی است؛ برنامه را به‌روز کنید")
        if (v != 1) return Result.Error("نسخهٔ کد QR نامعتبر است")
        if (o.opt("t") != "viracard-dest") return Result.Error("این کد QR مقصد ویراپی نیست")
        val kind = o.opt("kind") as? String
        if (kind != "wc" && kind != "bot") return Result.Error("نوع مقصد باید سایت (wc) یا ربات (bot) باشد")
        val store = o.opt("store") as? String
        if (store == null || !STORE.matches(store)) return Result.Error("شناسهٔ فروشگاه (store) نامعتبر است")
        val secret = o.opt("secret") as? String
        if (secret == null || !SECRET.matches(secret)) return Result.Error("کلید پیامک (secret) نامعتبر است")
        val macLen = o.opt("mac_len")
        if (macLen !is Int || (macLen != 8 && macLen != 10)) return Result.Error("طول امضا (mac_len) باید ۸ یا ۱۰ باشد")

        val name = optString(o, "name") ?: return Result.Error("نام مقصد باید متن باشد")
        if (name.length > 40) return Result.Error("نام مقصد بیش از ۴۰ نویسه است")
        val api = optString(o, "api") ?: return Result.Error("آدرس API باید متن باشد")
        if (api.isNotEmpty() && !isSafeHttps(api)) return Result.Error("آدرس API باید https باشد و نام کاربری داخل آن نباشد")
        val token = optString(o, "token") ?: return Result.Error("توکن باید متن باشد")
        if (token.isNotEmpty() && (token.length < 16 || token.any { it.isWhitespace() })) {
            return Result.Error("توکن API نامعتبر است (دست‌کم ۱۶ نویسه و بدون فاصله)")
        }
        val line = optString(o, "line") ?: return Result.Error("شمارهٔ خط باید متن باشد")
        if (line.isNotEmpty() && !LINE.matches(line)) return Result.Error("شمارهٔ خط پنل پیامکی نامعتبر است")

        return Result.Ok(
            Destination(
                kind = kind, store = store, secret = secret, macLen = macLen, name = name,
                api = api, token = token, linePrimary = line, lineBackup = "",
                deliver = "https", vp1Enabled = false, enabled = true
            )
        )
    }

    /** null when the key exists but is not a string; "" when it is absent. */
    private fun optString(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return ""
        return o.opt(key) as? String
    }

    /** Same rule as safe_vitrin_url: https, non-empty host, no userinfo. */
    fun isSafeHttps(url: String): Boolean {
        val m = Regex("^https://([^/?#]*)(.*)$").find(url.trim()) ?: return false
        val authority = m.groupValues[1]
        if (authority.isEmpty() || authority.contains('@')) return false
        val host = authority.substringBefore(':')
        return host.isNotEmpty() && !host.any { it.isWhitespace() }
    }

    /**
     * Merge an imported destination into a shop (SPEC §2.2 rule 2).
     * Returns: "new" | "same" | "rotate" (same store, different secret ⇒ ask «جایگزین شود؟») |
     * "conflict" (another shop already uses this store with a different secret ⇒ refuse).
     */
    fun compare(imported: Destination, current: Destination?, others: List<Destination>): String {
        if (others.any { it.store == imported.store && it.secret != imported.secret }) return "conflict"
        if (current == null || current.store != imported.store) return "new"
        return if (current.secret == imported.secret) "same" else "rotate"
    }
}
