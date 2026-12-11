package ir.virapay.app

import org.json.JSONObject

/**
 * Parses the shop webhook QR used to fill the shop dialog (name, webhook address, token, shop type).
 *
 * Primary format, `virapay-hook` v1 (virabot 5.9.0 and ViraCard):
 *   {"v":1,"t":"virapay-hook","kind":"bot"|"wc","name":"...","api":"https://...","token":"..."}
 * For convenience a `viracard-dest` v1 QR that carries a valid `api` and `token` is accepted too;
 * only kind, name, api and token are taken from it. The VP1 destination import (DestinationQr) is unchanged.
 *
 * Pure Kotlin + org.json so it is unit-tested. Nothing here logs the token or the raw QR text,
 * and error messages never repeat any value from the QR.
 */
object WebhookQr {
    const val TYPE_HOOK = "virapay-hook"
    const val TYPE_DEST = "viracard-dest"
    private const val MAX_BYTES = 600
    private const val MAX_NAME = 40
    private const val MIN_TOKEN = 16

    /** kind is "bot" or "wc"; name is trimmed and may be empty. */
    data class Hook(val kind: String, val name: String, val api: String, val token: String)

    sealed class Result {
        data class Ok(val hook: Hook) : Result()
        data class Error(val messageFa: String) : Result()
    }

    fun parse(raw: String?): Result {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Result.Error("متنی برای خواندن پیدا نشد")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return Result.Error("کد QR بیش از اندازهٔ مجاز است")
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            return Result.Error("این کد QR اطلاعات وب‌هوک ویراپی نیست (JSON نامعتبر)")
        }
        val v = o.opt("v")
        if (v !is Int) return Result.Error("نسخهٔ کد QR مشخص نیست")
        if (v > 1) return Result.Error("این کد برای نسخهٔ جدیدتر ویراپی است؛ برنامه را به‌روز کنید")
        if (v != 1) return Result.Error("نسخهٔ کد QR نامعتبر است")

        val type = o.opt("t") as? String
        if (type != TYPE_HOOK && type != TYPE_DEST) return Result.Error("این کد QR اطلاعات وب‌هوک ویراپی نیست")

        val kind = o.opt("kind") as? String
        if (kind != "wc" && kind != "bot") return Result.Error("نوع فروشگاه در کد QR باید سایت (wc) یا ربات (bot) باشد")

        val name = if (!o.has("name") || o.isNull("name")) "" else (o.opt("name") as? String)?.trim()
            ?: return Result.Error("نام فروشگاه در کد QR باید متن باشد")
        if (name.length > MAX_NAME) return Result.Error("نام فروشگاه در کد QR بیش از ۴۰ نویسه است")

        val api = (if (!o.has("api") || o.isNull("api")) "" else o.opt("api") as? String)?.trim().orEmpty()
        if (api.isEmpty()) {
            return Result.Error(
                if (type == TYPE_DEST) "این کد QR مقصد، نشانی وب‌هوک ندارد؛ کد اتصال وب‌هوک فروشگاه را اسکن کنید"
                else "نشانی وب‌هوک در کد QR نیست"
            )
        }
        if (!DestinationQr.isSafeHttps(api)) return Result.Error("نشانی وب‌هوک در کد QR باید https باشد و نام کاربری داخل آن نباشد")

        val token = (if (!o.has("token") || o.isNull("token")) "" else o.opt("token") as? String)?.trim().orEmpty()
        if (token.isEmpty()) {
            return Result.Error(
                if (type == TYPE_DEST) "این کد QR مقصد، توکن وب‌هوک ندارد؛ کد اتصال وب‌هوک فروشگاه را اسکن کنید"
                else "توکن در کد QR نیست"
            )
        }
        if (token.length < MIN_TOKEN || token.any { it.isWhitespace() }) {
            return Result.Error("توکن در کد QR نامعتبر است (دست‌کم ۱۶ نویسه و بدون فاصله)")
        }

        return Result.Ok(Hook(kind = kind, name = name, api = api, token = token))
    }
}
