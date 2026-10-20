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
import java.io.File
import kotlin.concurrent.thread

/** Login to the Bale admin user account (phone + OTP), the account that sees the تایید button. */
class BaleActivity : BaseActivity() {

    private val prefs by lazy { getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE) }
    private lateinit var switchBale: SwitchMaterial
    private lateinit var etPhone: TextInputEditText
    private lateinit var etCode: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var tilPhone: TextInputLayout
    private lateinit var tilCode: TextInputLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvUser: TextView
    private lateinit var cardStatus: MaterialCardView
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var btnSend: MaterialButton
    private lateinit var btnVerify: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bale)
        setupTopBar(R.string.section_bale)

        switchBale = findViewById(R.id.switchBale)
        etPhone = findViewById(R.id.etBalePhone)
        etCode = findViewById(R.id.etBaleCode)
        etPassword = findViewById(R.id.etBalePassword)
        tilPhone = findViewById(R.id.tilBalePhone)
        tilCode = findViewById(R.id.tilBaleCode)
        tvStatus = findViewById(R.id.tvBaleStatus)
        tvUser = findViewById(R.id.tvBaleUser)
        cardStatus = findViewById(R.id.cardBaleStatus)
        btnDisconnect = findViewById(R.id.btnBaleDisconnect)
        btnSend = findViewById(R.id.btnBaleSend)
        btnVerify = findViewById(R.id.btnBaleVerify)

        switchBale.isChecked = prefs.getBoolean("bale_enabled", false)
        etPhone.setText(prefs.getString("bale_phone", "") ?: "")
        switchBale.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("bale_enabled", checked).apply()
            refreshStatus()
        }
        btnSend.setOnClickListener { sendCode() }
        btnVerify.setOnClickListener { verifyCode() }
        btnDisconnect.setOnClickListener {
            File(filesDir, "bale_admin.session").delete()
            prefs.edit().putString("bale_user_name", "").putString("bale_user_id", "").apply()
            refreshStatus()
            toast("اتصال بله قطع شد")
        }
        refreshStatus()
    }

    private fun phone(): String = Digits.normalize(etPhone.text?.toString()?.trim().orEmpty())

    private fun sessionFile() = File(filesDir, "bale_admin.session")

    private fun refreshStatus() {
        val enabled = switchBale.isChecked
        val ready = sessionFile().let { it.exists() && it.length() > 0 }
        val name = prefs.getString("bale_user_name", "").orEmpty()
        when {
            !enabled -> {
                tvStatus.setText(R.string.bale_status_off)
                tvStatus.setTextColor(Color.parseColor("#64748B"))
                cardStatus.strokeColor = Color.parseColor("#E2E8F0")
                cardStatus.setCardBackgroundColor(Color.parseColor("#FFFFFF"))
                tvUser.visibility = View.GONE
                btnDisconnect.visibility = View.GONE
            }
            !ready -> {
                tvStatus.setText(R.string.bale_status_need)
                tvStatus.setTextColor(Color.parseColor("#64748B"))
                cardStatus.strokeColor = Color.parseColor("#E2E8F0")
                cardStatus.setCardBackgroundColor(Color.parseColor("#FFFFFF"))
                tvUser.visibility = View.GONE
                btnDisconnect.visibility = View.GONE
            }
            else -> {
                tvStatus.setText(R.string.bale_status_saved)
                tvStatus.setTextColor(Color.parseColor("#047857"))
                cardStatus.strokeColor = Color.parseColor("#10B981")
                cardStatus.setCardBackgroundColor(Color.parseColor("#ECFDF5"))
                tvUser.visibility = if (name.isBlank()) View.GONE else View.VISIBLE
                tvUser.text = name
                tvUser.setTextColor(Color.parseColor("#065F46"))
                btnDisconnect.visibility = View.VISIBLE
            }
        }
    }

    private fun ensurePython() {
        if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
    }

    private fun sendCode() {
        val phone = phone()
        if (phone.isEmpty()) {
            tilPhone.error = getString(R.string.bale_fill)
            return
        }
        tilPhone.error = null
        prefs.edit().putString("bale_phone", phone).putBoolean("bale_enabled", switchBale.isChecked).apply()
        btnSend.isEnabled = false
        btnSend.setText(R.string.bale_testing)
        val dir = filesDir.absolutePath
        thread {
            val result = try {
                ensurePython()
                Python.getInstance().getModule("bale_account").callAttr("send_login_code", dir, phone).toString()
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "خطا").toString()
            }
            runOnUiThread {
                btnSend.isEnabled = true
                btnSend.setText(R.string.bale_send_code)
                val json = JSONObject(result)
                val message = json.optString("message")
                if (json.optString("status") == "code_sent") toast("📩 $message") else toast("❌ $message")
            }
        }
    }

    private fun verifyCode() {
        val code = Digits.normalize(etCode.text?.toString()?.trim().orEmpty())
        if (code.isEmpty()) {
            tilCode.error = getString(R.string.bale_fill_code)
            return
        }
        tilCode.error = null
        btnVerify.isEnabled = false
        btnVerify.setText(R.string.bale_testing)
        val dir = filesDir.absolutePath
        val password = etPassword.text?.toString()?.trim().orEmpty()
        thread {
            val result = try {
                ensurePython()
                Python.getInstance().getModule("bale_account")
                    .callAttr("verify_login_code", dir, code, password).toString()
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "خطا").toString()
            }
            runOnUiThread {
                btnVerify.isEnabled = true
                btnVerify.setText(R.string.bale_verify)
                val json = JSONObject(result)
                when (json.optString("status")) {
                    "success" -> {
                        val name = json.optString("name")
                        val username = json.optString("username")
                        val shown = if (username.isNotBlank()) "@$username" else name
                        prefs.edit()
                            .putBoolean("bale_enabled", true)
                            .putString("bale_user_name", shown)
                            .putString("bale_user_id", json.optString("id"))
                            .apply()
                        switchBale.isChecked = true
                        refreshStatus()
                        toast("✅ $shown")
                    }
                    "2fa_needed" -> toast("🔐 " + json.optString("message"))
                    else -> toast("❌ " + json.optString("message"))
                }
            }
        }
    }
}
