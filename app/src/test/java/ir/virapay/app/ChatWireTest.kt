package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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

}
