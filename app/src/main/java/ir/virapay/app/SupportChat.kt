package ir.virapay.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Chat between a ViraPay phone and ViraPay Pro, stored on the license server.
 * File bytes are streamed. They are not placed in a JSON string.
 */
object SupportChat {
    private const val PREFS = "virapay_chat"

    fun admin(): Boolean = BuildConfig.IS_PRO && BuildConfig.LICENSE_SHOP_TOKEN.isNotBlank()

    fun cachedUnread(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("unread", 0)

    fun cachedLatest(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("latest", "").orEmpty()

    /** Null when the server could not be reached. */
    fun refreshUnread(ctx: Context): Int? {
        if (!AppConfig.licenseServerConfigured()) return null
        val json = if (admin()) {
            call("GET", "/support/unread", admin = true, role = "admin")
        } else {
            call("GET", "/support/unread", device = device(ctx))
        }
        if (json == null) return null
        val parsed = SupportChatJson.unread(json)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("unread", parsed.count)
            .putString("latest", parsed.latest)
            .apply()
        if (admin()) cacheFile(ctx, "conversations").writeText(json)
        return parsed.count
    }

    fun conversations(ctx: Context): List<SupportChatJson.Conversation>? {
        if (!admin()) return emptyList()
        val json = call("GET", "/support/unread", admin = true, role = "admin")
        if (json != null) {
            cacheFile(ctx, "conversations").writeText(json)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("unread", SupportChatJson.unread(json).count).apply()
            return SupportChatJson.conversations(json)
        }
        val cached = cacheFile(ctx, "conversations")
        if (!cached.exists()) return null
        return SupportChatJson.conversations(cached.readText())
    }

    fun thread(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line>? {
        val json = when (mode) {
            ChatActivity.MODE_BROADCAST -> call("GET", "/support/thread?scope=broadcast", admin = true)
            ChatActivity.MODE_PEER -> {
                if (!peer.matches(Regex("[0-9a-f]{64}"))) return null
                call("GET", "/support/thread?device=$peer", admin = true)
            }
            else -> call("GET", "/support/thread", device = device(ctx))
        }
        if (json != null) {
            cacheFile(ctx, threadKey(mode, peer)).writeText(json)
            return SupportChatJson.thread(json)
        }
        val cached = cacheFile(ctx, threadKey(mode, peer))
        if (!cached.exists()) return null
        return SupportChatJson.thread(cached.readText())
    }

    fun send(
        ctx: Context,
        mode: String,
        peer: String,
        text: String,
        filename: String?,
        mime: String?,
        stream: InputStream?,
        length: Long,
    ): String {
        if (!AppConfig.licenseServerConfigured()) return "not_ready"
        val clean = SupportMask.clean(text).take(4000)
        if (clean.isBlank() && (stream == null || length <= 0L)) return "empty"
        val limit = if (mode == ChatActivity.MODE_BROADCAST) {
            SupportChatJson.BROADCAST_FILE_MAX.toLong()
        } else {
            SupportChatJson.USER_FILE_MAX.toLong()
        }
        if (stream != null && length > limit) return "file_too_big"
        val timeout = if (mode == ChatActivity.MODE_BROADCAST) 600_000 else 120_000
        val path = when (mode) {
            ChatActivity.MODE_BROADCAST -> "/support/broadcast"
            ChatActivity.MODE_PEER -> "/support/reply"
            else -> "/support/message"
        }
        val fields = LinkedHashMap<String, String>()
        fields["text"] = clean
        if (mode == ChatActivity.MODE_PEER) fields["device"] = peer
        if (mode == ChatActivity.MODE_MINE) fields["device"] = device(ctx)
        if (!filename.isNullOrBlank()) fields["filename"] = filename
        if (!mime.isNullOrBlank()) fields["mime"] = mime
        val (code, body) = if (stream == null || length <= 0L) {
            val json = JSONObject()
            for ((k, v) in fields) json.put(k, v)
            callRaw(
                "POST", path, json.toString(),
                admin = mode != ChatActivity.MODE_MINE,
                device = if (mode == ChatActivity.MODE_MINE) device(ctx) else null,
                readTimeout = timeout,
            )
        } else {
            callMultipart(
                path, fields, filename ?: "file", mime ?: "application/octet-stream", stream, length,
                admin = mode != ChatActivity.MODE_MINE,
                device = if (mode == ChatActivity.MODE_MINE) device(ctx) else null,
                readTimeout = timeout,
            )
        }
        return errorOf(code, body)
    }

    fun markRead(ctx: Context, mode: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val arr = JSONArray()
        for (id in ids.take(200)) arr.put(id)
        val body = JSONObject().put("ids", arr).toString()
        when (mode) {
            ChatActivity.MODE_MINE -> callRaw("POST", "/support/seen", body, device = device(ctx))
            ChatActivity.MODE_PEER -> callRaw("POST", "/support/ack", body, admin = true)
        }
    }

    /** Writes the attachment to app storage and returns the file, or null. */
    fun download(ctx: Context, id: String, filename: String, asAdmin: Boolean, deviceId: String): File? {
        val slash = id.indexOfFirst { it.isDigit() }
        if (slash <= 0) return null
        val kind = id.substring(0, slash)
        val num = id.substring(slash)
        if (kind != "m" && kind != "r") return null
        val dir = File(ctx.filesDir, "support-downloads").apply { mkdirs() }
        val safe = filename.ifBlank { "file" }.replace(Regex("[^0-9A-Za-z.\\-_\\u0600-\\u06FF ]"), "").take(80).ifBlank { "file" }
        val dest = File(dir, "$kind-$num-$safe")
        val (code, _) = callRaw(
            "GET", "/support/file/$kind/$num", null,
            admin = asAdmin,
            device = if (asAdmin) null else deviceId,
            readTimeout = 600_000,
            sink = dest,
        )
        if (code !in 200..299 || !dest.exists() || dest.length() <= 0L) {
            dest.delete()
            return null
        }
        return dest
    }

    private fun device(ctx: Context) = LicenseManager.deviceHash(ctx)

    private fun threadKey(mode: String, peer: String): String = when (mode) {
        ChatActivity.MODE_BROADCAST -> "thread-broadcast"
        ChatActivity.MODE_PEER -> "thread-peer-" + sha(peer).take(16)
        else -> "thread-mine"
    }

    private fun cacheFile(ctx: Context, key: String): File {
        val dir = File(ctx.filesDir, "support-cache").apply { mkdirs() }
        return File(dir, sha(key).take(24) + ".json")
    }

    private fun sha(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun call(
        method: String,
        path: String,
        admin: Boolean = false,
        role: String? = null,
        device: String? = null,
    ): String? {
        val (code, text) = callRaw(method, path, null, admin, role, device)
        return if (code in 200..299) text else null
    }

    private fun errorOf(code: Int, body: String?): String {
        if (code in 200..299) return ""
        val err = body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
        return when {
            code == 429 || err == "limited" -> "limited"
            code == 413 || err == "file_too_big" || err == "too_large" || err == "bad_file" -> "file_too_big"
            err == "not_ready" -> "not_ready"
            else -> "network"
        }
    }

    private fun callRaw(
        method: String,
        path: String,
        json: String?,
        admin: Boolean = false,
        role: String? = null,
        device: String? = null,
        readTimeout: Int = 30_000,
        sink: File? = null,
    ): Pair<Int, String?> {
        return try {
            val c = open(path, admin, role, device, readTimeout)
            c.requestMethod = method
            if (json != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            finish(c, sink)
        } catch (e: Exception) {
            0 to null
        }
    }

    private fun callMultipart(
        path: String,
        fields: Map<String, String>,
        filename: String,
        mime: String,
        stream: InputStream,
        length: Long,
        admin: Boolean,
        device: String?,
        readTimeout: Int,
    ): Pair<Int, String?> {
        val boundary = "vp" + System.nanoTime().toString(16)
        val safeName = filename.replace("\"", "").replace("\r", "").replace("\n", "").take(80).ifBlank { "file" }
        val head = StringBuilder()
        for ((name, value) in fields) {
            head.append("--").append(boundary).append("\r\n")
            head.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
            head.append("Content-Type: text/plain; charset=utf-8\r\n\r\n")
            head.append(value).append("\r\n")
        }
        head.append("--").append(boundary).append("\r\n")
        head.append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(safeName).append("\"\r\n")
        head.append("Content-Type: ").append(mime.ifBlank { "application/octet-stream" }).append("\r\n\r\n")
        val headBytes = head.toString().toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val total = headBytes.size.toLong() + length + tail.size
        return try {
            val c = open(path, admin, null, device, readTimeout)
            c.requestMethod = "POST"
            c.doOutput = true
            c.setFixedLengthStreamingMode(total)
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.outputStream.use { out ->
                out.write(headBytes)
                stream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (sent < length) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val take = minOf(n.toLong(), length - sent).toInt()
                        out.write(buf, 0, take)
                        sent += take
                    }
                }
                out.write(tail)
            }
            finish(c, null)
        } catch (e: Exception) {
            0 to null
        }
    }

    private fun open(path: String, admin: Boolean, role: String?, device: String?, readTimeout: Int): HttpURLConnection {
        val c = URL(AppConfig.LICENSE_SERVER_URL.trimEnd('/') + path).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = readTimeout
        c.instanceFollowRedirects = false
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
        if (admin) {
            c.setRequestProperty("Authorization", "Bearer " + BuildConfig.LICENSE_SHOP_TOKEN.trim())
            if (!role.isNullOrBlank()) c.setRequestProperty("X-ViraPay-Role", role)
        }
        if (!device.isNullOrBlank()) c.setRequestProperty("X-Device", device)
        return c
    }

    private fun finish(c: HttpURLConnection, sink: File?): Pair<Int, String?> {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        if (sink != null && code in 200..299 && stream != null) {
            sink.outputStream().use { out -> stream.use { input -> input.copyTo(out) } }
            return code to null
        }
        val text = stream?.bufferedReader()?.use { it.readText() }
        return code to text
    }
}
