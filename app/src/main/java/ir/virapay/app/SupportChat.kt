package ir.virapay.app

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Chat between a phone and ViraPay Pro. History stays on the phone.
 * ntfy.sh only carries a copy until the other side has stored it.
 */
object SupportChat {
    private const val PREFS = "virapay_chat"
    private val random = SecureRandom()
    private val gate = Any()

    fun cachedUnread(ctx: Context): Int = store(ctx).unreadCount()

    fun cachedLatest(ctx: Context): String =
        store(ctx).all().lastOrNull { it.dir == "in" && it.unread }?.text.orEmpty()

    fun refreshUnread(ctx: Context): Int? {
        sync(ctx)
        return store(ctx).unreadCount()
    }

    fun conversations(ctx: Context): List<SupportChatJson.Conversation>? {
        if (!BuildConfig.IS_PRO) return emptyList()
        sync(ctx)
        return store(ctx).conversations()
    }

    fun thread(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line>? {
        if (!SupportMail.ready() && store(ctx).all().isEmpty()) return null
        sync(ctx)
        return store(ctx).thread(mode, peer)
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
        if (!SupportMail.ready()) return "not_ready"
        val broadcast = mode == ChatActivity.MODE_BROADCAST
        if (length > ChatWire.limit(broadcast)) return "file_too_big"
        val clean = SupportMask.clean(text).take(4000)
        if (clean.isBlank() && length <= 0L) return "empty"
        val self = LicenseManager.deviceHash(ctx)
        val target = when (mode) {
            ChatActivity.MODE_PEER -> peer
            ChatActivity.MODE_BROADCAST -> "*"
            else -> self
        }
        if (mode == ChatActivity.MODE_PEER && target.length != 64) return "not_ready"
        val theirPub = if (mode == ChatActivity.MODE_PEER) {
            store(ctx).all().firstOrNull { it.peer == target && it.pub.isNotBlank() }?.pub.orEmpty()
        } else ""
        if (mode == ChatActivity.MODE_PEER && theirPub.isBlank()) return "not_ready"
        val id = hex(16)
        val parts = ChatWire.partCount(length)
        val box = store(ctx)
        if (stream != null && length > 0L) {
            val whole = File(box.file(id)?.parentFile ?: File(storeRoot(ctx), "files"), "$id.bin")
            whole.parentFile?.mkdirs()
            whole.outputStream().use { out -> stream.copyTo(out) }
            if (whole.length() != length && whole.length() <= 0L) {
                whole.delete()
                return "network"
            }
            split(whole, id, box)
        }
        val kind = when (mode) {
            ChatActivity.MODE_BROADCAST -> "broadcast"
            ChatActivity.MODE_PEER -> "reply"
            else -> "user"
        }
        box.upsert(
            ChatStore.Msg(
                id = id,
                peer = target,
                dir = "out",
                kind = kind,
                text = clean,
                filename = if (length > 0L) (filename ?: "file") else "",
                mime = mime ?: "application/octet-stream",
                at = System.currentTimeMillis() / 1000L,
                unread = false,
                parts = parts,
                acked = emptySet(),
                have = (0 until parts).toSet(),
                pub = theirPub,
                resend = false,
                tried = 0L,
            )
        )
        thread(name = "vp-chat-out", isDaemon = true) {
            synchronized(gate) { flush(ctx, limitParts = 8) }
        }
        return ""
    }

    fun cancel(ctx: Context, id: String) {
        store(ctx).update(id) { it.copy(cancelled = true) }
    }

    fun peek(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line> =
        store(ctx).thread(mode, peer)

    /** Assemble a received file once every part is stored. */
    fun collect(ctx: Context, id: String): File? {
        val box = store(ctx)
        box.file(id)?.let { return it }
        val msg = box.get(id) ?: return null
        if (msg.filename.isBlank()) return null
        if ((0 until msg.parts).all { it in msg.have } && box.assemble(id, msg.parts)) return box.file(id)
        return null
    }

    fun markRead(ctx: Context, mode: String, ids: List<String>) {
        store(ctx).markRead(ids.toSet())
    }

    fun download(ctx: Context, id: String, filename: String, asAdmin: Boolean, deviceId: String): File? {
        return store(ctx).file(id)
    }

    fun sync(ctx: Context) {
        if (!SupportMail.ready()) return
        synchronized(gate) {
            pull(ctx)
            maybeAsk(ctx)
            flush(ctx, limitParts = 3)
        }
    }

    private fun store(ctx: Context) = ChatStore(storeRoot(ctx))

    private fun storeRoot(ctx: Context): File = File(ctx.filesDir, "support-history").apply { mkdirs() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun split(whole: File, id: String, box: ChatStore) {
        whole.inputStream().use { input ->
            var part = 0
            while (true) {
                val buf = ByteArray(ChatWire.CHUNK)
                var filled = 0
                while (filled < buf.size) {
                    val n = input.read(buf, filled, buf.size - filled)
                    if (n < 0) break
                    filled += n
                }
                if (filled <= 0) break
                box.savePart(id, part, if (filled == buf.size) buf else buf.copyOf(filled))
                part++
            }
        }
    }

    private fun flush(ctx: Context, limitParts: Int) {
        val now = System.currentTimeMillis()
        var budget = limitParts
        val box = store(ctx)
        val self = LicenseManager.deviceHash(ctx)
        for (msg in box.all()) {
            if (budget <= 0) return
            if (msg.dir != "out" || msg.cancelled) continue
            val missing = (0 until msg.parts).filter { it !in msg.acked }
            val due = msg.kind == "broadcast" && msg.resend
            if (missing.isEmpty() && !due) continue
            if (msg.tried > 0L && now - msg.tried < 45_000L) continue
            val parts = if (due) (0 until msg.parts).toList() else missing
            var posted = 0
            var sentNow = msg.sent
            for (part in parts) {
                if (budget <= 0) break
                val raw = box.readPart(msg.id, part) ?: if (msg.filename.isBlank() && part == 0) ByteArray(0) else continue
                if (publishPart(ctx, msg, part, raw, self)) {
                    budget--
                    posted++
                    sentNow = sentNow + part
                }
            }
            box.update(msg.id) { cur ->
                cur.copy(
                    tried = now,
                    sent = sentNow,
                    resend = if (due && posted == parts.size) false else cur.resend,
                )
            }
        }
    }

    private fun publishPart(ctx: Context, msg: ChatStore.Msg, part: Int, raw: ByteArray, self: String): Boolean {
        val headerJson = JSONObject()
            .put("text", if (part == 0) msg.text else "")
            .put("name", if (part == 0) msg.filename else "")
            .put("mime", if (part == 0) msg.mime else "")
            .toString().toByteArray(Charsets.UTF_8)
        val plain = ChatWire.frame(headerJson, raw)
        val dev = if (msg.kind == "reply" || msg.kind == "broadcast") msg.peer else self
        val env = JSONObject()
            .put("k", kindKey(msg.kind))
            .put("id", msg.id)
            .put("part", part)
            .put("parts", msg.parts)
            .put("dev", if (msg.kind == "broadcast") self else dev)
        if (msg.kind == "user") {
            val (pub, _) = SupportMail.deviceKeys(ctx)
            env.put("pub", pub)
        }
        val key = when (msg.kind) {
            "broadcast" -> SupportMail.topicKey()
            "reply" -> ChatCrypto.newKey()
            else -> ChatCrypto.newKey()
        }
        if (msg.kind == "reply") {
            val wk = ChatCrypto.wrap(msg.pub, key) ?: return false
            env.put("wk", wk)
        } else if (msg.kind == "user") {
            val wk = ChatCrypto.wrap(BuildConfig.SUPPORT_PUBLIC_KEY, key) ?: return false
            env.put("wk", wk)
        }
        val sealed = ChatCrypto.encrypt(key, plain) ?: return false
        env.put("iv", sealed.first)
        return post(ctx, env, sealed.second)
    }

    private fun kindKey(kind: String): String = when (kind) {
        "reply" -> "r"
        "broadcast" -> "g"
        else -> "u"
    }

    private fun post(ctx: Context, header: JSONObject, ct: ByteArray): Boolean {
        if (BuildConfig.SUPPORT_TOPIC.trim().isEmpty()) return false
        val asText = ct.size < 1200
        val ok = try {
            if (asText) {
                header.put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                if (header.toString().toByteArray(Charsets.UTF_8).size <= 3800) {
                    SupportMail.post(header) != null
                } else {
                    header.remove("ct")
                    postRaw(header, ct)
                }
            } else {
                postRaw(header, ct)
            }
        } catch (e: Exception) {
            false
        }
        markRelay(ctx, ok)
        return ok
    }

    private fun postRaw(header: JSONObject, ct: ByteArray): Boolean {
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        header.remove("ct")
        val message = header.toString()
        if (message.toByteArray(Charsets.UTF_8).size > 3500) return false
        val c = URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 20000
        c.readTimeout = 120000
        c.doOutput = true
        c.setFixedLengthStreamingMode(ct.size)
        c.setRequestProperty("Title", "vp")
        c.setRequestProperty("Message", message)
        c.setRequestProperty("X-Message", message)
        c.setRequestProperty("X-Filename", "part.bin")
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.outputStream.use { it.write(ct) }
        return c.responseCode in 200..299
    }

    /** Same receive cursor as beta20: header Since=all, not since=latest. */
    private fun pull(ctx: Context) {
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        if (topic.isEmpty()) return
        try {
            val c = URL("https://ntfy.sh/$topic/json?poll=1").openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Since", "all")
            if (c.responseCode !in 200..299) {
                markRelay(ctx, false)
                return
            }
            c.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    val row = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                    ingestRow(ctx, row)
                }
            }
            markRelay(ctx, true)
        } catch (e: Exception) {
            markRelay(ctx, false)
        }
    }

    /** Live stream, same shape as beta20 MailWatch. Does not use since=latest. */
    fun follow(ctx: Context) {
        if (!SupportMail.ready()) return
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        val since = prefs(ctx).getString("stream_since", "").orEmpty()
        val c = URL("https://ntfy.sh/$topic/json").openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 80000
        c.setRequestProperty("Since", if (since.isBlank()) "all" else since)
        val code = c.responseCode
        if (code == 400) {
            prefs(ctx).edit().remove("stream_since").apply()
            return
        }
        if (code !in 200..299) {
            markRelay(ctx, false)
            return
        }
        c.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                val row = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                if (row.optString("event") != "message" || row.optString("title") != "vp") return@forEach
                val id = row.optString("id")
                if (id.isNotBlank()) prefs(ctx).edit().putString("stream_since", id).apply()
                ingestRow(ctx, row)
            }
        }
        markRelay(ctx, true)
    }

    fun relayDown(ctx: Context): Boolean = prefs(ctx).getBoolean("relay_down", false)

    fun retry(ctx: Context, id: String) {
        store(ctx).update(id) { it.copy(tried = 0L, cancelled = false) }
        thread(name = "vp-chat-out", isDaemon = true) {
            synchronized(gate) { flush(ctx, limitParts = 8) }
        }
    }

    private fun markRelay(ctx: Context, ok: Boolean) {
        prefs(ctx).edit().putBoolean("relay_down", !ok).apply()
    }

    private fun ingestRow(ctx: Context, row: JSONObject) {
        if (row.optString("event").isNotBlank() && row.optString("event") != "message") return
        if (row.optString("title").isNotBlank() && row.optString("title") != "vp") return
        val message = row.optString("message")
        val header = runCatching { JSONObject(message) }.getOrNull() ?: return
        val id = header.optString("id")
        val part = header.optInt("part")
        if (id.isNotBlank() && store(ctx).get(id)?.have?.contains(part) == true && header.optString("k") != "a") return
        val attachment = row.optJSONObject("attachment")?.optString("url").orEmpty()
        val ct = when {
            header.has("ct") -> Base64.decode(header.optString("ct"), Base64.NO_WRAP)
            attachment.isNotBlank() -> download(attachment)
            else -> return
        } ?: return
        ingest(ctx, header, ct)
    }

    private fun download(url: String): ByteArray? {
        if (!url.startsWith("https://")) return null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 20000
            c.readTimeout = 120000
            if (c.responseCode !in 200..299) return null
            c.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            null
        }
    }

    private fun ingest(ctx: Context, header: JSONObject, ct: ByteArray) {
        val k = header.optString("k")
        val id = header.optString("id")
        val part = header.optInt("part")
        val dev = header.optString("dev")
        val self = LicenseManager.deviceHash(ctx)
        when (k) {
            "a" -> {
                if (dev.isBlank() || id.isBlank()) return
                store(ctx).update(id) { msg ->
                    if (msg.dir != "out") msg else msg.copy(acked = msg.acked + part)
                }
            }
            "y" -> if (BuildConfig.IS_PRO) noteSync(ctx, header)
            "u" -> if (BuildConfig.IS_PRO && take(ctx, header, ct, dev, "user")) ack(id, part, dev)
            "r" -> if (!BuildConfig.IS_PRO && dev == self && take(ctx, header, ct, self, "reply")) ack(id, part, self)
            "g" -> if (!BuildConfig.IS_PRO && take(ctx, header, ct, "*", "broadcast")) ack(id, part, self)
        }
    }

    private fun take(
        ctx: Context,
        header: JSONObject,
        ct: ByteArray,
        peer: String,
        kind: String,
    ): Boolean {
        val plain = open(ctx, header, ct, kind) ?: return false
        val framed = ChatWire.unframe(plain) ?: return false
        val meta = runCatching { JSONObject(String(framed.first, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        val part = header.optInt("part")
        val parts = header.optInt("parts").coerceAtLeast(1)
        val id = header.optString("id")
        if (id.isBlank()) return false
        val box = store(ctx)
        if (framed.second.isNotEmpty()) box.savePart(id, part, framed.second)
        val existing = box.get(id)
        val have = (existing?.have ?: emptySet()) + part
        val text = meta.optString("text").ifBlank { existing?.text.orEmpty() }
        val filename = meta.optString("name").ifBlank { existing?.filename.orEmpty() }
        val mime = meta.optString("mime").ifBlank { existing?.mime.orEmpty() }
        val pub = header.optString("pub").ifBlank { existing?.pub.orEmpty() }
        box.upsert(
            ChatStore.Msg(
                id = id,
                peer = if (kind == "broadcast") "*" else peer,
                dir = "in",
                kind = kind,
                text = text,
                filename = filename,
                mime = mime.ifBlank { "application/octet-stream" },
                at = existing?.at ?: (System.currentTimeMillis() / 1000L),
                unread = existing?.unread ?: true,
                parts = parts,
                acked = existing?.acked ?: emptySet(),
                have = have,
                pub = pub,
                resend = false,
                tried = existing?.tried ?: 0L,
            )
        )
        return true
    }

    private fun open(ctx: Context, header: JSONObject, ct: ByteArray, kind: String): ByteArray? {
        val iv = header.optString("iv")
        if (iv.isBlank()) return null
        val key = when (kind) {
            "broadcast" -> SupportMail.topicKey()
            "reply" -> {
                val (_, priv) = SupportMail.deviceKeys(ctx)
                ChatCrypto.unwrap(priv, header.optString("wk")) ?: return null
            }
            else -> ChatCrypto.unwrap(BuildConfig.SUPPORT_PRIVATE_KEY, header.optString("wk")) ?: return null
        }
        return ChatCrypto.decrypt(key, iv, ct)
    }

    private fun ack(id: String, part: Int, dev: String) {
        if (id.isBlank()) return
        val body = JSONObject().put("k", "a").put("id", id).put("part", part).put("dev", dev)
        val sealed = SupportMail.sealAes(SupportMail.topicKey(), body.toString()) ?: return
        val env = JSONObject().put("k", "a").put("id", id).put("part", part).put("dev", dev)
            .put("iv", sealed.iv).put("ct", sealed.ct)
        // Ack is a short text message. The fields above are enough; ct is the sealed copy.
        try {
            val topic = BuildConfig.SUPPORT_TOPIC.trim()
            val c = URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Title", "vp")
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            val bytes = env.toString().toByteArray(Charsets.UTF_8)
            c.outputStream.use { it.write(bytes) }
            c.responseCode
        } catch (e: Exception) {
        }
    }

    private fun maybeAsk(ctx: Context) {
        if (BuildConfig.IS_PRO) return
        val now = System.currentTimeMillis()
        val last = prefs(ctx).getLong("asked", 0L)
        if (now - last < 10 * 60 * 1000L) return
        val ids = org.json.JSONArray()
        for (msg in store(ctx).all()) if (msg.kind == "broadcast") ids.put(msg.id)
        val (pub, _) = SupportMail.deviceKeys(ctx)
        val plain = JSONObject()
            .put("ids", ids)
            .put("dev", LicenseManager.deviceHash(ctx))
            .put("pub", pub)
            .toString()
        val box = SupportMail.seal(BuildConfig.SUPPORT_PUBLIC_KEY, plain) ?: return
        val env = JSONObject().put("k", "y").put("iv", box.iv).put("ct", box.ct).put("wk", box.wk)
            .put("dev", LicenseManager.deviceHash(ctx)).put("pub", pub)
        try {
            val topic = BuildConfig.SUPPORT_TOPIC.trim()
            val c = URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Title", "vp")
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            c.outputStream.use { it.write(env.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode in 200..299) prefs(ctx).edit().putLong("asked", now).apply()
        } catch (e: Exception) {
        }
    }

    private fun noteSync(ctx: Context, header: JSONObject) {
        val plain = open(ctx, header, Base64.decode(header.optString("ct"), Base64.NO_WRAP), "user") ?: return
        val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: return
        val have = HashSet<String>()
        val arr = o.optJSONArray("ids")
        if (arr != null) for (i in 0 until arr.length()) have.add(arr.optString(i))
        val box = store(ctx)
        for (msg in box.all()) {
            if (msg.kind != "broadcast" || msg.id in have) continue
            box.update(msg.id) { it.copy(resend = true, acked = emptySet()) }
        }
    }

    private fun hex(n: Int): String {
        val bytes = ByteArray(n).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
