package ir.virapay.app

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/** Messages buyers sent. Only the Pro build opens this. */
class InboxActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.IS_PRO) {
            finish()
            return
        }
        setContentView(R.layout.activity_inbox)
        setupTopBar(R.string.support_inbox)
        val box = findViewById<LinearLayout>(R.id.boxInbox)
        thread {
            val rows = LicenseTrade.inbox()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (rows.isNullOrEmpty()) {
                    box.addView(line(getString(R.string.support_inbox_empty), true))
                    return@runOnUiThread
                }
                for (mail in rows) {
                    val text = buildString {
                        append(mail.ticket)
                        if (mail.note.isNotBlank()) append("\n").append(mail.note)
                        append("\n").append(mail.text)
                        if (mail.filename.isNotBlank()) append("\n").append(mail.filename)
                    }
                    box.addView(line(text, false))
                }
                Fonts.apply(box)
            }
        }
    }

    private fun line(text: String, muted: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(if (muted) R.color.vp_text_secondary else R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(0, 0, 0, 28)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}
