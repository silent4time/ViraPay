package ir.virapay.app

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Telegram login activity with full support for:
 * - Zero-config login (official Telegram credentials as default)
 * - 2-Factor Authentication (2FA / Cloud Password)
 * - High-visibility instant connection dialog & status badge
 * - Account logout / disconnect capability
 */
class TelegramActivity : BaseActivity() {

    private val prefs by lazy { getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE) }

    private lateinit var etApiId: TextInputEditText
    private lateinit var etApiHash: TextInputEditText
    private lateinit var etPhone: TextInputEditText
    private lateinit var etOtp: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var tilPassword: TextInputLayout
    private lateinit var tilOtp: TextInputLayout
    private lateinit var btnSendCode: MaterialButton
    private lateinit var btnVerifyCode: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var tvSessionUser: TextView
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var btnToggleAdvanced: View
    private lateinit var layoutAdvanced: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_telegram)
        setupTopBar(R.string.section_telegram)

        etApiId = findViewById(R.id.etApiId)
        etApiHash = findViewById(R.id.etApiHash)
        etPhone = findViewById(R.id.etPhone)
        etOtp = findViewById(R.id.etOtp)
        etPassword = findViewById(R.id.etPassword)
        tilPassword = findViewById(R.id.tilPassword)
        tilOtp = findViewById(R.id.tilOtp)
        btnSendCode = findViewById(R.id.btnSendCode)
        btnVerifyCode = findViewById(R.id.btnVerifyCode)
        tvStatus = findViewById(R.id.tvSessionStatus)
        tvSessionUser = findViewById(R.id.tvSessionUser)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        btnToggleAdvanced = findViewById(R.id.btnToggleAdvanced)
        layoutAdvanced = findViewById(R.id.layoutAdvanced)

        etApiId.setText(prefs.getString("api_id", ""))
        etApiHash.setText(prefs.getString("api_hash", ""))
        etPhone.setText(prefs.getString("phone", ""))

        updateSessionStatus()
        checkActiveSessionAsync()

        btnToggleAdvanced.setOnClickListener {
            layoutAdvanced.visibility = if (layoutAdvanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        btnSendCode.setOnClickListener { sendCode() }
        btnVerifyCode.setOnClickListener { verifyCode() }
        btnDisconnect.setOnClickListener { confirmDisconnect() }
    }

    override fun onResume() {
        super.onResume()
        updateSessionStatus()
        checkActiveSessionAsync()
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun updateSessionStatus() {
        val sessionFile = File(filesDir, "virapay_session.session")
        val isAuth = prefs.getBoolean("telegram_authorized", false) && sessionFile.exists() && sessionFile.length() > 0
        val userName = prefs.getString("telegram_user_name", "").orEmpty()
        val userId = prefs.getString("telegram_user_id", "").orEmpty()

        if (isAuth) {
            tvStatus.text = "✅ اکانت تلگرام متصل و فعال است"
            tvStatus.setTextColor(Color.parseColor("#10B981"))
            tvSessionUser.visibility = View.VISIBLE
            val displayTitle = if (userName.isNotBlank()) userName else "اکانت تلگرام"
            val displayId = if (userId.isNotBlank()) " | شناسه: $userId" else ""
            tvSessionUser.text = "👤 $displayTitle$displayId"
            btnDisconnect.visibility = View.VISIBLE
            btnVerifyCode.text = "تغییر / اتصال مجدد به تلگرام 🔐"
        } else {
            tvStatus.text = "⚪ اکانت تلگرام متصل نیست (جهت فعال‌سازی وارد شوید)"
            tvStatus.setTextColor(Color.parseColor("#94A3B8"))
            tvSessionUser.visibility = View.GONE
            btnDisconnect.visibility = View.GONE
            btnVerifyCode.text = "تایید و اتصال به تلگرام 🔐"
        }
    }

    private fun checkActiveSessionAsync() {
        val sessionFile = File(filesDir, "virapay_session.session")
        if (!sessionFile.exists() || sessionFile.length() == 0L) {
            prefs.edit().putBoolean("telegram_authorized", false).apply()
            updateSessionStatus()
            return
        }

        thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val py = Python.getInstance().getModule("virapay_engine")
                val dir = filesDir.absolutePath
                val (id, hash, _) = inputs(validatePhone = false) ?: return@thread
                val resStr = py.callAttr("check_session_status", dir, id, hash).toString()
                val json = JSONObject(resStr)
                val connected = json.optBoolean("connected", false)
                val user = json.optJSONObject("user")

                prefs.edit().putBoolean("telegram_authorized", connected).apply()
                if (connected && user != null) {
                    prefs.edit()
                        .putString("telegram_user_name", user.optString("name", ""))
                        .putString("telegram_user_id", user.optString("id", ""))
                        .apply()
                }
                runOnUiThread { updateSessionStatus() }
            } catch (_: Exception) {
            }
        }
    }

    private fun TextInputEditText.value(): String = text?.toString()?.trim().orEmpty()

    private fun save() {
        prefs.edit()
            .putString("api_id", Digits.normalize(etApiId.value()))
            .putString("api_hash", etApiHash.value())
            .putString("phone", Digits.normalize(etPhone.value()))
            .apply()
    }

    private fun inputs(validatePhone: Boolean = true): Triple<Int, String, String>? {
        val rawId = Digits.normalize(etApiId.value()).toIntOrNull()
        val id = if (rawId != null && rawId > 0) rawId else AppConfig.DEFAULT_API_ID
        val hash = etApiHash.value().ifBlank { AppConfig.DEFAULT_API_HASH }
        val phone = Digits.normalize(etPhone.value())

        if (validatePhone && phone.isEmpty()) {
            toast(R.string.fill_telegram)
            return null
        }
        return Triple(id, hash, phone)
    }

    private fun sendCode() {
        val (id, hash, phone) = inputs() ?: return
        save()
        val dir = filesDir.absolutePath
        btnSendCode.isEnabled = false
        btnSendCode.text = "در حال ارسال کد..."

        thread {
            val result = try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val py = Python.getInstance().getModule("virapay_engine")
                py.callAttr("send_login_code", dir, id, hash, phone).toString()
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "خطا").toString()
            }
            LogBus.append("send_login_code: $result")

            runOnUiThread {
                btnSendCode.isEnabled = true
                btnSendCode.text = getString(R.string.send_code)
                try {
                    val json = JSONObject(result)
                    val status = json.optString("status")
                    val msg = json.optString("message")

                    when (status) {
                        "code_sent" -> {
                            toast("📩 $msg")
                            tilOtp.helperText = "کد ۵ رقمی ارسال شده به تلگرام را وارد کنید"
                            etOtp.requestFocus()
                        }
                        "already_authorized" -> {
                            prefs.edit().putBoolean("telegram_authorized", true).apply()
                            updateSessionStatus()
                            val dlg = MaterialAlertDialogBuilder(this)
                                .setTitle("✅ اکانت متصل است")
                                .setMessage(msg)
                                .setPositiveButton("بسیار عالی", null)
                                .create()
                            showWithFont(dlg)
                        }
                        else -> {
                            toast("❌ $msg")
                        }
                    }
                } catch (_: Exception) {
                    toast(result)
                }
            }
        }
    }

    private fun verifyCode() {
        val (id, hash, phone) = inputs() ?: return
        val code = Digits.normalize(etOtp.value())
        val password = etPassword.value()

        if (code.isEmpty()) {
            tilOtp.error = getString(R.string.fill_otp)
            etOtp.requestFocus()
            return
        }
        tilOtp.error = null
        tilPassword.error = null
        save()

        val dir = filesDir.absolutePath
        btnVerifyCode.isEnabled = false
        btnVerifyCode.text = "در حال تایید و اتصال..."

        thread {
            val result = try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val py = Python.getInstance().getModule("virapay_engine")
                py.callAttr("verify_login_code", dir, id, hash, phone, code, password).toString()
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "خطا").toString()
            }
            LogBus.append("verify_login_code: $result")

            runOnUiThread {
                btnVerifyCode.isEnabled = true
                btnVerifyCode.text = "تایید و اتصال به تلگرام 🔐"

                try {
                    val json = JSONObject(result)
                    val status = json.optString("status")
                    val msg = json.optString("message")
                    val user = json.optJSONObject("user")

                    when (status) {
                        "success" -> {
                            val name = user?.optString("name", "کاربر تلگرام") ?: "کاربر تلگرام"
                            val userId = user?.optString("id", "") ?: ""

                            prefs.edit()
                                .putBoolean("telegram_authorized", true)
                                .putString("telegram_user_name", name)
                                .putString("telegram_user_id", userId)
                                .apply()

                            updateSessionStatus()

                            // Display clear, celebratory connection confirmation dialog
                            val dlg = MaterialAlertDialogBuilder(this)
                                .setTitle("🎉 اتصال با موفقیت برقرار شد!")
                                .setMessage("اکانت تلگرام شما با موفقیت متصل گردید.\n\n👤 نام حساب: $name\n🆔 شناسه کاربری: $userId\n\nهم‌اکنون ربات‌های فروشگاهی و درگاه پرداخت ویراپِی به این اکانت متصل شده و تایید فیش‌ها به صورت خودکار انجام خواهد شد.")
                                .setPositiveButton("بسیار عالی") { d, _ ->
                                    d.dismiss()
                                }
                                .create()
                            showWithFont(dlg)

                            etOtp.setText("")
                            etPassword.setText("")
                        }
                        "2fa_needed" -> {
                            tilPassword.error = "رمز دوم تلگرام الزامی است"
                            etPassword.requestFocus()

                            val dlg = MaterialAlertDialogBuilder(this)
                                .setTitle("🔐 نیاز به رمز دوم (تایید دو مرحله‌ای)")
                                .setMessage("اکانت تلگرام شما دارای «تایید دو مرحله‌ای» (Two-Step Verification) است.\n\nلطفاً رمز دوم تلگرام خود را در کادر «رمز دوم تلگرام» وارد کرده و مجدداً دکمه «تایید و اتصال به تلگرام» را لمس کنید.")
                                .setPositiveButton("متوجه شدم", null)
                                .create()
                            showWithFont(dlg)
                        }
                        "2fa_failed" -> {
                            tilPassword.error = "رمز دوم اشتباه است"
                            val dlg = MaterialAlertDialogBuilder(this)
                                .setTitle("❌ رمز دوم اشتباه است")
                                .setMessage(msg)
                                .setPositiveButton("تلاش مجدد", null)
                                .create()
                            showWithFont(dlg)
                        }
                        else -> {
                            val dlg = MaterialAlertDialogBuilder(this)
                                .setTitle("❌ خطا در اتصال")
                                .setMessage(msg)
                                .setPositiveButton("متوجه شدم", null)
                                .create()
                            showWithFont(dlg)
                        }
                    }
                } catch (_: Exception) {
                    toast(result)
                    updateSessionStatus()
                }
            }
        }
    }

    private fun confirmDisconnect() {
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.disconnect_confirm_title)
            .setMessage(R.string.disconnect_confirm_msg)
            .setPositiveButton("بله، قطع اتصال") { _, _ ->
                disconnectTelegram()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dlg)
    }

    private fun disconnectTelegram() {
        val dir = filesDir.absolutePath
        btnDisconnect.isEnabled = false

        thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val py = Python.getInstance().getModule("virapay_engine")
                py.callAttr("logout_session", dir)
            } catch (_: Exception) {
            }

            prefs.edit()
                .putBoolean("telegram_authorized", false)
                .putString("telegram_user_name", "")
                .putString("telegram_user_id", "")
                .apply()

            runOnUiThread {
                btnDisconnect.isEnabled = true
                updateSessionStatus()
                toast("اتصال تلگرام با موفقیت قطع شد.")
            }
        }
    }
}
