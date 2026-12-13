package ir.virapay.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
            val ok = SupportMail.broadcast(text)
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
            val inbox = SupportMail.inbox(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                box.removeAllViews()
                if (inbox == null) {
                    box.addView(line(getString(R.string.support_not_ready), true))
                    return@runOnUiThread
                }
                if (inbox.isEmpty()) {
                    box.addView(line(getString(R.string.support_inbox_empty), true))
                    return@runOnUiThread
                }
                for (mail in inbox) {
                    box.addView(line(mail.text, false))
                    box.addView(copyButton(R.string.copy_device, mail.device))
                    val license = licenseIn(mail.text)
                    if (license != null) box.addView(copyButton(R.string.copy_license, license))
                    if (mail.reply.isNotBlank()) {
                        box.addView(line(getString(R.string.support_reply) + ": " + mail.reply, true))
                    }
                    val reply = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                    reply.text = getString(R.string.support_reply)
                    reply.setOnClickListener { askReply(mail) }
                    box.addView(reply)
                }
                Fonts.apply(box)
            }
        }
    }

    private fun askReply(mail: SupportMail.Item) {
        val input = TextInputEditText(this)
        input.hint = getString(R.string.support_reply_hint)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(mail.device)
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
                    val ok = SupportMail.reply(this, mail.id, mail.device, mail.pub, text)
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

    private fun copyButton(label: Int, value: String): MaterialButton {
        return MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(label)
            setOnClickListener {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clip.setPrimaryClip(ClipData.newPlainText("virapay", value))
                toast(R.string.copied)
            }
        }
    }

    private fun licenseIn(text: String): String? {
        return text.lineSequence().map { it.trim() }.firstOrNull { line ->
            val parts = line.split('.')
            parts.size == 2 && parts[0].length > 20 && parts[1].length > 20
        }
    }

    private fun line(text: String, muted: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(if (muted) R.color.vp_text_secondary else R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_RTL
            setTextIsSelectable(true)
            setPadding(0, 0, 0, 18)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}
