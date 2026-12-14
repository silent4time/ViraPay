package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatWireTest {
    @Test
    fun chunks_cover_the_file_without_passing_the_attachment_cap() {
        assertEquals(1, ChatWire.partCount(0))
        assertEquals(1, ChatWire.partCount(ChatWire.CHUNK.toLong()))
        assertEquals(5, ChatWire.partCount(ChatWire.USER_MAX.toLong()))
        assertEquals(12, ChatWire.partCount(ChatWire.BROADCAST_MAX.toLong()))
        assertTrue(ChatWire.partCount((ChatWire.BROADCAST_MAX + 1).toLong()) > 12)
    }

    @Test
    fun frame_round_trip_keeps_the_file_bytes() {
        val header = """{"text":"سلام","name":"a.jpg"}""".toByteArray()
        val file = byteArrayOf(1, 2, 3, 9, 8)
        val back = ChatWire.unframe(ChatWire.frame(header, file))
        assertEquals(String(header), String(back!!.first))
        assertEquals(file.toList(), back.second.toList())
    }

    @Test
    fun history_keeps_more_than_forty_messages_and_the_file() {
        val root = File.createTempFile("chat", "dir")
        root.delete()
        val store = ChatStore(root)
        repeat(45) { n ->
            store.upsert(
                ChatStore.Msg(
                    id = "m$n",
                    peer = "ab".repeat(32),
                    dir = if (n % 2 == 0) "in" else "out",
                    kind = "user",
                    text = "پیام $n",
                    filename = "",
                    mime = "",
                    at = n.toLong(),
                    unread = n % 2 == 0,
                    parts = 1,
                    acked = emptySet(),
                    have = setOf(0),
                    pub = "",
                    resend = false,
                    tried = 0L,
                )
            )
        }
        assertEquals(45, store.all().size)
        assertEquals(23, store.unreadCount())
        store.savePart("file1", 0, byteArrayOf(9, 9, 9))
        assertTrue(store.assemble("file1", 1))
        assertTrue(store.file("file1")!!.readBytes().contentEquals(byteArrayOf(9, 9, 9)))
        store.upsert(
            ChatStore.Msg("new", "*", "out", "broadcast", "تازه", "", "", 20, false, 1, emptySet(), setOf(0), "", false, 0L)
        )
        store.upsert(
            ChatStore.Msg("old", "*", "out", "broadcast", "کهنه", "", "", 5, false, 1, emptySet(), setOf(0), "", false, 0L)
        )
        val board = store.thread(ChatActivity.MODE_BROADCAST, "")
        assertEquals("new", board.first().id)
        assertEquals("old", board.last().id)
        root.deleteRecursively()
    }
}
