package ir.virapay.app

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The same ntfy.sh calls the pre-beta21 mail used: a publish counts only on HTTP 2xx,
 * a poll reads Since: all, and a live stream stays open on /json.
 */
object Ntfy : Relay {
    data class Msg(val id: String, val message: String, val attachment: String)

    override fun post(topic: String, json: String): String? = postBody(topic, json.toByteArray(Charsets.UTF_8), jsonHeader = null)

    override fun postBytes(topic: String, headerJson: String, body: ByteArray): String? {
        if (headerJson.toByteArray(Charsets.UTF_8).size > 3500) return null
        return postBody(topic, body, jsonHeader = headerJson)
    }

    override fun poll(topic: String, since: String): List<Msg>? {
        if (topic.isBlank()) return null
        val cursor = if (since.isBlank()) "all" else since
        return try {
            val c = open("https://ntfy.sh/$topic/json?poll=1")
            c.connectTimeout = 8_000
            c.readTimeout = if (cursor == "all") 20_000 else 10_000
            c.setRequestProperty("Since", cursor)
            c.useCaches = false
            if (c.responseCode !in 200..299) return null
            val out = ArrayList<Msg>()
            c.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    parse(line)?.let { out.add(it) }
                }
            }
            out
        } catch (e: Exception) {
            null
        }
    }

    override fun download(url: String, onProgress: (Int) -> Unit): ByteArray? {
        val host = runCatching { URL(url).host }.getOrNull() ?: return null
        if (!host.equals("ntfy.sh", true) && !host.endsWith(".ntfy.sh")) return null
        val out = ByteArrayOutputStream()
        var offset = 0
        var attempt = 0
        while (attempt < 4) {
            val piece = readFrom(url, offset, onProgress)
            if (piece == null) {
                attempt++
                if (out.size() == 0 && attempt >= 4) return null
                continue
            }
            if (piece.fromStart) out.reset()
            out.write(piece.bytes)
            offset = out.size()
            if (piece.complete) {
                onProgress(100)
                return out.toByteArray()
            }
            attempt++
        }
        return null
    }

    /** Blocks until the stream drops. Returns the newest id, or "" when the cursor was rejected. */
    override fun stream(topic: String, since: String, onMessage: (Msg) -> Unit): String {
        if (topic.isBlank()) return since
        return try {
            val c = open("https://ntfy.sh/$topic/json")
            c.connectTimeout = 8_000
            c.readTimeout = 50_000
            c.setRequestProperty("Since", if (since.isBlank()) "latest" else since)
            val code = c.responseCode
            if (code == 400) return ""
            if (code !in 200..299) return since
            var last = since
            c.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val msg = parse(line) ?: return@forEach
                    if (msg.id.isNotBlank()) last = msg.id
                    onMessage(msg)
                }
            }
            last
        } catch (e: Exception) {
            since
        }
    }

    private fun postBody(topic: String, body: ByteArray, jsonHeader: String?): String? {
        if (topic.isBlank()) return null
        return try {
            val c = open("https://ntfy.sh/$topic")
            c.requestMethod = "POST"
            c.connectTimeout = 8_000
            c.readTimeout = if (jsonHeader == null) 12_000 else 45_000
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Title", "vp")
            if (jsonHeader == null) {
                c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            } else {
                c.setRequestProperty("Message", jsonHeader)
                c.setRequestProperty("X-Message", jsonHeader)
                c.setRequestProperty("Content-Type", "application/octet-stream")
            }
            c.outputStream.use { it.write(body) }
            if (c.responseCode !in 200..299) return null
            JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("id").ifBlank { "ok" }
        } catch (e: Exception) {
            null
        }
    }

    private data class Piece(val bytes: ByteArray, val complete: Boolean, val fromStart: Boolean)

    /** Continues a broken download from [offset] when the server accepts Range. */
    private fun readFrom(url: String, offset: Int, onProgress: (Int) -> Unit): Piece? {
        return try {
            val c = open(url)
            c.connectTimeout = 8_000
            c.readTimeout = 30_000
            if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
            val code = c.responseCode
            if (code !in 200..299) return null
            val fromStart = code != 206
            val total = if (code == 206) rangeTotal(c.getHeaderField("Content-Range")) else c.contentLengthLong
            val buf = ByteArray(16 * 1024)
            val part = ByteArrayOutputStream()
            var got = if (fromStart) 0L else offset.toLong()
            c.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    part.write(buf, 0, n)
                    got += n
                    if (total > 0) onProgress(((got * 100) / total).toInt().coerceIn(0, 99))
                }
            }
            val complete = total <= 0 || got >= total
            Piece(part.toByteArray(), complete, fromStart)
        } catch (e: Exception) {
            null
        }
    }

    private fun rangeTotal(header: String?): Long {
        val total = header?.substringAfter('/', "")?.toLongOrNull() ?: return -1
        return total
    }

    private fun open(url: String) = URL(url).openConnection() as HttpURLConnection

    private fun parse(line: String): Msg? {
        if (line.isBlank()) return null
        val row = runCatching { JSONObject(line) }.getOrNull() ?: return null
        if (row.optString("event") != "message" || row.optString("title") != "vp") return null
        val attachment = row.optJSONObject("attachment")?.optString("url").orEmpty()
        return Msg(row.optString("id"), row.optString("message"), attachment)
    }
}

interface Relay {
    fun post(topic: String, json: String): String?
    fun postBytes(topic: String, headerJson: String, body: ByteArray): String?
    fun poll(topic: String, since: String): List<Ntfy.Msg>?
    fun download(url: String, onProgress: (Int) -> Unit): ByteArray?
    fun stream(topic: String, since: String, onMessage: (Ntfy.Msg) -> Unit): String
}
