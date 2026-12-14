package ir.virapay.app

import android.content.Context
import java.io.File
import java.io.InputStream
import kotlin.concurrent.thread

/** Screen-facing chat API. History is SQLite; ntfy.sh is only the relay. */
object SupportChat {
    fun cachedUnread(ctx: Context): Int = ChatEngine.unread(ctx)

    fun cachedLatest(ctx: Context): String = ChatEngine.latest(ctx)

    fun refreshUnread(ctx: Context): Int? {
        val who = ChatEngine.who(ctx) ?: return if (ChatEngine.unread(ctx) == 0 && ChatEngine.db(ctx).all().isEmpty()) null else ChatEngine.unread(ctx)
        ChatEngine.sync(ctx, who, force = false)
        return ChatEngine.unread(ctx)
    }

    fun conversations(ctx: Context): List<SupportChatJson.Conversation>? {
        if (!BuildConfig.IS_PRO) return emptyList()
        val who = ChatEngine.who(ctx)
        if (who != null) ChatEngine.sync(ctx, who, force = false)
        val rows = ChatEngine.conversations(ctx)
        if (who == null && rows.isEmpty()) return null
        return rows
    }

    fun peekConversations(ctx: Context): List<SupportChatJson.Conversation> {
        if (!BuildConfig.IS_PRO) return emptyList()
        return ChatEngine.conversations(ctx)
    }

    fun thread(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line>? {
        val who = ChatEngine.who(ctx)
        if (who == null && ChatEngine.db(ctx).all().isEmpty()) return null
        if (who != null) ChatEngine.sync(ctx, who, force = false)
        return ChatEngine.lines(ctx, mode, peer)
    }

    fun peek(ctx: Context, mode: String, peer: String): List<SupportChatJson.Line> =
        ChatEngine.lines(ctx, mode, peer)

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
        val who = ChatEngine.who(ctx) ?: return "not_ready"
        val err = ChatEngine.send(ctx, who, mode, peer, text, filename, mime, stream, length)
        if (err.isNotEmpty()) return err
        thread(name = "vp-chat-out", isDaemon = true) {
            ChatEngine.flushNow(ctx.applicationContext, who)
        }
        ChatEngine.kick(ctx)
        return ""
    }

    fun cancel(ctx: Context, id: String) = ChatEngine.cancel(ctx, id)

    fun retry(ctx: Context, id: String) {
        val who = ChatEngine.who(ctx) ?: return
        ChatEngine.retry(ctx, id)
        thread(name = "vp-chat-out", isDaemon = true) {
            ChatEngine.flushNow(ctx.applicationContext, who)
        }
    }

    fun markRead(ctx: Context, mode: String, ids: List<String>) {
        val who = ChatEngine.who(ctx) ?: return
        ChatEngine.markRead(ctx, who, ids)
    }

    fun download(ctx: Context, id: String, filename: String, asAdmin: Boolean, deviceId: String): File? =
        ChatEngine.db(ctx).file(id)

    fun collect(ctx: Context, id: String): File? {
        val who = ChatEngine.who(ctx) ?: return ChatEngine.db(ctx).file(id)
        return ChatEngine.fetch(ctx, who, id) { }
    }

    fun fetch(ctx: Context, id: String, onProgress: (Int) -> Unit): File? {
        val who = ChatEngine.who(ctx) ?: return ChatEngine.db(ctx).file(id)
        return ChatEngine.fetch(ctx, who, id, onProgress)
    }

    fun sync(ctx: Context) {
        val who = ChatEngine.who(ctx) ?: return
        ChatEngine.sync(ctx, who, force = false)
    }

    fun follow(ctx: Context, onIncoming: (String) -> Unit = {}) {
        val who = ChatEngine.who(ctx) ?: return
        ChatEngine.follow(ctx, who, onIncoming)
    }

    fun userCode(ctx: Context, device: String): String = ChatEngine.userCode(ctx, device)

    fun relayDown(ctx: Context): Boolean = ChatEngine.relayDown(ctx)
}
