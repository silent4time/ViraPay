package ir.virapay.app

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONObject
import kotlin.concurrent.thread

/** Bale bot token and chat id. Runs beside Telegram; either channel can approve a receipt. */
class BaleActivity : BaseActivity() {

    private val prefs by lazy { getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE) }

    private lateinit var switchBale: SwitchMaterial
    private lateinit var etToken: TextInputEditText
    private lateinit var etChat: TextInputEditText
    private lateinit var tilToken: TextInputLayout
    private lateinit var tilChat: TextInputLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvUser: TextView
    private lateinit var cardStatus: MaterialCardView
    private lateinit var btnTest: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bale)
        setupTopBar(R.string.section_bale)

        switchBale = findViewById(R.id.switchBale)
        etToken = findViewById(R.id.etBaleToken)
        etChat = findViewById(R.id.etBaleChat)
        tilToken = findViewById(R.id.tilBaleToken)
        tilChat = findViewById(R.id.tilBaleChat)
        tvStatus = findViewById(R.id.tvBaleStatus)
        tvUser = findViewById(R.id.tvBaleUser)
        cardStatus = findViewById(R.id.cardBaleStatus)
        btnTest = findViewById(R.id.btnBaleTest)

        switchBale.isChecked = prefs.getBoolean("bale_enabled", false)
        etToken.setText(prefs.getString("bale_token", "") ?: "")
        etChat.setText(prefs.getString("bale_chat_id", "") ?: "")
        switchBale.setOnCheckedChangeListener { _, _ -> refreshStatus() }

        findViewById<MaterialButton>(R.id.btnBaleSave).setOnClickListener { save(showToast = true) }
        btnTest.setOnClickListener { testConnection() }
        refreshStatus()
    }

    private fun token(): String = etToken.text?.toString()?.trim().orEmpty()

    private fun chatId(): String = Digits.normalize(etChat.text?.toString()?.trim().orEmpty())

    private fun save(showToast: Boolean): Boolean {
        val enabled = switchBale.isChecked
        val token = token()
        val chat = chatId()
        if (enabled && (token.isEmpty() || chat.isEmpty())) {
            if (token.isEmpty()) tilToken.error = getString(R.string.bale_fill) else tilToken.error = null
            if (chat.isEmpty()) tilChat.error = getString(R.string.bale_fill) else tilChat.error = null
            toast(R.string.bale_fill)
            return false
        }
        tilToken.error = null
        tilChat.error = null
        prefs.edit()
            .putBoolean("bale_enabled", enabled)
            .putString("bale_token", token)
            .putString("bale_chat_id", chat)
            .apply()
        refreshStatus()
        if (showToast) toast(R.string.bale_saved_toast)
        return true
    }

    private fun refreshStatus() {
        val enabled = switchBale.isChecked
        val ready = token().isNotEmpty() && chatId().isNotEmpty()
        val user = prefs.getString("bale_bot_username", "").orEmpty()
        val name = prefs.getString("bale_bot_name", "").orEmpty()
        when {
            !enabled -> {
                tvStatus.setText(R.string.bale_status_off)
                tvStatus.setTextColor(Color.parseColor("#64748B"))
                cardStatus.strokeColor = Color.parseColor("#E2E8F0")
                cardStatus.setCardBackgroundColor(Color.parseColor("#FFFFFF"))
                tvUser.visibility = View.GONE
            }
            !ready -> {
                tvStatus.setText(R.string.bale_status_need)
                tvStatus.setTextColor(Color.parseColor("#64748B"))
                cardStatus.strokeColor = Color.parseColor("#E2E8F0")
                cardStatus.setCardBackgroundColor(Color.parseColor("#FFFFFF"))
                tvUser.visibility = View.GONE
            }
            else -> {
                tvStatus.setText(R.string.bale_status_saved)
                tvStatus.setTextColor(Color.parseColor("#047857"))
                cardStatus.strokeColor = Color.parseColor("#10B981")
                cardStatus.setCardBackgroundColor(Color.parseColor("#ECFDF5"))
                if (user.isNotBlank() || name.isNotBlank()) {
                    tvUser.visibility = View.VISIBLE
                    val handle = if (user.isNotBlank()) "@$user" else ""
                    tvUser.text = listOf(name, handle).filter { it.isNotBlank() }.joinToString(" ")
                    tvUser.setTextColor(Color.parseColor("#065F46"))
                } else {
                    tvUser.visibility = View.GONE
                }
            }
        }
    }

    private fun testConnection() {
        if (!save(showToast = false)) return
        val token = token()
        if (token.isEmpty()) {
            toast(R.string.bale_fill)
            return
        }
        btnTest.isEnabled = false
        btnTest.setText(R.string.bale_testing)
        thread {
            val result = try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                Python.getInstance().getModule("virapay_engine").callAttr("bale_check_token", token).toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("message", e.message ?: "خطا").toString()
            }
            runOnUiThread {
                btnTest.isEnabled = true
                btnTest.setText(R.string.bale_test)
                try {
                    val json = JSONObject(result)
                    if (json.optBoolean("ok")) {
                        val user = json.optString("username")
                        val name = json.optString("name")
                        prefs.edit()
                            .putString("bale_bot_username", user)
                            .putString("bale_bot_name", name)
                            .apply()
                        refreshStatus()
                        toast("✅ " + (if (user.isNotBlank()) "@$user" else name))
                    } else {
                        prefs.edit().putString("bale_bot_username", "").putString("bale_bot_name", "").apply()
                        refreshStatus()
                        toast("❌ " + json.optString("message"))
                    }
                } catch (_: Exception) {
                    toast(result)
                }
            }
        }
    }
}
