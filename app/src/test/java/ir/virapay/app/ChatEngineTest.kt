package ir.virapay.app

import android.app.Application
import android.provider.Settings
import android.util.Base64
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ChatEngineTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private lateinit var topic: String
    private lateinit var supportPub: String
    private lateinit var supportPriv: String
    private lateinit var user: ChatEngine.Who
    private lateinit var pro: ChatEngine.Who

    @Before
    fun setUp() {
        topic = "vp" + hex(10)
        val support = rsa()
        supportPub = support.first
        supportPriv = support.second
        val userKeys = rsa()
        val proKeys = rsa()
        user = ChatEngine.Who(topic, false, hid("user"), supportPub, "", userKeys.first, userKeys.second)
        pro = ChatEngine.Who(topic, true, hid("pro"), supportPub, supportPriv, proKeys.first, proKeys.second)
        ChatEngine.relay = FakeRelay()
        ChatEngine.slot = "user"
        ctx.getSharedPreferences("virapay_chat", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        ChatEngine.relay = Ntfy
        ChatEngine.slot = "phone"
    }

    @Test
    fun sqlite_keeps_history_past_forty_and_survives_reopen() {
        ChatEngine.slot = "hist"
        val box = ChatEngine.db(ctx)
        repeat(45) { n ->
            box.insert(sample(n))
        }
        assertEquals(45, box.all().size)
        assertEquals(23, box.all().count { it.unread })
        box.close()
        val again = ChatEngine.db(ctx)
        assertEquals(45, again.all().size)
        assertEquals("پیام 44", again.all().last().text)
        val board = ChatEngine.lines(ctx, ChatActivity.MODE_BROADCAST, "")
        assertEquals("b-new", board.first().id)
        assertEquals("b-old", board.last().id)
    }

    @Test
    fun text_both_ways_ticks_dedup_read_and_outbox() {
        val fake = ChatEngine.relay as FakeRelay
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "سلام از کاربر"))
        val pending = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single()
        assertEquals(1, pending.sentCount)
        assertFalse(pending.acked)
        assertEquals(0L, pending.tried)

        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        val got = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).single()
        assertEquals("سلام از کاربر", got.text)
        assertTrue(got.unread)
        ChatEngine.sync(ctx, pro, force = false)
        assertEquals(1, ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).size)

        ChatEngine.slot = "user"
        ChatEngine.sync(ctx, user, force = false)
        assertTrue(ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single().acked)

        ChatEngine.slot = "pro"
        assertEquals("", send(pro, "pro", ChatActivity.MODE_PEER, user.self, "پاسخ پرو"))
        ChatEngine.slot = "user"
        ChatEngine.sync(ctx, user, force = false)
        val reply = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").last { it.text == "پاسخ پرو" }
        assertFalse(reply.outgoing)
        ChatEngine.markRead(ctx, user, listOf(reply.id))
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        assertTrue(ChatEngine.db(ctx).all().first { it.text == "پاسخ پرو" }.readByPeer)

        fake.clear()
        ChatEngine.slot = "user"
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "بعد از قطع"))
        fake.clear()
        ChatEngine.sync(ctx, user, force = true)
        assertTrue(fake.snapshot().any { JSONObject(it.message).optString("k") == "m" })
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        assertTrue(ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).any { it.text == "بعد از قطع" })
    }

    @Test
    fun failed_publish_stays_a_clockless_retry_until_the_relay_accepts() {
        val fake = ChatEngine.relay as FakeRelay
        fake.fail = true
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "نمی‌رود"))
        val failed = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single()
        assertEquals(0, failed.sentCount)
        assertTrue(failed.tried > 0L)
        fake.fail = false
        ChatEngine.sync(ctx, user, force = false)
        assertEquals(0, ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single().sentCount)
        ChatEngine.retry(ctx, failed.id)
        ChatEngine.sync(ctx, user, force = true)
        assertEquals(1, ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single().sentCount)
    }

    @Test
    fun files_round_trip_including_the_size_limits() {
        val small = ByteArray(1800) { (it % 251).toByte() }
        exchangeFile(small, "note.bin", "application/octet-stream", broadcast = false)
        val nearUser = ByteArray(ChatWire.USER_MAX) { (it % 251).toByte() }
        exchangeFile(nearUser, "big.bin", "application/octet-stream", broadcast = false)
        val nearBoard = ByteArray(ChatWire.BROADCAST_MAX) { (it % 251).toByte() }
        ChatEngine.slot = "pro"
        assertEquals(
            "",
            ChatEngine.send(
                ctx, pro, ChatActivity.MODE_BROADCAST, "", "همه",
                "board.bin", "application/octet-stream", ByteArrayInputStream(nearBoard), nearBoard.size.toLong(),
            ),
        )
        ChatEngine.sync(ctx, pro, force = true)
        ChatEngine.slot = "user"
        ChatEngine.sync(ctx, user, force = false)
        val line = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").last { it.filename == "board.bin" }
        val file = ChatEngine.fetch(ctx, user, line.id) { }
        assertNotNull(file)
        assertTrue(nearBoard.contentEquals(file!!.readBytes()))
        val tooBig = ChatEngine.send(ctx, user, ChatActivity.MODE_MINE, "", "", "x", "application/octet-stream", null, ChatWire.USER_MAX + 1L)
        assertEquals("file_too_big", tooBig)
    }

    @Test
    fun cancel_removes_an_unsent_file() {
        val fake = ChatEngine.relay as FakeRelay
        fake.fail = true
        val bytes = ByteArray(32) { 7 }
        ChatEngine.send(ctx, user, ChatActivity.MODE_MINE, "", "", "a.bin", "application/octet-stream", ByteArrayInputStream(bytes), bytes.size.toLong())
        val id = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").single().id
        ChatEngine.cancel(ctx, id)
        assertTrue(ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").isEmpty())
        fake.fail = false
        ChatEngine.sync(ctx, user, force = true)
        assertTrue(fake.snapshot().isEmpty())
    }

    @Test
    fun inbox_puts_unread_and_unanswered_first() {
        fun row(device: String, at: Long, unread: Int, waiting: Boolean) =
            SupportChatJson.Conversation(device, device.take(8), "", "", at, unread, waiting)
        val dev = { n: Int -> "ab".repeat(31) + "%02x".format(n) }
        val rows = listOf(
            row(dev(1), 30, 0, false),
            row(dev(2), 10, 0, true),
            row(dev(3), 20, 2, false),
            row(dev(4), 5, 0, false),
        )
        val ordered = InboxActivity.ordered(rows, null, false).map { it.device }
        assertEquals(listOf(dev(2), dev(3), dev(4), dev(1)), ordered)
        assertEquals(listOf(dev(3)), InboxActivity.ordered(rows, true, false).map { it.device })
        assertEquals(listOf(dev(2), dev(4), dev(1)), InboxActivity.ordered(rows, false, false).map { it.device })
    }

    @Test
    fun pro_assigns_one_user_code_and_the_phone_stores_it() {
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "اولین"))
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        val code = ChatEngine.userCode(ctx, user.self)
        assertTrue(code.matches(Regex("[A-HJ-NP-Z2-9]{6}")))
        assertEquals("", send(pro, "pro", ChatActivity.MODE_PEER, user.self, "پاسخ"))
        ChatEngine.slot = "user"
        ChatEngine.sync(ctx, user, force = false)
        assertEquals(code, ChatEngine.userCode(ctx, user.self))
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "دومین"))
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        assertEquals(code, ChatEngine.userCode(ctx, user.self))
    }

    @Test
    fun first_message_gives_pro_the_license_hash_without_showing_it() {
        Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ANDROID_ID, "device-1")
        val hash = LicenseManager.deviceHash(ctx)
        val expect = MessageDigest.getInstance("SHA-256")
            .digest("device-1|${ctx.packageName}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expect, hash)
        val phone = user.copy(self = hash)
        assertEquals("", send(phone, "user", ChatActivity.MODE_MINE, "", "سلام"))
        val env = JSONObject((ChatEngine.relay as FakeRelay).snapshot().first { JSONObject(it.message).optString("k") == "m" }.message)
        assertEquals(hash, env.getString("dh"))
        assertFalse(env.optString("ct").contains("سلام"))
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        val line = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, hash).single()
        assertEquals("سلام", line.text)
        assertFalse(line.text.contains(hash))
        assertEquals(hash, ChatEngine.conversations(ctx).single { it.device == hash }.device)
    }

    @Test
    fun one_dropped_poll_does_not_show_no_connection() {
        val fake = ChatEngine.relay as FakeRelay
        fake.failPoll = true
        ChatEngine.sync(ctx, user, force = false)
        assertFalse(ChatEngine.relayDown(ctx))
    }

    @Test
    fun worker_class_runs() {
        val worker = TestListenableWorkerBuilder<ChatSyncWorker>(ctx).build()
        assertEquals(Result.success(), worker.startWork().get())
    }

    @Test
    fun real_ntfy_text_and_files_both_directions() {
        ChatEngine.relay = Ntfy
        val live = "vp" + hex(12)
        user = user.copy(topic = live)
        pro = pro.copy(topic = live)
        assertEquals("", send(user, "user", ChatActivity.MODE_MINE, "", "سلام واقعی"))
        until("pro", pro) {
            ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).any { it.text == "سلام واقعی" }
        }
        until("user", user) {
            ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").any { it.text == "سلام واقعی" && it.acked }
        }
        ChatEngine.slot = "pro"
        assertEquals("", send(pro, "pro", ChatActivity.MODE_PEER, user.self, "جواب واقعی"))
        until("user", user) {
            ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").any { it.text == "جواب واقعی" }
        }
        val payload = ByteArray(48 * 1024) { (it % 251).toByte() }
        ChatEngine.slot = "user"
        assertEquals(
            "",
            ChatEngine.send(ctx, user, ChatActivity.MODE_MINE, "", "فایل", "pic.bin", "application/octet-stream", ByteArrayInputStream(payload), payload.size.toLong()),
        )
        ChatEngine.sync(ctx, user, force = true)
        until("pro", pro) {
            ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).any { it.filename == "pic.bin" && it.partCount >= 1 }
        }
        ChatEngine.slot = "pro"
        val line = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).last { it.filename == "pic.bin" }
        val saved = untilFile("pro", pro, line.id)
        assertTrue(payload.contentEquals(saved))
        val back = ByteArray(4096) { (255 - (it % 251)).toByte() }
        ChatEngine.slot = "pro"
        assertEquals(
            "",
            ChatEngine.send(ctx, pro, ChatActivity.MODE_PEER, user.self, "", "back.bin", "application/octet-stream", ByteArrayInputStream(back), back.size.toLong()),
        )
        ChatEngine.sync(ctx, pro, force = true)
        until("user", user) {
            ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").any { it.filename == "back.bin" }
        }
        ChatEngine.slot = "user"
        val replyFile = ChatEngine.lines(ctx, ChatActivity.MODE_MINE, "").last { it.filename == "back.bin" }
        assertTrue(back.contentEquals(untilFile("user", user, replyFile.id)))
        val chunked = ByteArray(ChatWire.CHUNK + 4096) { (it % 251).toByte() }
        ChatEngine.slot = "user"
        assertEquals(
            "",
            ChatEngine.send(ctx, user, ChatActivity.MODE_MINE, "", "", "two.bin", "application/octet-stream", ByteArrayInputStream(chunked), chunked.size.toLong()),
        )
        ChatEngine.sync(ctx, user, force = true)
        ChatEngine.flushNow(ctx, user)
        until("pro", pro, 90_000) {
            val row = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).lastOrNull { it.filename == "two.bin" }
            row != null && row.partCount == 2
        }
        ChatEngine.slot = "pro"
        val two = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).last { it.filename == "two.bin" }
        assertTrue(chunked.contentEquals(untilFile("pro", pro, two.id)))
    }

    @Test
    fun real_ntfy_carries_a_sealed_license_and_the_phone_checks_it() {
        val dev = hid("buyer")
        val buyer = rsa()
        val order = JSONObject().put("id", "ab".repeat(8)).put("dev", dev).put("months", 1).toString()
        val sealed = SupportMail.seal(supportPub, order)
        assertNotNull(sealed)
        val topic = "vp" + hex(12)
        val posted = Ntfy.post(
            topic,
            JSONObject().put("k", "o").put("iv", sealed!!.iv).put("ct", sealed.ct).put("wk", sealed.wk).toString(),
        )
        assertNotNull(posted)
        val rows = waitRows(topic, 1)
        val body = JSONObject(rows.first { JSONObject(it.message).optString("k") == "o" }.message)
        val opened = SupportMail.open(supportPriv, body.getString("wk"), body.getString("iv"), body.getString("ct"))
        assertEquals(order, opened)
        val token = signLicense(dev, System.currentTimeMillis() / 1000L + 86400)
        val back = SupportMail.seal(buyer.first, JSONObject().put("id", "ab".repeat(8)).put("token", token).toString())
        assertNotNull(back)
        assertNotNull(
            Ntfy.post(
                topic,
                JSONObject().put("k", "l").put("dev", dev).put("iv", back!!.iv).put("ct", back.ct).put("wk", back.wk).toString(),
            )
        )
        val delivered = waitRows(topic, 2).map { JSONObject(it.message) }.last { it.optString("k") == "l" }
        val plain = SupportMail.open(buyer.second, delivered.getString("wk"), delivered.getString("iv"), delivered.getString("ct"))
        val got = JSONObject(plain).getString("token")
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(ecPub, Base64.NO_WRAP)))
        assertTrue(OfflineLicense.inspect(got, dev, System.currentTimeMillis() / 1000L, pub) is OfflineLicense.Inspect.Valid)
        assertTrue(OfflineLicense.inspect(got, hid("other"), System.currentTimeMillis() / 1000L, pub) is OfflineLicense.Inspect.Rejected)
        val bad = LicenseManager.activate(ctx, "not-a-token")
        assertTrue(bad is LicenseManager.Result.Error)
    }

    private fun exchangeFile(bytes: ByteArray, name: String, mime: String, broadcast: Boolean) {
        ChatEngine.slot = "user"
        assertEquals(
            "",
            ChatEngine.send(ctx, user, ChatActivity.MODE_MINE, "", "", name, mime, ByteArrayInputStream(bytes), bytes.size.toLong()),
        )
        ChatEngine.sync(ctx, user, force = true)
        ChatEngine.slot = "pro"
        ChatEngine.sync(ctx, pro, force = false)
        val line = ChatEngine.lines(ctx, ChatActivity.MODE_PEER, user.self).last { it.filename == name }
        val file = ChatEngine.fetch(ctx, pro, line.id) { }
        assertNotNull(name, file)
        assertTrue(bytes.contentEquals(file!!.readBytes()))
        assertFalse(broadcast)
    }

    private fun send(who: ChatEngine.Who, slot: String, mode: String, peer: String, text: String): String {
        ChatEngine.slot = slot
        val err = ChatEngine.send(ctx, who, mode, peer, text, null, null, null, 0L)
        if (err.isEmpty()) ChatEngine.sync(ctx, who, force = true)
        return err
    }

    private fun until(slot: String, who: ChatEngine.Who, timeoutMs: Long = 60_000, pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ChatEngine.slot = slot
            ChatEngine.sync(ctx, who, force = false)
            if (pred()) return
            Thread.sleep(1000)
        }
        throw AssertionError("timed out waiting for ntfy")
    }

    private fun untilFile(slot: String, who: ChatEngine.Who, id: String): ByteArray {
        val deadline = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < deadline) {
            ChatEngine.slot = slot
            ChatEngine.sync(ctx, who, force = false)
            val file = ChatEngine.fetch(ctx, who, id) { }
            if (file != null && file.length() > 0L) return file.readBytes()
            Thread.sleep(1000)
        }
        throw AssertionError("file did not arrive")
    }

    private fun waitRows(topic: String, atLeast: Int): List<Ntfy.Msg> {
        val deadline = System.currentTimeMillis() + 30_000
        var last = emptyList<Ntfy.Msg>()
        while (System.currentTimeMillis() < deadline) {
            last = Ntfy.poll(topic, "all").orEmpty()
            if (last.size >= atLeast) return last
            Thread.sleep(1000)
        }
        throw AssertionError("ntfy returned ${last.size}")
    }

    private var ecPub: String = ""

    private fun signLicense(device: String, exp: Long): String {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        val pair = gen.generateKeyPair()
        ecPub = Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)
        val raw = OfflineLicense.canonical(device, exp)
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(pair.private)
        sig.update(raw)
        fun b64u(data: ByteArray) = Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return b64u(raw) + "." + b64u(sig.sign())
    }

    private fun sample(n: Int): ChatDb.Msg {
        val broadcast = n == 0 || n == 1
        return ChatDb.Msg(
            id = if (n == 0) "b-old" else if (n == 1) "b-new" else "m$n",
            conv = if (broadcast) "*" else "ab".repeat(32),
            kind = if (broadcast) "broadcast" else "user",
            outgoing = n % 2 == 1,
            text = "پیام $n",
            filename = "",
            mime = "",
            size = 0L,
            at = if (n == 0) 5 else if (n == 1) 20 else n.toLong(),
            state = "sent",
            parts = 1,
            sent = setOf(0),
            have = setOf(0),
            unread = n % 2 == 0,
            peerPub = "",
            attempts = 1,
            nextTry = 0L,
            readByPeer = false,
            aes = "",
            ackSent = true,
            readSent = true,
            sender = hid("user"),
            seq = n.toLong(),
        )
    }

    private fun rsa(): Pair<String, String> {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, SecureRandom())
        val pair = gen.generateKeyPair()
        return Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP) to
            Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP)
    }

    private fun hid(seed: String): String =
        MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hex(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private class FakeRelay : Relay {
        private val rows = ArrayDeque<Ntfy.Msg>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        var fail = false
        var failPoll = false
        private var seq = 0

        fun clear() = synchronized(this) { rows.clear() }

        fun snapshot(): List<Ntfy.Msg> = synchronized(this) { rows.toList() }

        override fun post(topic: String, json: String): String? = synchronized(this) {
            if (fail) return null
            val id = "m" + (++seq)
            rows.add(Ntfy.Msg(id, json, ""))
            id
        }

        override fun postBytes(topic: String, headerJson: String, body: ByteArray): String? = synchronized(this) {
            if (fail) return null
            val id = "b" + (++seq)
            blobs[id] = body
            rows.add(Ntfy.Msg(id, headerJson, "mem:$id"))
            id
        }

        override fun poll(topic: String, since: String): List<Ntfy.Msg>? {
            if (failPoll) return null
            return synchronized(this) { rows.toList() }
        }

        override fun download(url: String, onProgress: (Int) -> Unit): ByteArray? {
            onProgress(100)
            return blobs[url.removePrefix("mem:")]
        }

        override fun stream(topic: String, since: String, onMessage: (Ntfy.Msg) -> Unit): String = since
    }
}
