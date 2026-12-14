package ir.virapay.app

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * One conversation store and one outbox. A tick is recorded only after ntfy returns 2xx.
 * The outbox keeps the plaintext and publishes it again until the other phone acks,
 * so a message still arrives after the relay has forgotten it.
 */
object ChatEngine {
    private const val PREFS = "virapay_chat"
    private val random = SecureRandom()
    private val gate = Any()

    @Volatile var relay: Relay = Ntfy

    /** Separates two phones that share one process in tests. The app keeps the default. */
    @Volatile var slot: String = "phone"

    data class Who(
        val topic: String,
        val pro: Boolean,
        val self: String,
        val supportPub: String,
        val supportPriv: String,
        val devicePub: String,
        val devicePriv: String,
    )

    fun who(ctx: Context): Who? {
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        if (topic.isEmpty() || BuildConfig.SUPPORT_PUBLIC_KEY.isBlank()) return null
        if (BuildConfig.IS_PRO && BuildConfig.SUPPORT_PRIVATE_KEY.isBlank()) return null
        val (pub, priv) = SupportMail.deviceKeys(ctx)
        return Who(
            topic = topic,
            pro = BuildConfig.IS_PRO,
            self = LicenseManager.deviceHash(ctx),
            supportPub = BuildConfig.SUPPORT_PUBLIC_KEY,
            supportPriv = BuildConfig.SUPPORT_PRIVATE_KEY,
            devicePub = pub,
            devicePriv = priv,
        )
    }

    fun db(ctx: Context) = ChatDb(ctx, slot)

    fun wake(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val periodic = PeriodicWorkRequestBuilder<ChatSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                "vp-chat",
                ExistingPeriodicWorkPolicy.KEEP,
                periodic,
            )
            kick(app)
        } catch (_: Exception) {
        }
    }

    fun kick(ctx: Context) {
        try {
            val once = OneTimeWorkRequestBuilder<ChatSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx.applicationContext).enqueueUniqueWork(
                "vp-chat-now",
                ExistingWorkPolicy.REPLACE,
                once,
            )
        } catch (_: Exception) {
        }
    }

    fun send(
        ctx: Context,
        who: Who,
        mode: String,
        peer: String,
        text: String,
        filename: String?,
        mime: String?,
        stream: InputStream?,
        length: Long,
    ): String {
        val broadcast = mode == ChatActivity.MODE_BROADCAST
        if (length > ChatWire.limit(broadcast)) return "file_too_big"
        val clean = SupportMask.clean(text).take(4000)
        if (clean.isBlank() && length <= 0L) return "empty"
        val kind = when (mode) {
            ChatActivity.MODE_BROADCAST -> "broadcast"
            ChatActivity.MODE_PEER -> "reply"
            else -> "user"
        }
        val conv = when (kind) {
            "reply" -> peer
            "broadcast" -> "*"
            else -> who.self
        }
        if (kind == "reply" && conv.length != 64) return "not_ready"
        val box = db(ctx)
        val theirPub = if (kind == "reply") pubFor(box, conv) else ""
        if (kind == "reply" && theirPub.isBlank()) return "not_ready"
        val id = hex(16)
        val parts = ChatWire.partCount(length)
        if (stream != null && length > 0L) {
            val whole = File(ctx.cacheDir, "$id.bin")
            whole.outputStream().use { out -> stream.copyTo(out) }
            if (whole.length() <= 0L) {
                whole.delete()
                return "network"
            }
            split(box, id, whole)
            whole.delete()
            box.assemble(id, parts, filename ?: "file")
        }
        box.insert(
            ChatDb.Msg(
                id = id,
                conv = conv,
                kind = kind,
                outgoing = true,
                text = clean,
                filename = if (length > 0L) (filename ?: "file") else "",
                mime = mime ?: "application/octet-stream",
                size = length,
                at = System.currentTimeMillis() / 1000L,
                state = "queued",
                parts = parts,
                sent = emptySet(),
                have = (0 until parts).toSet(),
                unread = false,
                peerPub = theirPub,
                attempts = 0,
                nextTry = 0L,
                readByPeer = false,
                aes = ChatCrypto.b64(ChatCrypto.newKey()),
                ackSent = true,
                readSent = true,
                sender = who.self,
                seq = System.currentTimeMillis(),
            )
        )
        return ""
    }

    fun cancel(ctx: Context, id: String) {
        val box = db(ctx)
        val msg = box.get(id) ?: return
        if (!msg.outgoing || msg.state == "delivered") return
        box.delete(id)
    }

    fun retry(ctx: Context, id: String) {
        db(ctx).update(id) { it.copy(state = "queued", nextTry = 0L) }
    }

    fun sync(ctx: Context, who: Who, force: Boolean) {
        val rows = relay.poll(who.topic)
        synchronized(gate) {
            if (rows == null) {
                markRelay(ctx, false)
            } else {
                markRelay(ctx, true)
                for (row in rows) ingest(ctx, who, row)
            }
            flush(ctx, who, force)
            fetchPending(ctx, who, null)
        }
    }

    fun follow(ctx: Context, who: Who) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val since = prefs.getString("stream_since", "").orEmpty()
        val last = relay.stream(who.topic, since) { row ->
            synchronized(gate) { ingest(ctx, who, row) }
        }
        if (last.isEmpty() && since.isNotEmpty()) prefs.edit().remove("stream_since").apply()
        else if (last.isNotBlank()) prefs.edit().putString("stream_since", last).apply()
    }

    fun fetch(ctx: Context, who: Who, id: String, onProgress: (Int) -> Unit): File? {
        synchronized(gate) {
            fetchPending(ctx, who, id)
            val box = db(ctx)
            val msg = box.get(id) ?: return null
            if (msg.filename.isBlank()) return null
            if (msg.have.size < msg.parts) {
                val pending = (0 until msg.parts).filter { it !in msg.have }
                for ((index, part) in pending.withIndex()) {
                    val saved = pullPart(ctx, who, msg, part) { pct ->
                        val overall = ((index * 100) + pct) / pending.size.coerceAtLeast(1)
                        onProgress(overall)
                    }
                    if (!saved) return box.file(id)
                }
            }
            onProgress(100)
            if ((0 until msg.parts).any { box.readPart(id, it) == null }) return box.file(id)
            val file = box.assemble(id, msg.parts, msg.filename)
            if (file != null) acknowledge(ctx, who, msg)
            return file
        }
    }

    fun markRead(ctx: Context, who: Who, ids: List<String>) {
        val box = db(ctx)
        for (id in ids) {
            box.update(id) { it.copy(unread = false, readSent = false) }
        }
        synchronized(gate) { sendReads(ctx, who) }
    }

    fun relayDown(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("relay_down", false)

    fun lines(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line> {
        val box = db(ctx)
        val rows = box.all().filter { belongs(it, mode, peer) }
        val ordered = if (mode == ChatActivity.MODE_BROADCAST) {
            rows.sortedWith(compareByDescending<ChatDb.Msg> { it.at }.thenByDescending { it.seq })
        } else {
            rows.sortedWith(compareBy<ChatDb.Msg> { it.at }.thenBy { it.seq })
        }
        return ordered.map { lineOf(it) }
    }

    fun conversations(ctx: Context): List<SupportChatJson.Conversation> {
        val grouped = db(ctx).all().filter { it.kind != "broadcast" && it.conv.length == 64 }.groupBy { it.conv }
        return grouped.map { (device, msgs) ->
            val last = msgs.maxWith(compareBy<ChatDb.Msg> { it.at }.thenBy { it.seq })
            SupportChatJson.Conversation(
                device = device,
                label = device.take(8),
                preview = last.text,
                filename = last.filename,
                at = last.at,
                unread = msgs.count { it.unread && !it.outgoing },
                waiting = last.kind == "user",
            )
        }
    }

    fun unread(ctx: Context): Int = db(ctx).all().count { it.unread && !it.outgoing }

    fun latest(ctx: Context): String =
        db(ctx).all().lastOrNull { it.unread && !it.outgoing }?.text.orEmpty()

    private fun flush(ctx: Context, who: Who, force: Boolean) {
        val now = System.currentTimeMillis()
        val box = db(ctx)
        for (msg in box.all()) {
            if (!msg.outgoing || msg.state == "delivered" || msg.state == "cancelled") continue
            if (msg.kind == "broadcast" && msg.attempts >= 8 && msg.sent.size >= msg.parts) continue
            if (!force && msg.nextTry > now) continue
            var posted = 0
            var failed = false
            val again = msg.sent.size >= msg.parts && msg.state != "queued"
            val parts = if (again) (0 until msg.parts).toList() else (0 until msg.parts).filter { it !in msg.sent }
            for (part in parts) {
                val raw = box.readPart(msg.id, part) ?: if (msg.filename.isBlank() && part == 0) ByteArray(0) else {
                    failed = true
                    continue
                }
                if (publish(who, msg, part, raw)) {
                    posted++
                    box.update(msg.id) { cur -> cur.copy(sent = cur.sent + part, state = "sending") }
                } else {
                    failed = true
                }
            }
            box.update(msg.id) { cur ->
                val complete = cur.sent.size >= cur.parts
                val attempts = cur.attempts + 1
                when {
                    failed && !complete -> cur.copy(state = "failed", attempts = attempts, nextTry = now + wait(attempts))
                    complete && cur.kind == "broadcast" -> cur.copy(
                        state = "sent",
                        attempts = attempts,
                        nextTry = if (attempts >= 8) Long.MAX_VALUE else now + broadcastWait(attempts),
                    )
                    complete -> cur.copy(state = "sent", attempts = attempts, nextTry = now + wait(attempts.coerceAtMost(6)))
                    else -> cur.copy(state = "failed", attempts = attempts, nextTry = now + wait(attempts))
                }
            }
            if (posted > 0) markRelay(ctx, true) else if (failed) markRelay(ctx, false)
        }
        sendReads(ctx, who)
    }

    private fun publish(who: Who, msg: ChatDb.Msg, part: Int, raw: ByteArray): Boolean {
        val aes = if (msg.kind == "broadcast") topicKey(who.topic) else ChatCrypto.b64d(msg.aes)
        val header = JSONObject()
            .put("text", if (part == 0) msg.text else "")
            .put("name", if (part == 0) msg.filename else "")
            .put("mime", if (part == 0) msg.mime else "")
            .put("size", msg.size)
            .toString().toByteArray(Charsets.UTF_8)
        val sealed = ChatCrypto.encrypt(aes, ChatWire.frame(header, raw)) ?: return false
        val env = base(who, msg, part).put("iv", sealed.first)
        if (msg.kind != "broadcast") {
            val pub = if (msg.kind == "user") who.supportPub else msg.peerPub
            env.put("wk", ChatCrypto.wrap(pub, aes) ?: return false)
        }
        return postSealed(who.topic, env, sealed.second)
    }

    private fun ingest(ctx: Context, who: Who, row: Ntfy.Msg) {
        val env = runCatching { JSONObject(row.message) }.getOrNull() ?: return
        if (env.optInt("v") != 3) return
        when (env.optString("k")) {
            "a" -> ingestAck(ctx, who, env, row)
            "d" -> ingestRead(ctx, who, env, row)
            "m" -> ingestMessage(ctx, who, env, row)
        }
    }

    private fun ingestMessage(ctx: Context, who: Who, env: JSONObject, row: Ntfy.Msg) {
        val id = env.optString("id")
        val role = env.optString("role")
        val from = env.optString("from")
        val to = env.optString("to")
        if (id.isBlank() || !forMe(who, role, to)) return
        val box = db(ctx)
        val existing = box.get(id)
        if (existing?.outgoing == true) return
        val part = env.optInt("part")
        val n = env.optInt("n", 1).coerceAtLeast(1)
        if (existing != null && part in existing.have) return
        val ctInline = env.optString("ct")
        if (existing == null) {
            box.insert(
                ChatDb.Msg(
                    id = id,
                    conv = if (role == "broadcast") "*" else if (who.pro) from else who.self,
                    kind = role.ifBlank { "user" },
                    outgoing = false,
                    text = "",
                    filename = "",
                    mime = "",
                    size = 0L,
                    at = env.optLong("ts", System.currentTimeMillis() / 1000L),
                    state = "sent",
                    parts = n,
                    sent = emptySet(),
                    have = emptySet(),
                    unread = true,
                    peerPub = env.optString("pub"),
                    attempts = 0,
                    nextTry = 0L,
                    readByPeer = false,
                    aes = "",
                    ackSent = false,
                    readSent = false,
                    sender = from,
                    seq = System.currentTimeMillis(),
                )
            )
        }
        if (ctInline.isNotBlank()) {
            val plain = open(who, env, ChatCrypto.b64d(ctInline)) ?: return
            storePlain(box, id, part, plain)
        } else if (row.attachment.isNotBlank()) {
            box.saveUrl(id, part, row.attachment, env.toString())
        }
        val saved = box.get(id) ?: return
        if (saved.have.size >= saved.parts && saved.filename.isBlank()) acknowledge(ctx, who, saved)
    }

    private fun storePlain(box: ChatDb, id: String, part: Int, plain: ByteArray) {
        val frame = ChatWire.unframe(plain) ?: return
        val meta = runCatching { JSONObject(String(frame.first, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        box.writePart(id, part, frame.second)
        box.update(id) { cur ->
            cur.copy(
                have = cur.have + part,
                text = meta.optString("text").ifBlank { cur.text },
                filename = meta.optString("name").ifBlank { cur.filename },
                mime = meta.optString("mime").ifBlank { cur.mime },
                size = if (meta.has("size")) meta.optLong("size") else cur.size,
            )
        }
    }

    private fun ingestAck(ctx: Context, who: Who, env: JSONObject, row: Ntfy.Msg) {
        if (env.optString("to") != who.self) return
        val plain = bodyOf(who, env, row) ?: return
        if (runCatching { JSONObject(String(plain)).optInt("ok") }.getOrDefault(0) != 1) return
        val id = env.optString("id")
        db(ctx).update(id) { cur ->
            if (!cur.outgoing || cur.kind == "broadcast") cur else cur.copy(state = "delivered", nextTry = Long.MAX_VALUE)
        }
    }

    private fun ingestRead(ctx: Context, who: Who, env: JSONObject, row: Ntfy.Msg) {
        if (env.optString("to") != who.self) return
        val plain = bodyOf(who, env, row) ?: return
        if (runCatching { JSONObject(String(plain)).optInt("read") }.getOrDefault(0) != 1) return
        db(ctx).update(id = env.optString("id")) { cur ->
            if (!cur.outgoing) cur else cur.copy(readByPeer = true)
        }
    }

    private fun acknowledge(ctx: Context, who: Who, msg: ChatDb.Msg) {
        val current = db(ctx).get(msg.id) ?: return
        if (current.ackSent || current.outgoing) return
        if (current.have.size < current.parts) return
        if (current.kind == "broadcast") {
            db(ctx).update(current.id) { it.copy(ackSent = true) }
            return
        }
        val (to, pub) = controlTarget(who, current) ?: return
        if (postControl(who, "a", current.id, to, pub, """{"ok":1}""")) {
            db(ctx).update(current.id) { it.copy(ackSent = true) }
        }
    }

    private fun sendReads(ctx: Context, who: Who) {
        val box = db(ctx)
        for (msg in box.all()) {
            if (msg.outgoing || msg.unread || msg.readSent) continue
            if (msg.have.size < msg.parts && msg.filename.isNotBlank()) continue
            if (msg.kind == "broadcast") {
                box.update(msg.id) { it.copy(readSent = true) }
                continue
            }
            val target = controlTarget(who, msg)
            if (target == null) {
                box.update(msg.id) { it.copy(readSent = true) }
                continue
            }
            if (postControl(who, "d", msg.id, target.first, target.second, """{"read":1}""")) {
                box.update(msg.id) { it.copy(readSent = true) }
            }
        }
    }

    /** Address of the phone that sent this incoming message, and the key that seals the receipt. */
    private fun controlTarget(who: Who, msg: ChatDb.Msg): Pair<String, String>? {
        if (msg.sender.length != 64) return null
        val pub = if (who.pro) msg.peerPub else who.supportPub
        if (pub.isBlank()) return null
        return msg.sender to pub
    }

    private fun postControl(who: Who, kind: String, id: String, to: String, pub: String, plain: String): Boolean {
        if (to.isBlank() || pub.isBlank()) return false
        val aes = ChatCrypto.newKey()
        val sealed = ChatCrypto.encrypt(aes, plain.toByteArray(Charsets.UTF_8)) ?: return false
        val env = JSONObject()
            .put("v", 3)
            .put("k", kind)
            .put("id", id)
            .put("from", who.self)
            .put("to", to)
            .put("iv", sealed.first)
            .put("wk", ChatCrypto.wrap(pub, aes) ?: return false)
            .put("ct", ChatCrypto.b64(sealed.second))
        return relay.post(who.topic, env.toString()) != null
    }

    private fun fetchPending(ctx: Context, who: Who, only: String?) {
        val box = db(ctx)
        for (msg in box.all()) {
            if (only != null && msg.id != only) continue
            if (msg.have.size >= msg.parts) continue
            for (part in 0 until msg.parts) {
                if (part in msg.have) continue
                if (box.url(msg.id, part) == null) continue
                pullPart(ctx, who, msg, part) { }
            }
            val done = box.get(msg.id) ?: continue
            if (done.have.size >= done.parts && done.filename.isBlank()) acknowledge(ctx, who, done)
        }
    }

    private fun pullPart(ctx: Context, who: Who, msg: ChatDb.Msg, part: Int, onProgress: (Int) -> Unit): Boolean {
        val box = db(ctx)
        val saved = box.url(msg.id, part) ?: return box.readPart(msg.id, part) != null
        val bytes = relay.download(saved.first, onProgress) ?: return false
        val env = runCatching { JSONObject(saved.second) }.getOrNull() ?: return false
        val plain = open(who, env, bytes) ?: return false
        storePlain(box, msg.id, part, plain)
        val done = box.get(msg.id) ?: return false
        if (done.have.size >= done.parts && done.kind != "broadcast") acknowledge(ctx, who, done)
        return true
    }

    private fun bodyOf(who: Who, env: JSONObject, row: Ntfy.Msg): ByteArray? {
        val inline = env.optString("ct")
        val ct = if (inline.isNotBlank()) ChatCrypto.b64d(inline) else relay.download(row.attachment) { } ?: return null
        return open(who, env, ct)
    }

    private fun open(who: Who, env: JSONObject, ct: ByteArray): ByteArray? {
        val key = if (env.optString("role") == "broadcast" || (env.optString("k") == "m" && env.optString("wk").isBlank())) {
            topicKey(who.topic)
        } else {
            val priv = if (who.pro && (env.optString("role") == "user" || env.optString("k") == "a" || env.optString("k") == "d")) {
                who.supportPriv
            } else if (who.pro) {
                who.supportPriv
            } else {
                who.devicePriv
            }
            ChatCrypto.unwrap(priv, env.optString("wk")) ?: return null
        }
        return ChatCrypto.decrypt(key, env.optString("iv"), ct)
    }

    private fun forMe(who: Who, role: String, to: String): Boolean {
        return when {
            who.pro && role == "user" -> true
            !who.pro && role == "reply" && to == who.self -> true
            !who.pro && role == "broadcast" -> true
            else -> false
        }
    }

    private fun base(who: Who, msg: ChatDb.Msg, part: Int): JSONObject {
        val to = when (msg.kind) {
            "broadcast" -> "*"
            "user" -> who.self
            else -> msg.conv
        }
        return JSONObject()
            .put("v", 3)
            .put("k", "m")
            .put("id", msg.id)
            .put("part", part)
            .put("n", msg.parts)
            .put("from", who.self)
            .put("to", to)
            .put("role", msg.kind)
            .put("ts", msg.at)
            .put("pub", if (msg.kind == "user") who.devicePub else "")
    }

    private fun postSealed(topic: String, env: JSONObject, ct: ByteArray): Boolean {
        if (ct.size < 1200) {
            env.put("ct", ChatCrypto.b64(ct))
            if (env.toString().toByteArray(Charsets.UTF_8).size <= 3800) {
                return relay.post(topic, env.toString()) != null
            }
            env.remove("ct")
        }
        return relay.postBytes(topic, env.toString(), ct) != null
    }

    private fun split(box: ChatDb, id: String, whole: File) {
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
                box.writePart(id, part, if (filled == buf.size) buf else buf.copyOf(filled))
                part++
            }
        }
    }

    private fun pubFor(box: ChatDb, device: String): String =
        box.all().firstOrNull { it.conv == device && it.peerPub.isNotBlank() }?.peerPub.orEmpty()

    private fun belongs(msg: ChatDb.Msg, mode: String, peer: String): Boolean {
        return when (mode) {
            ChatActivity.MODE_BROADCAST -> msg.kind == "broadcast"
            ChatActivity.MODE_PEER -> msg.conv == peer && msg.kind != "broadcast"
            else -> msg.kind == "broadcast" || msg.kind == "user" || msg.kind == "reply"
        }
    }

    private fun lineOf(msg: ChatDb.Msg) = SupportChatJson.Line(
        id = msg.id,
        kind = msg.kind,
        text = msg.text,
        filename = msg.filename,
        hasFile = msg.filename.isNotBlank(),
        at = msg.at,
        unread = msg.unread,
        outgoing = msg.outgoing,
        acked = msg.state == "delivered",
        sentCount = msg.sent.size,
        partCount = msg.parts,
        tried = if (msg.state == "failed") msg.nextTry.coerceAtLeast(1L) else 0L,
        mime = msg.mime,
        size = msg.size,
    )

    private fun wait(attempt: Int): Long {
        val steps = longArrayOf(5_000, 15_000, 45_000, 120_000, 600_000, 900_000)
        return steps[(attempt - 1).coerceIn(0, steps.lastIndex)]
    }

    private fun broadcastWait(attempt: Int): Long {
        val steps = longArrayOf(60_000, 300_000, 900_000, 3_600_000, 10_800_000, 28_800_000, 43_200_000)
        return steps[(attempt - 1).coerceIn(0, steps.lastIndex)]
    }

    private fun markRelay(ctx: Context, up: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("relay_down", !up).apply()
    }

    private fun topicKey(topic: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(topic.toByteArray(Charsets.UTF_8))

    private fun hex(n: Int): String = ByteArray(n).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
