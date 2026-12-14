package ir.virapay.app

import org.json.JSONObject

/** Parses support-chat JSON. No Android types, so unit tests can run it. */
object SupportChatJson {
    const val USER_FILE_MAX = ChatWire.USER_MAX
    const val BROADCAST_FILE_MAX = ChatWire.BROADCAST_MAX

    data class Line(
        val id: String,
        val kind: String,
        val text: String,
        val filename: String,
        val hasFile: Boolean,
        val at: Long,
        val unread: Boolean,
        val outgoing: Boolean = false,
        val acked: Boolean = false,
        val sentCount: Int = 0,
        val partCount: Int = 1,
        val tried: Long = 0L,
        val mime: String = "",
        val size: Long = 0L,
    )

    data class Conversation(
        val device: String,
        val label: String,
        val preview: String,
        val filename: String,
        val at: Long,
        val unread: Int,
        val waiting: Boolean = false,
    )

    data class Unread(val count: Int, val latest: String, val conversations: List<Conversation>)

    fun thread(json: String): List<Line> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("messages") ?: return emptyList()
        val out = ArrayList<Line>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val id = row.optString("id")
            if (id.isBlank()) continue
            out.add(
                Line(
                    id = id,
                    kind = row.optString("kind").ifBlank { "user" },
                    text = row.optString("text"),
                    filename = row.optString("filename"),
                    hasFile = row.optBoolean("has_file") || row.optInt("has_file") == 1,
                    at = row.optLong("created_at"),
                    unread = row.optBoolean("unread") || row.optInt("unread") == 1,
                )
            )
        }
        return out
    }

    fun conversations(json: String): List<Conversation> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("conversations") ?: return emptyList()
        val out = ArrayList<Conversation>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val device = row.optString("device")
            if (device.length != 64) continue
            out.add(
                Conversation(
                    device = device,
                    label = row.optString("label").ifBlank { device.take(8) },
                    preview = row.optString("preview"),
                    filename = row.optString("filename"),
                    at = row.optLong("created_at"),
                    unread = row.optInt("unread"),
                )
            )
        }
        return out
    }

    fun unread(json: String): Unread {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return Unread(0, "", emptyList())
        return Unread(root.optInt("unread"), root.optString("latest"), conversations(json))
    }
}
