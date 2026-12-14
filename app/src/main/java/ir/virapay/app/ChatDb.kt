package ir.virapay.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Local SQLite history. The relay is only a copy until this table has the message. */
class ChatDb(ctx: Context, slot: String = "phone") :
    SQLiteOpenHelper(ctx.applicationContext, "virapay-chat-$slot.db", null, 2) {
    private val files = if (slot == "phone") {
        ctx.applicationContext.filesDir
    } else {
        File(ctx.applicationContext.filesDir, "chat-$slot")
    }

    data class Msg(
        val id: String,
        val conv: String,
        val kind: String,
        val outgoing: Boolean,
        val text: String,
        val filename: String,
        val mime: String,
        val size: Long,
        val at: Long,
        val state: String,
        val parts: Int,
        val sent: Set<Int>,
        val have: Set<Int>,
        val unread: Boolean,
        val peerPub: String,
        val attempts: Int,
        val nextTry: Long,
        val readByPeer: Boolean,
        val aes: String,
        val ackSent: Boolean,
        val readSent: Boolean,
        val sender: String,
        val seq: Long,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
              id TEXT PRIMARY KEY,
              conv TEXT NOT NULL,
              kind TEXT NOT NULL,
              outgoing INTEGER NOT NULL,
              body TEXT NOT NULL,
              filename TEXT NOT NULL,
              mime TEXT NOT NULL,
              bytes INTEGER NOT NULL,
              created_at INTEGER NOT NULL,
              state TEXT NOT NULL,
              parts INTEGER NOT NULL,
              sent TEXT NOT NULL,
              have TEXT NOT NULL,
              unread INTEGER NOT NULL,
              peer_pub TEXT NOT NULL,
              attempts INTEGER NOT NULL,
              next_try INTEGER NOT NULL,
              read_by_peer INTEGER NOT NULL,
              aes TEXT NOT NULL,
              ack_sent INTEGER NOT NULL,
              read_sent INTEGER NOT NULL,
              sender TEXT NOT NULL,
              seq INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE user_codes (
              device TEXT PRIMARY KEY,
              code TEXT NOT NULL UNIQUE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE part_url (
              id TEXT NOT NULL,
              part INTEGER NOT NULL,
              url TEXT NOT NULL,
              env TEXT NOT NULL,
              PRIMARY KEY (id, part)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS user_codes (
                  device TEXT PRIMARY KEY,
                  code TEXT NOT NULL UNIQUE
                )
                """.trimIndent()
            )
        }
    }

    fun codeOf(device: String): String? {
        if (device.isBlank()) return null
        readableDatabase.query("user_codes", arrayOf("code"), "device=?", arrayOf(device), null, null, null).use { c ->
            if (!c.moveToFirst()) return null
            return c.getString(0)
        }
    }

    fun saveCode(device: String, code: String) {
        if (device.isBlank() || code.isBlank()) return
        val cv = ContentValues()
        cv.put("device", device)
        cv.put("code", code)
        writableDatabase.insertWithOnConflict("user_codes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun ensureCode(device: String): String {
        codeOf(device)?.let { return it }
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = java.security.SecureRandom()
        repeat(8) {
            val code = buildString(6) { repeat(6) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
            val cv = ContentValues()
            cv.put("device", device)
            cv.put("code", code)
            val row = writableDatabase.insertWithOnConflict("user_codes", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            if (row != -1L) return code
            codeOf(device)?.let { return it }
        }
        return codeOf(device).orEmpty()
    }

    fun insert(msg: Msg): Boolean {
        val n = writableDatabase.insertWithOnConflict("messages", null, values(msg), SQLiteDatabase.CONFLICT_IGNORE)
        return n != -1L
    }

    fun update(id: String, block: (Msg) -> Msg) {
        val cur = get(id) ?: return
        writableDatabase.update("messages", values(block(cur)), "id=?", arrayOf(id))
    }

    fun get(id: String): Msg? {
        readableDatabase.query("messages", null, "id=?", arrayOf(id), null, null, null).use { c ->
            if (!c.moveToFirst()) return null
            return read(c)
        }
    }

    fun all(): List<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.query("messages", null, null, null, null, null, "created_at ASC, seq ASC").use { c ->
            while (c.moveToNext()) out.add(read(c))
        }
        return out
    }

    fun delete(id: String) {
        writableDatabase.delete("messages", "id=?", arrayOf(id))
        writableDatabase.delete("part_url", "id=?", arrayOf(id))
        partDir(id).deleteRecursively()
        file(id)?.delete()
        assembled(id).delete()
    }

    fun writePart(id: String, part: Int, bytes: ByteArray) {
        val dir = partDir(id)
        dir.mkdirs()
        File(dir, "$part.bin").writeBytes(bytes)
        writableDatabase.delete("part_url", "id=? AND part=?", arrayOf(id, part.toString()))
    }

    fun readPart(id: String, part: Int): ByteArray? {
        val f = File(partDir(id), "$part.bin")
        if (!f.exists()) return null
        return f.readBytes()
    }

    fun saveUrl(id: String, part: Int, url: String, env: String) {
        val cv = ContentValues()
        cv.put("id", id)
        cv.put("part", part)
        cv.put("url", url)
        cv.put("env", env)
        writableDatabase.insertWithOnConflict("part_url", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun url(id: String, part: Int): Pair<String, String>? {
        readableDatabase.query("part_url", arrayOf("url", "env"), "id=? AND part=?", arrayOf(id, part.toString()), null, null, null).use { c ->
            if (!c.moveToFirst()) return null
            return c.getString(0) to c.getString(1)
        }
    }

    fun assemble(id: String, parts: Int, name: String): File? {
        if (parts <= 0) return null
        file(id)?.let { return it }
        val out = assembled(id)
        if (out.exists() && out.length() > 0L) return out
        out.parentFile?.mkdirs()
        out.outputStream().use { stream ->
            for (part in 0 until parts) {
                val bytes = readPart(id, part) ?: return null
                stream.write(bytes)
            }
        }
        if (name.isNotBlank()) {
            val named = File(out.parentFile, id + "-" + name.take(60))
            if (out.renameTo(named)) return named
        }
        return out
    }

    fun file(id: String): File? {
        val dir = File(files, "support-downloads")
        val matches = dir.listFiles { f -> f.name == id || f.name.startsWith("$id-") } ?: return null
        return matches.firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun assembled(id: String) = File(files, "support-downloads/$id")

    private fun partDir(id: String) = File(files, "chat-parts/$id")

    private fun values(msg: Msg): ContentValues {
        val cv = ContentValues()
        cv.put("id", msg.id)
        cv.put("conv", msg.conv)
        cv.put("kind", msg.kind)
        cv.put("outgoing", if (msg.outgoing) 1 else 0)
        cv.put("body", msg.text)
        cv.put("filename", msg.filename)
        cv.put("mime", msg.mime)
        cv.put("bytes", msg.size)
        cv.put("created_at", msg.at)
        cv.put("state", msg.state)
        cv.put("parts", msg.parts)
        cv.put("sent", msg.sent.sorted().joinToString(","))
        cv.put("have", msg.have.sorted().joinToString(","))
        cv.put("unread", if (msg.unread) 1 else 0)
        cv.put("peer_pub", msg.peerPub)
        cv.put("attempts", msg.attempts)
        cv.put("next_try", msg.nextTry)
        cv.put("read_by_peer", if (msg.readByPeer) 1 else 0)
        cv.put("aes", msg.aes)
        cv.put("ack_sent", if (msg.ackSent) 1 else 0)
        cv.put("read_sent", if (msg.readSent) 1 else 0)
        cv.put("sender", msg.sender)
        cv.put("seq", msg.seq)
        return cv
    }

    private fun read(c: android.database.Cursor): Msg {
        fun s(name: String) = c.getString(c.getColumnIndexOrThrow(name))
        fun i(name: String) = c.getInt(c.getColumnIndexOrThrow(name))
        fun l(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
        return Msg(
            id = s("id"),
            conv = s("conv"),
            kind = s("kind"),
            outgoing = i("outgoing") == 1,
            text = s("body"),
            filename = s("filename"),
            mime = s("mime"),
            size = l("bytes"),
            at = l("created_at"),
            state = s("state"),
            parts = i("parts"),
            sent = mask(s("sent")),
            have = mask(s("have")),
            unread = i("unread") == 1,
            peerPub = s("peer_pub"),
            attempts = i("attempts"),
            nextTry = l("next_try"),
            readByPeer = i("read_by_peer") == 1,
            aes = s("aes"),
            ackSent = i("ack_sent") == 1,
            readSent = i("read_sent") == 1,
            sender = s("sender"),
            seq = l("seq"),
        )
    }

    private fun mask(raw: String): Set<Int> =
        raw.split(',').mapNotNull { it.toIntOrNull() }.toSet()
}
