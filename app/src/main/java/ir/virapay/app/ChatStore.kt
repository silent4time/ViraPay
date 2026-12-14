package ir.virapay.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Full chat history on this phone. There is no message cap. */
class ChatStore(private val root: File) {
    private val lock = Any()
    private val index = File(root, "messages.json")

    data class Msg(
        val id: String,
        val peer: String,
        val dir: String,
        val kind: String,
        val text: String,
        val filename: String,
        val mime: String,
        val at: Long,
        val unread: Boolean,
        val parts: Int,
        val acked: Set<Int>,
        val have: Set<Int>,
        val pub: String,
        val resend: Boolean,
        val tried: Long,
        val sent: Set<Int> = emptySet(),
        val cancelled: Boolean = false,
    )

    init {
        root.mkdirs()
        File(root, "files").mkdirs()
        File(root, "parts").mkdirs()
    }

    fun all(): List<Msg> = synchronized(lock) { read() }

    fun unreadCount(): Int = all().count { it.unread && it.dir == "in" }

    fun get(id: String): Msg? = all().firstOrNull { it.id == id }

    fun upsert(msg: Msg) = synchronized(lock) {
        val rows = read().filterNot { it.id == msg.id }.toMutableList()
        rows.add(msg)
        write(rows)
    }

    fun update(id: String, block: (Msg) -> Msg) = synchronized(lock) {
        val rows = read()
        write(rows.map { if (it.id == id) block(it) else it })
    }

    fun markRead(ids: Set<String>) = synchronized(lock) {
        if (ids.isEmpty()) return
        write(read().map { if (it.id in ids) it.copy(unread = false) else it })
    }

    fun file(id: String): File? {
        val f = File(root, "files/$id.bin")
        return f.takeIf { it.isFile && it.length() > 0L }
    }

    fun partFile(id: String, part: Int): File {
        val dir = File(root, "parts/$id").apply { mkdirs() }
        return File(dir, "$part.bin")
    }

    fun savePart(id: String, part: Int, bytes: ByteArray) {
        partFile(id, part).writeBytes(bytes)
    }

    fun readPart(id: String, part: Int): ByteArray? {
        val f = partFile(id, part)
        return if (f.isFile) f.readBytes() else null
    }

    /** Writes files/id.bin when every plaintext part is on disk. */
    fun assemble(id: String, parts: Int): Boolean {
        if (parts <= 0) return false
        val chunks = ArrayList<ByteArray>(parts)
        var total = 0
        for (i in 0 until parts) {
            val bytes = readPart(id, i) ?: return false
            chunks.add(bytes)
            total += bytes.size
        }
        if (total <= 0) return false
        val out = File(root, "files/$id.bin")
        out.outputStream().use { stream ->
            for (chunk in chunks) stream.write(chunk)
        }
        return out.length() > 0L
    }

    fun conversations(): List<SupportChatJson.Conversation> {
        val grouped = all().filter { it.peer.length == 64 && it.kind != "broadcast" }.groupBy { it.peer }
        return grouped.map { (peer, rows) ->
            val last = rows.maxBy { it.at }
            SupportChatJson.Conversation(
                device = peer,
                label = peer.take(8),
                preview = last.text,
                filename = last.filename,
                at = last.at,
                unread = rows.count { it.unread && it.dir == "in" },
                waiting = last.kind == "user",
            )
        }
    }

    fun thread(mode: String, peer: String): List<SupportChatJson.Line> {
        val rows = all().filter { msg ->
            if (msg.cancelled) return@filter false
            when (mode) {
                ChatActivity.MODE_BROADCAST -> msg.kind == "broadcast"
                ChatActivity.MODE_PEER -> msg.peer == peer && msg.kind != "broadcast"
                else -> true
            }
        }.let { list ->
            if (mode == ChatActivity.MODE_BROADCAST) list.sortedByDescending { it.at } else list.sortedBy { it.at }
        }
        return rows.map { msg ->
            val ready = msg.filename.isBlank() || file(msg.id) != null || msg.dir == "out"
            SupportChatJson.Line(
                id = msg.id,
                kind = msg.kind,
                text = msg.text,
                filename = msg.filename,
                hasFile = msg.filename.isNotBlank() && (msg.dir == "out" || ready),
                at = msg.at,
                unread = msg.unread,
                outgoing = msg.dir == "out",
                acked = (0 until msg.parts).all { it in msg.acked },
                sentCount = msg.sent.size,
                partCount = msg.parts,
                tried = msg.tried,
            )
        }
    }

    private fun read(): List<Msg> {
        if (!index.isFile) return emptyList()
        val arr = runCatching { JSONArray(index.readText()) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Msg>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            out.add(
                Msg(
                    id = id,
                    peer = o.optString("peer"),
                    dir = o.optString("dir").ifBlank { "in" },
                    kind = o.optString("kind").ifBlank { "user" },
                    text = o.optString("text"),
                    filename = o.optString("filename"),
                    mime = o.optString("mime"),
                    at = o.optLong("at"),
                    unread = o.optBoolean("unread"),
                    parts = o.optInt("parts").coerceAtLeast(1),
                    acked = ints(o.optString("acked")),
                    have = ints(o.optString("have")),
                    pub = o.optString("pub"),
                    resend = o.optBoolean("resend"),
                    tried = o.optLong("tried"),
                    sent = ints(o.optString("sent")),
                    cancelled = o.optBoolean("cancelled"),
                )
            )
        }
        return out
    }

    private fun write(rows: List<Msg>) {
        val arr = JSONArray()
        for (msg in rows) {
            arr.put(
                JSONObject()
                    .put("id", msg.id)
                    .put("peer", msg.peer)
                    .put("dir", msg.dir)
                    .put("kind", msg.kind)
                    .put("text", msg.text)
                    .put("filename", msg.filename)
                    .put("mime", msg.mime)
                    .put("at", msg.at)
                    .put("unread", msg.unread)
                    .put("parts", msg.parts)
                    .put("acked", msg.acked.joinToString(","))
                    .put("have", msg.have.joinToString(","))
                    .put("pub", msg.pub)
                    .put("resend", msg.resend)
                    .put("tried", msg.tried)
                    .put("sent", msg.sent.joinToString(","))
                    .put("cancelled", msg.cancelled)
            )
        }
        val tmp = File(root, "messages.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(index)) {
            index.writeText(arr.toString())
            tmp.delete()
        }
    }

    private fun ints(raw: String): Set<Int> =
        raw.split(',').mapNotNull { it.toIntOrNull() }.toSet()
}
