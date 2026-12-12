package ir.virapay.app

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlin.concurrent.thread

/** Messages buyers sent, with a reply and a broadcast. Only the Pro build opens this. */
class InboxActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.IS_PRO) {
            finish()
            return
        }
        setContentView(R.layout.activity_inbox)
        setupTopBar(R.string.support_inbox)
        findViewById<MaterialButton>(R.id.btnBroadcast).setOnClickListener { sendBroadcast() }
        load()
    }

    private fun sendBroadcast() {
        val field = findViewById<TextInputEditText>(R.id.etBroadcast)
        val text = field.text?.toString().orEmpty().trim()
        if (text.isEmpty()) {
            toast(R.string.message_empty)
            return
        }
        thread {
            val ok = LicenseTrade.broadcast(text)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                toast(if (ok) R.string.support_broadcast_ok else R.string.support_broadcast_fail)
                if (ok) {
                    field.setText("")
                    load()
                }
            }
        }
    }

    private fun load() {
        val box = findViewById<LinearLayout>(R.id.boxInbox)
        box.removeAllViews()
        thread {
            val inbox = LicenseTrade.inbox()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                box.removeAllViews()
                if (inbox == null) {
                    box.addView(line(getString(R.string.support_inbox_empty), true))
                    return@runOnUiThread
                }
                val broadcasts = inbox.replies.filter { it.ticket == "*" }
                if (broadcasts.isNotEmpty()) {
                    box.addView(line(getString(R.string.support_broadcasts), false))
                    for (note in broadcasts) box.addView(line(note.text, true))
                }
                if (inbox.messages.isEmpty() && broadcasts.isEmpty()) {
                    box.addView(line(getString(R.string.support_inbox_empty), true))
                    return@runOnUiThread
                }
                for (mail in inbox.messages) {
                    val text = buildString {
                        append(mail.ticket)
                        if (mail.note.isNotBlank()) append("\n").append(mail.note)
                        append("\n").append(mail.text)
                        if (mail.filename.isNotBlank()) append("\n").append(mail.filename)
                    }
                    box.addView(line(text, false))
                    for (reply in inbox.replies.filter { it.ticket == mail.ticket }) {
                        box.addView(line(getString(R.string.support_reply) + ": " + reply.text, true))
                    }
                    val reply = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                    reply.text = getString(R.string.support_reply)
                    reply.setOnClickListener { askReply(mail.ticket) }
                    box.addView(reply)
                }
                Fonts.apply(box)
            }
        }
    }

    private fun askReply(ticket: String) {
        val input = TextInputEditText(this)
        input.hint = getString(R.string.support_reply_hint)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(ticket)
            .setView(input)
            .setPositiveButton(R.string.support_reply, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString().orEmpty().trim()
                if (text.isEmpty()) {
                    toast(R.string.message_empty)
                    return@setOnClickListener
                }
                thread {
                    val ok = LicenseTrade.reply(ticket, text)
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        toast(if (ok) R.string.support_reply_ok else R.string.support_reply_fail)
                        if (ok) {
                            dialog.dismiss()
                            load()
                        }
                    }
                }
            }
        }
        showWithFont(dialog)
    }

    private fun line(text: String, muted: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(if (muted) R.color.vp_text_secondary else R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(0, 0, 0, 18)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}
