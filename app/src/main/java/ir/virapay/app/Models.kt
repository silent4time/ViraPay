package ir.virapay.app

import org.json.JSONObject
import java.util.UUID

/**
 * One shop: the Telegram store bot and the Bale store bot share the same cards.
 * Older saves only have the Telegram fields; Bale fields stay empty until edited.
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
    val smsSample: String = ""
) {
    fun isVitrin(): Boolean = kind == "vitrin"

    /** A site shop can start with no card row: sender and sample live on the shop. */
    fun isReadyVitrin(): Boolean {
        if (!isVitrin() || apiToken.isBlank() || smsSender.isBlank() || smsSample.isBlank()) return false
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
            o.optString("sms_sample")
        )

        fun newId(): String = UUID.randomUUID().toString()
    }
}

/** A bank card. A card belongs to exactly ONE bot (botRef); a bot can own many cards. */
data class Card(
    val id: String,
    val number: String,     // 16 digits
    val holder: String,
    val sampleSms: String,  // a real deposit SMS, used to learn the SMS format
    val sender: String,     // SMS sender (short code / number / name)
    val botRef: String      // Bot.id this card is assigned to
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("number", number).put("holder", holder)
        .put("sample", sampleSms).put("sender", sender).put("bot", botRef)

    fun masked(): String = if (number.length >= 4) "•••• •••• •••• " + number.takeLast(4) else number

    /** Full stored number in groups of four, for the card screen. Not a mask. */
    fun grouped(): String {
        val digits = number.filter { it.isDigit() }
        if (digits.isEmpty()) return number
        return digits.chunked(4).joinToString(" ")
    }

    companion object {
        fun fromJson(o: JSONObject) = Card(
            o.getString("id"), o.getString("number"), o.optString("holder"),
            o.optString("sample"), o.optString("sender"), o.getString("bot")
        )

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
    val userId: String = ""       // telegram/bale id or site user if known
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
}
