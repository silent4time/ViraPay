package ir.virapay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportChatJsonTest {
    @Test
    fun limits_fit_the_ntfy_relay() {
        assertEquals(5 * 1024 * 1024, SupportChatJson.USER_FILE_MAX)
        assertEquals(12 * 1024 * 1024, SupportChatJson.BROADCAST_FILE_MAX)
        assertTrue(ChatWire.CHUNK < 2 * 1024 * 1024)
        assertTrue(ChatWire.USER_MAX + ChatWire.BROADCAST_MAX < 20 * 1024 * 1024)
    }

    @Test
    fun thread_keeps_file_and_unread() {
        val json = """
            {"ok":true,"messages":[
              {"id":"m3","kind":"user","text":"سلام","filename":"a.jpg","has_file":true,"created_at":10,"unread":false},
              {"id":"r4","kind":"reply","text":"دیده شد","filename":"","has_file":0,"created_at":11,"unread":1},
              {"id":"r9","kind":"broadcast","text":"اطلاع","filename":"n.bin","has_file":true,"created_at":12,"unread":true}
            ]}
        """.trimIndent()
        val lines = SupportChatJson.thread(json)
        assertEquals(listOf("user", "reply", "broadcast"), lines.map { it.kind })
        assertTrue(lines[0].hasFile)
        assertEquals("a.jpg", lines[0].filename)
        assertFalse(lines[1].hasFile)
        assertTrue(lines[1].unread)
        assertTrue(lines[2].hasFile)
    }

    @Test
    fun conversations_drop_a_short_device() {
        val json = """
            {"unread":2,"latest":"سلام","conversations":[
              {"device":"${"ab".repeat(32)}","label":"abababab","preview":"سلام","filename":"","created_at":5,"unread":2},
              {"device":"short","label":"x","preview":"","filename":"","created_at":1,"unread":1}
            ]}
        """.trimIndent()
        val rows = SupportChatJson.conversations(json)
        assertEquals(1, rows.size)
        assertEquals(2, rows[0].unread)
        assertEquals(2, SupportChatJson.unread(json).count)
        assertEquals("سلام", SupportChatJson.unread(json).latest)
    }
}
