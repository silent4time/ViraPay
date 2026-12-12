package ir.virapay.app

import org.json.JSONObject
import java.util.UUID

/**
 * One shop: a site (vitrin) or a bot (kiosk). A bot shop may have a Telegram bot and a Bale bot
 * at the same time, like virabot. Since 2.3.0 both shop kinds are confirmed through the webhook.
 *
 * The Telegram/Bale login and button-clicking method is gone. A bot shop saved by 2.2.x still loads.
 */
data class Bot(
    val id: String,
    val name: String = "",
    val kind: String = KIND_BOT,
    val apiUrl: String = "",
    val apiToken: String = "",
    val smsSender: String = "",
    val smsSample: String = "",
    /** Site only: VP1 SMS destination imported from ViraCard's QR (SPEC §2.2). null = webhook only. */
    val dest: Destination? = null,
    /** Card ids linked to this shop. A card may appear on several shops. */
    val cardIds: List<String> = emptyList(),
    val legacyTelegram: String = "",
    val legacyBale: String = "",
    /** Shop bot usernames. A bot shop may set one or both. Empty on a site and on older saves. */
    val telegramUser: String = "",
    val baleUser: String = "",
    /** Bot token the owner created. At least one of the two is required when saving a shop. */
    val backupTelegram: String = "",
    val backupBale: String = "",
    /**
     * How this shop asks the customer to pay.
     * [AMOUNT_FIXED] is the real product price. [AMOUNT_UNIQUE] adds or removes a small tail
     * so two open orders are not the same amount. Empty means the shop has not chosen yet.
     */
    val amountMode: String = ""
) {
    fun isVitrin(): Boolean = kind == KIND_SITE

    /** Sender and sample saved on the shop before cards were picked inside the shop. */
    fun hasLegacySms(): Boolean = smsSender.isNotBlank() && smsSample.isNotBlank()

    /** HTTPS address (no user name inside) and a token. */
    fun hasWebhook(): Boolean = apiToken.isNotBlank() && DestinationQr.isSafeHttps(apiUrl)

    /** An old Telegram/Bale bot shop (or any shop) without a webhook: kept, but off. */
    fun needsWebhook(): Boolean = !hasWebhook()

    /** A site or a bot is ready with a webhook and linked cards (a site also with the old sender+sample pair). */
    fun isReady(): Boolean = hasWebhook() && (cardIds.isNotEmpty() || hasLegacySms())

    fun kindLabel(): String = when {
        isVitrin() -> "سایت"
        telegramUser.isNotBlank() && baleUser.isNotBlank() -> "ربات تلگرام و بله"
        telegramUser.isNotBlank() -> "ربات تلگرام"
        baleUser.isNotBlank() -> "ربات بله"
        else -> "ربات (ویرابات)"
    }

    fun hasBackup(): Boolean = backupTelegram.isNotBlank() || backupBale.isNotBlank()

    fun displayLabel(): String {
        if (name.isNotBlank()) return name
        if (legacyTelegram.isNotBlank()) return "@$legacyTelegram"
        if (legacyBale.isNotBlank()) return "@$legacyBale"
        return if (isVitrin()) "سایت" else "ربات"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("kind", if (isVitrin()) KIND_SITE else KIND_BOT)
        .put("api_url", apiUrl)
        .put("api_token", apiToken)
        .put("sms_sender", smsSender)
        .put("sms_sample", smsSample)
        .put("card_ids", org.json.JSONArray(cardIds))
        .also { o ->
            dest?.let { o.put("dest", it.toJson()) }
            if (telegramUser.isNotBlank()) o.put("telegram_user", telegramUser)
            if (baleUser.isNotBlank()) o.put("bale_user", baleUser)
            if (telegramUser.isNotBlank()) o.put("username", telegramUser)
            else if (legacyTelegram.isNotBlank()) o.put("username", legacyTelegram)
            if (baleUser.isNotBlank()) o.put("bale_username", baleUser)
            else if (legacyBale.isNotBlank()) o.put("bale_username", legacyBale)
            if (backupTelegram.isNotBlank()) o.put("backup_telegram", backupTelegram)
            if (backupBale.isNotBlank()) o.put("backup_bale", backupBale)
            if (amountMode == AMOUNT_FIXED || amountMode == AMOUNT_UNIQUE) o.put("amount_mode", amountMode)
        }

    companion object {
        const val KIND_SITE = "vitrin"
        const val KIND_BOT = "kiosk"
        const val AMOUNT_FIXED = "fixed"
        const val AMOUNT_UNIQUE = "unique"

        fun cleanAmountMode(raw: String): String = when (raw) {
            AMOUNT_FIXED, AMOUNT_UNIQUE -> raw
            else -> ""
        }

        /** Empty is allowed. A non-empty name must look like a bot username, without @. */
        fun cleanUser(raw: String): String? {
            val t = raw.trim().removePrefix("@")
            if (t.isEmpty()) return ""
            if (!Regex("^[A-Za-z][A-Za-z0-9_]{3,31}$").matches(t)) return null
            return t
        }

        /** A backup token is the secret from BotFather / Bale. Empty is allowed; a non-empty one must look real. */
        fun cleanBackupToken(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return ""
            if (t.length !in 15..200 || t.any { it.isWhitespace() }) return null
            return t
        }

        /**
         * Reads 2.3.0 saves and every older one. Old Telegram/Bale fields (bot_id, admin, bale_bot_id, prefer,
         * detection_phrase, confirm_button) are ignored; a missing id gets a stable one instead of failing the list.
         */
        fun fromJson(o: JSONObject): Bot {
            val kind = if (o.optString("kind") == KIND_SITE) KIND_SITE else KIND_BOT
            val id = o.optString("id").ifBlank {
                UUID.nameUUIDFromBytes(o.toString().toByteArray(Charsets.UTF_8)).toString()
            }
            val dest = o.optJSONObject("dest")?.let { Destination.fromJson(it) }
            return Bot(
                id = id,
                name = o.optString("name"),
                kind = kind,
                apiUrl = o.optString("api_url"),
                apiToken = o.optString("api_token"),
                smsSender = o.optString("sms_sender"),
                smsSample = o.optString("sms_sample"),
                // The old bot QR (confirm_by_deposit) is not used any more; a site keeps its VP1 destination.
                dest = if (kind == KIND_SITE && dest?.kind == "wc") dest else null,
                cardIds = o.optJSONArray("card_ids")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.distinct()
                } ?: emptyList(),
                legacyTelegram = o.optString("username").trim().removePrefix("@"),
                legacyBale = o.optString("bale_username").trim().removePrefix("@"),
                telegramUser = o.optString("telegram_user").ifBlank { o.optString("username") }.trim().removePrefix("@"),
                baleUser = o.optString("bale_user").ifBlank { o.optString("bale_username") }.trim().removePrefix("@"),
                backupTelegram = o.optString("backup_telegram").trim(),
                backupBale = o.optString("backup_bale").trim(),
                amountMode = cleanAmountMode(o.optString("amount_mode"))
            )
        }

        fun newId(): String = UUID.randomUUID().toString()
    }
}

/**
 * A bank card, independent of shops. Shops link to it by id.
 * [botRef] is only the legacy shop id used by the one-time link migration.
 */
data class Card(
    val id: String,
    val number: String,     // 16 digits
    val holder: String,
    val sampleSms: String,  // a real deposit SMS, used to learn the SMS format
    val sender: String,     // SMS sender (short code / number / name)
    val botRef: String = "",
    val accountNumber: String = "",  // full account, separators allowed; legacy saves stored only the last 4
    val bankOverride: String = ""    // optional Persian/English bank name; empty = detect
) {
    val accountLast4: String
        get() {
            val only = Digits.only(accountNumber)
            return if (only.length >= 4) only.takeLast(4) else ""
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("number", number).put("holder", holder)
        .put("sample", sampleSms).put("sender", sender).put("bot", botRef)
        .put("account_number", accountNumber).put("bank_override", bankOverride)

    fun masked(): String = if (number.length >= 4) "•••• •••• •••• " + number.takeLast(4) else number

    /** Full stored number in groups of four, for the card screen. Not a mask. */
    fun grouped(): String {
        val digits = number.filter { it.isDigit() }
        if (digits.isEmpty()) return number
        return digits.chunked(4).joinToString(" ")
    }

    companion object {
        fun fromJson(o: JSONObject): Card {
            val account = o.optString("account_number").ifBlank { o.optString("account_last4") }
            return Card(
                o.getString("id"), o.getString("number"), o.optString("holder"),
                o.optString("sample"), o.optString("sender"), o.optString("bot"),
                account, o.optString("bank_override")
            )
        }

        fun newId(): String = UUID.randomUUID().toString()
    }
}

data class Tx(
    val time: Long,
    val bot: String,
    val card: String,
    val rial: Long,
    val ok: Boolean,
    val source: String = "",      // سایت / ربات (older rows: ویترین)
    val bank: String = "",        // bank sender name
    val userId: String = "",      // shop-side user if known
    val smsId: String = "",       // bank SMS id; one row per SMS, updated in place
    val status: String = "",      // TxStatus.*; "" for rows written by older builds
    val detail: String = ""       // short Persian reason shown under the row
)

object Digits {
    /** Persian / Arabic-Indic digits -> ASCII digits. */
    fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                in '\u06F0'..'\u06F9' -> sb.append('0' + (c - '\u06F0'))
                in '\u0660'..'\u0669' -> sb.append('0' + (c - '\u0660'))
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** ASCII digits only, after Persian/Arabic-Indic normalization. */
    fun only(s: String): String = normalize(s).filter { it.isDigit() }
}

/**
 * One VP1 destination of a ViraCard site, SPEC §2. (`bot` QR codes from 2.2.x are read but no longer used.)
 * Two independent credentials: [token] signs HTTPS, [secret] (sms_secret) signs VP1 SMS.
 * Stored only in the app's private SharedPreferences (allowBackup=false), like apiToken.
 */
data class Destination(
    val kind: String,              // wc | bot
    val store: String,             // ^[A-Z0-9]{2,8}$
    val secret: String,            // 52 base32 chars
    val macLen: Int = 8,           // 8 | 10
    val name: String = "",
    val api: String = "",          // bot: https://<domain>/deposit_api.php (wc uses the shop's apiUrl)
    val token: String = "",
    val linePrimary: String = "",
    val lineBackup: String = "",
    val deliver: String = "https", // https | both | vp1
    val vp1Enabled: Boolean = false,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("kind", kind).put("store", store).put("secret", secret).put("mac_len", macLen)
        .put("name", name).put("api", api).put("token", token)
        .put("line_primary", linePrimary).put("line_backup", lineBackup)
        .put("deliver", deliver).put("vp1_enabled", vp1Enabled).put("enabled", enabled)

    /** Secret shown only as its first 4 and last 4 characters. */
    fun maskedSecret(): String = if (secret.length > 8) secret.take(4) + "…" + secret.takeLast(4) else "••••"

    companion object {
        val DELIVER_KEYS = arrayOf("https", "both", "vp1")

        /** Iranian 4–8 digit lines may trigger Android's premium-SMS dialog (A1 / U8). */
        fun isShortPanelLine(line: String): Boolean {
            val n = Digits.only(line).length
            return n in 1 until 9
        }

        fun fromJson(o: JSONObject) = Destination(
            o.optString("kind"), o.optString("store"), o.optString("secret"),
            o.optInt("mac_len", 8), o.optString("name"), o.optString("api"), o.optString("token"),
            o.optString("line_primary"), o.optString("line_backup"),
            o.optString("deliver", "https").let { if (it in DELIVER_KEYS) it else "https" },
            o.optBoolean("vp1_enabled", false), o.optBoolean("enabled", true)
        )
    }
}
