package ir.virapay.app

import org.json.JSONObject
import java.util.UUID

/**
 * One shop: the Telegram store bot and the Bale store bot share the same cards.
 * Older saves only have the Telegram fields; Bale fields stay empty until edited.
 * Beta8: [cardIds] = up to 10 linked cards (a card may serve several shops).
 * [smsSender]/[smsSample] are the legacy site fields; still read and honoured, no longer edited.
 */
data class Bot(
    val id: String,
    val botId: String,
    val username: String,
    val admin: String,
    val baleBotId: String = "",
    val baleUsername: String = "",
    val prefer: String = "first",
    val name: String = "",  // display name / store name
    val detectionPhrase: String = "آیا سند واریزی فوق مورد تایید است", // per-store payment detection phrase
    val confirmButton: String = "تایید", // preferred confirm button text
    val kind: String = "kiosk", // kiosk = bot shop, vitrin = site shop
    val apiUrl: String = "",
    val apiToken: String = "",
    val smsSender: String = "",
    val smsSample: String = "",
    /** Automatic confirmation destination imported from the QR (SPEC §2.2, §6.2). null = old behaviour. */
    val dest: Destination? = null,
    val cardIds: List<String> = emptyList()
) {
    fun isVitrin(): Boolean = kind == "vitrin"

    /** Old site shop whose SMS sender and sample were saved on the shop itself (before beta8). */
    fun hasLegacySms(): Boolean = smsSender.isNotBlank() && smsSample.isNotBlank()

    /** A site shop is ready with a valid https address + token and at least one linked card (or the legacy SMS fields). */
    fun isReadyVitrin(): Boolean {
        if (!isVitrin() || apiToken.isBlank() || (cardIds.isEmpty() && !hasLegacySms())) return false
        val uri = android.net.Uri.parse(apiUrl.trim())
        return uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo.isNullOrBlank()
    }

    fun displayLabel(): String {
        if (name.isNotBlank()) return name
        if (isVitrin()) return "ویترین"
        val parts = ArrayList<String>()
        if (username.isNotBlank()) parts.add("تلگرام @$username")
        if (baleUsername.isNotBlank()) parts.add("بله @$baleUsername")
        return if (parts.isEmpty()) id else parts.joinToString(" · ")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("bot_id", botId).put("username", username).put("admin", admin)
        .put("bale_bot_id", baleBotId).put("bale_username", baleUsername).put("prefer", prefer)
        .put("name", name)
        .put("detection_phrase", detectionPhrase)
        .put("confirm_button", confirmButton)
        .put("kind", if (isVitrin()) "vitrin" else "kiosk")
        .put("api_url", apiUrl)
        .put("api_token", apiToken)
        .put("sms_sender", smsSender)
        .put("sms_sample", smsSample)
        .put("card_ids", org.json.JSONArray(cardIds))
        .also { o -> dest?.let { o.put("dest", it.toJson()) } }

    companion object {
        fun fromJson(o: JSONObject) = Bot(
            o.getString("id"),
            o.optString("bot_id"),
            o.optString("username"),
            o.optString("admin"),
            o.optString("bale_bot_id"),
            o.optString("bale_username"),
            o.optString("prefer", "first").ifBlank { "first" },
            o.optString("name"),
            o.optString("detection_phrase", "آیا سند واریزی فوق مورد تایید است"),
            o.optString("confirm_button", "تایید"),
            o.optString("kind", "kiosk").ifBlank { "kiosk" }.let { if (it == "vitrin") "vitrin" else "kiosk" },
            o.optString("api_url"),
            o.optString("api_token"),
            o.optString("sms_sender"),
            o.optString("sms_sample"),
            o.optJSONObject("dest")?.let { Destination.fromJson(it) },
            o.optJSONArray("card_ids")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.distinct() }
                ?: emptyList()
        )

        fun newId(): String = UUID.randomUUID().toString()
    }
}

/**
 * A bank card. Beta8: cards are independent; shops link to them (Bot.cardIds).
 * [botRef] is the legacy owner (beta7 and older), kept only for the one-time migration and downgrade.
 */
data class Card(
    val id: String,
    val number: String,     // 16 digits
    val holder: String,
    val sampleSms: String,  // a real deposit SMS, used to learn the SMS format
    val sender: String,     // SMS sender (short code / number / name)
    val botRef: String = "",  // legacy: Bot.id this card belonged to before beta8
    val accountNumber: String = "",  // optional: full account as entered (dots/dashes/spaces/slashes allowed)
    val bankOverride: String = ""  // optional: manual bank title used on the card face when set
) {
    /** Last four ASCII digits of the stored account, or empty. Derived; not a separate stored field. */
    val accountLast4: String
        get() {
            val d = Digits.only(accountNumber)
            return if (d.length >= 4) d.takeLast(4) else ""
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("number", number).put("holder", holder)
        .put("sample", sampleSms).put("sender", sender).put("bot", botRef)
        .put("account_number", accountNumber)
        .put("bank_override", bankOverride)

    fun masked(): String = if (number.length >= 4) "•••• •••• •••• " + number.takeLast(4) else number

    /** Full stored number in groups of four, for the card screen. Not a mask. */
    fun grouped(): String {
        val digits = number.filter { it.isDigit() }
        if (digits.isEmpty()) return number
        return digits.chunked(4).joinToString(" ")
    }

    companion object {
        fun fromJson(o: JSONObject): Card {
            val stored = o.optString("account_number")
            val account = if (stored.isNotEmpty()) stored else o.optString("account_last4")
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
    val source: String = "",      // telegram / bale / vitrin
    val bank: String = "",        // bank sender name
    val userId: String = "",      // telegram/bale id or site user if known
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
 * One confirming destination (a ViraCard site or a virabot install), SPEC §2.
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
