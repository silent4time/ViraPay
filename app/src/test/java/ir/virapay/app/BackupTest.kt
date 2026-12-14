package ir.virapay.app

import android.app.Application
import android.content.Context
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BackupTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val password = "open-sesame"

    @After
    fun resetSender() {
        BackupArchive.sender = BackupArchive.Sender { which, token, chat, filename, bytes ->
            false
        }
    }

    @Test
    fun round_trip_keeps_chat_license_and_cards_and_drops_the_signing_key() {
        for (pro in listOf(false, true)) {
            seed()
            val bytes = Backup.export(ctx, password, pro = pro, iterations = 2_000)
            wipe()
            assertEquals(Backup.Status.OK, Backup.import(ctx, bytes, password, pro = pro))
            val db = ChatDb(ctx)
            assertEquals("سلام", db.get("m1")?.text)
            assertEquals("AB12CD", db.codeOf("ab".repeat(32)))
            assertTrue(byteArrayOf(9, 8, 7).contentEquals(db.readPart("m1", 0)))
            db.close()
            assertEquals("6037", ctx.getSharedPreferences("ViraPayData", Context.MODE_PRIVATE).getString("card", null))
            assertEquals("token-1", ctx.getSharedPreferences("ViraPayLicense", Context.MODE_PRIVATE).getString("token", null))
            assertEquals("order", ctx.getSharedPreferences("virapay_orders", Context.MODE_PRIVATE).getString("rows", null))
            assertNull(ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).getString("key", null))
            assertEquals("shop-bot", ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).getString("tg", null))
            wipe()
        }
    }

    @Test
    fun wrong_password_edition_and_corrupt_file_are_refused() {
        seed()
        val bytes = Backup.export(ctx, password, pro = false, iterations = 2_000)
        assertEquals(Backup.Status.WRONG_PASSWORD, Backup.import(ctx, bytes, "nope", pro = false))
        assertEquals(Backup.Status.WRONG_EDITION, Backup.import(ctx, bytes, password, pro = true))
        assertEquals(Backup.Status.CORRUPT, Backup.import(ctx, byteArrayOf(1, 2, 3, 4), password, pro = false))
        val newer = bytes.copyOf()
        newer[6] = 0x7f
        newer[7] = 0x7f
        newer[8] = 0x7f
        newer[9] = 0x7f
        assertEquals(Backup.Status.NEWER, Backup.import(ctx, newer, password, pro = false))
        assertEquals("سلام", ChatDb(ctx).get("m1")?.text)
    }

    @Test
    fun filename_uses_edition_and_jalali_digits() {
        val regular = Backup.filename(false, 1_700_000_000_000L)
        val pro = Backup.filename(true, 1_700_000_000_000L)
        assertTrue(regular.matches(Regex("ViraPay-Regular-backup-\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}\\.vpbak")))
        assertTrue(pro.matches(Regex("ViraPayPro-backup-\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}\\.vpbak")))
        assertFalse(regular.contains("/"))
        assertFalse(pro.contains(":"))
    }

    @Test
    fun auto_backup_is_scheduled_and_sent_to_the_channel() {
        seed()
        Backup.rememberPassword(ctx, password)
        try {
            WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        } catch (_: Exception) {
        }
        BackupWorker.schedule(ctx, pro = true)
        val infos = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork("vp-backup").get()
        assertTrue(infos.isNotEmpty())
        ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).edit()
            .putString("tg", "channel-token")
            .putString("tg_chat", "42")
            .putString("key", "do-not-ship-this-signing-key")
            .commit()
        var sentName = ""
        var sent = ByteArray(0)
        BackupArchive.sender = BackupArchive.Sender { which, _, _, filename, bytes ->
            sentName = filename
            sent = bytes
            which == "telegram"
        }
        assertEquals(androidx.work.ListenableWorker.Result.success(), Backup.runAuto(ctx, pro = true))
        assertTrue(sentName.startsWith("ViraPayPro-backup-"))
        assertTrue(sent.size > 40)
        assertFalse(String(sent, Charsets.ISO_8859_1).contains("do-not-ship-this-signing-key"))
        wipe()
        assertEquals(Backup.Status.OK, Backup.import(ctx, sent, password, pro = true))
        assertNull(ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).getString("key", null))
        assertEquals("channel-token", ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).getString("tg", null))
    }

    private fun seed() {
        wipe()
        val db = ChatDb(ctx)
        db.insert(
            ChatDb.Msg(
                id = "m1", conv = "ab".repeat(32), kind = "user", outgoing = true, text = "سلام",
                filename = "", mime = "", size = 0L, at = 10L, state = "sent", parts = 1,
                sent = setOf(0), have = setOf(0), unread = false, peerPub = "", attempts = 1,
                nextTry = 0L, readByPeer = false, aes = "", ackSent = true, readSent = true,
                sender = "ab".repeat(32), seq = 1L,
            )
        )
        db.writePart("m1", 0, byteArrayOf(9, 8, 7))
        db.ensureCode("ab".repeat(32))
        db.saveCode("ab".repeat(32), "AB12CD")
        db.close()
        ctx.getSharedPreferences("ViraPayData", Context.MODE_PRIVATE).edit().putString("card", "6037").commit()
        ctx.getSharedPreferences("ViraPayLicense", Context.MODE_PRIVATE).edit().putString("token", "token-1").commit()
        ctx.getSharedPreferences("virapay_orders", Context.MODE_PRIVATE).edit().putString("rows", "order").commit()
        ctx.getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).edit()
            .putString("key", "do-not-ship-this-signing-key")
            .putString("tg", "shop-bot")
            .commit()
    }

    private fun wipe() {
        for (name in listOf("virapay_chat", "virapay_support", "ViraPayPrefs", "ViraPayLicense", "virapay_buy", "virapay_orders", "virapay_issue", "ViraPayData")) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        ctx.deleteDatabase("virapay-chat-phone.db")
        java.io.File(ctx.filesDir, "chat-parts").deleteRecursively()
        java.io.File(ctx.filesDir, "support-downloads").deleteRecursively()
    }
}
