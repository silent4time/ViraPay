package ir.virapay.app

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlin.concurrent.thread

/** Pro: one row per user, plus the broadcast log. A regular phone opens its own chat. */
class InboxActivity : BaseActivity() {

    private var rows = emptyList<SupportChatJson.Conversation>()
    private var unreadOnly: Boolean? = null
    private var newestFirst = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.IS_PRO) {
            startActivity(Intent(this, ChatActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_inbox)
        setupTopBar(R.string.support_inbox)
        findViewById<View>(R.id.btnBroadcastChat).setOnClickListener {
            startActivity(Intent(this, ChatActivity::class.java).putExtra(ChatActivity.EXTRA_MODE, ChatActivity.MODE_BROADCAST))
        }
        findViewById<View>(R.id.btnSort).setOnClickListener {
            newestFirst = !newestFirst
            show()
        }
        findViewById<View>(R.id.btnFilterUnread).setOnClickListener { unreadOnly = true; show() }
        findViewById<View>(R.id.btnFilterRead).setOnClickListener { unreadOnly = false; show() }
        findViewById<View>(R.id.btnFilterAll).setOnClickListener { unreadOnly = null; show() }
        load()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.IS_PRO) load()
    }

    private fun load() {
        val box = findViewById<LinearLayout>(R.id.boxInbox)
        val cached = SupportChat.peekConversations(this)
        if (cached.isNotEmpty()) {
            rows = cached
            show()
        }
        thread {
            val loaded = SupportChat.conversations(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (loaded == null) {
                    box.removeAllViews()
                    box.addView(line(getString(R.string.support_not_ready)))
                    return@runOnUiThread
                }
                rows = loaded
                show()
            }
        }
    }

    private fun show() {
        val box = findViewById<LinearLayout>(R.id.boxInbox)
        paintFilters()
        val shown = ordered(rows, unreadOnly, newestFirst)
        box.removeAllViews()
        if (shown.isEmpty()) box.addView(line(getString(R.string.support_inbox_empty)))
        else for (row in shown) box.addView(card(row))
        Fonts.apply(box)
    }

    private fun paintFilters() {
        val unread = findViewById<MaterialButton>(R.id.btnFilterUnread)
        val read = findViewById<MaterialButton>(R.id.btnFilterRead)
        val all = findViewById<MaterialButton>(R.id.btnFilterAll)
        mark(unread, unreadOnly == true)
        mark(read, unreadOnly == false)
        mark(all, unreadOnly == null)
    }

    private fun mark(button: MaterialButton, on: Boolean) {
        button.setBackgroundColor(getColor(if (on) R.color.vp_primary else android.R.color.transparent))
        button.setTextColor(getColor(if (on) android.R.color.white else R.color.vp_text))
    }

    private fun card(row: SupportChatJson.Conversation): View {
        val card = MaterialCardView(this).apply {
            radius = dp(16).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            setStrokeColor(getColor(R.color.vp_stroke))
            setCardBackgroundColor(getColor(R.color.vp_card))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                startActivity(
                    Intent(this@InboxActivity, ChatActivity::class.java)
                        .putExtra(ChatActivity.EXTRA_MODE, ChatActivity.MODE_PEER)
                        .putExtra(ChatActivity.EXTRA_DEVICE, row.device)
                        .putExtra(ChatActivity.EXTRA_LABEL, row.label)
                )
            }
        }
        val rowBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        text.addView(TextView(this).apply {
            this.text = LicenseFormat.ltr(row.label)
            textSize = 16f
            setTextColor(getColor(R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_LTR
        })
        val preview = buildString {
            if (row.filename.isNotBlank()) append("📎 ").append(row.filename)
            if (row.preview.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(row.preview)
            }
        }
        if (preview.isNotBlank()) {
            text.addView(TextView(this).apply {
                this.text = preview
                textSize = 13f
                setTextColor(getColor(R.color.vp_text_secondary))
                textDirection = View.TEXT_DIRECTION_RTL
                maxLines = 2
            })
        }
        if (row.at > 0) {
            text.addView(TextView(this).apply {
                this.text = Jalali.format(row.at * 1000L)
                textSize = 11f
                setTextColor(getColor(R.color.vp_text_secondary))
            })
        }
        rowBox.addView(text)
        if (row.unread > 0) {
            rowBox.addView(TextView(this).apply {
                this.text = getString(R.string.support_new) + " " + Jalali.persianDigits(row.unread.toString())
                textSize = 12f
                setTextColor(getColor(R.color.vp_text))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(getColor(R.color.vp_gold))
                }
                setPadding(dp(8), dp(3), dp(8), dp(3))
            })
        }
        card.addView(rowBox)
        return card
    }

    private fun line(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(R.color.vp_text_secondary))
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(dp(8), dp(16), dp(8), dp(8))
        }
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    companion object {
        fun ordered(
            rows: List<SupportChatJson.Conversation>,
            unreadOnly: Boolean?,
            newestFirst: Boolean,
        ): List<SupportChatJson.Conversation> {
            return rows.filter { row ->
                when (unreadOnly) {
                    true -> row.unread > 0
                    false -> row.unread == 0
                    null -> true
                }
            }.sortedWith(
                compareBy<SupportChatJson.Conversation> { if (it.unread > 0 || it.waiting) 0 else 1 }
                    .thenBy { if (newestFirst) -it.at else it.at }
            )
        }
    }
}
