package ir.virapay.app

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Sends a backup file to the archive chats already configured for licenses. */
object BackupArchive {
    fun interface Sender {
        fun send(which: String, token: String, chat: String, filename: String, bytes: ByteArray): Boolean
    }

    @Volatile var sender: Sender = Sender { which, token, chat, filename, bytes ->
        postDocument(which, token, chat, filename, bytes)
    }

    enum class Result { NONE, OK, FAIL }

    fun sendConfigured(ctx: Context, filename: String, bytes: ByteArray): Result {
        val prefs = ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE)
        var saw = false
        var ok = false
        for ((which, tokenKey, chatKey) in listOf(
            Triple("telegram", "tg", "tg_chat"),
            Triple("bale", "bale", "bale_chat"),
        )) {
            val token = prefs.getString(tokenKey, "").orEmpty().trim()
            val chat = prefs.getString(chatKey, "").orEmpty().trim()
            if (token.isBlank() || chat.isBlank()) continue
            saw = true
            if (sender.send(which, token, chat, filename, bytes)) ok = true
        }
        return when {
            !saw -> Result.NONE
            ok -> Result.OK
            else -> Result.FAIL
        }
    }

    private fun postDocument(which: String, token: String, chat: String, filename: String, bytes: ByteArray): Boolean {
        val base = when (which) {
            "telegram" -> "https://api.telegram.org/bot"
            "bale" -> "https://tapi.bale.ai/bot"
            else -> return false
        }
        if (token.isBlank() || chat.isBlank() || filename.isBlank()) return false
        return try {
            val boundary = "vp" + UUID.randomUUID().toString().replace("-", "")
            val body = multipart(boundary, chat, filename, bytes)
            val c = URL(base + token.trim() + "/sendDocument").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 20000
            c.readTimeout = 120000
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code !in 200..299) return false
            val text = c.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text).optBoolean("ok", true)
        } catch (e: Exception) {
            false
        }
    }

    internal fun multipart(boundary: String, chat: String, filename: String, bytes: ByteArray): ByteArray {
        val crlf = "\r\n"
        val out = ByteArrayOutputStream()
        fun text(part: String) = out.write(part.toByteArray(Charsets.UTF_8))
        text("--$boundary$crlf")
        text("Content-Disposition: form-data; name=\"chat_id\"$crlf$crlf")
        text(chat + crlf)
        text("--$boundary$crlf")
        text("Content-Disposition: form-data; name=\"document\"; filename=\"$filename\"$crlf")
        text("Content-Type: application/octet-stream$crlf$crlf")
        out.write(bytes)
        text("$crlf--$boundary--$crlf")
        return out.toByteArray()
    }
}
