package ir.virapay.app

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import kotlin.concurrent.thread

/**
 * One-time Telegram login.
 * API ID and API Hash are now OPTIONAL — official built-in Telegram credentials
 * are used automatically if left empty, so users only need their phone number and code.
 */
class TelegramActivity : BaseActivity() {

    private val prefs by lazy { getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE) }

    private lateinit var etApiId: TextInputEditText
    private lateinit var etApiHash: TextInputEditText
    private lateinit var etPhone: TextInputEditText
    private lateinit var etOtp: TextInputEditText
    private lateinit var btnSendCode: MaterialButton
    private lateinit var btnVerifyCode: MaterialButton
    private lateinit var tvStatus: TextView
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
        btnSendCode = findViewById(R.id.btnSendCode)
        btnVerifyCode = findViewById(R.id.btnVerifyCode)
        tvStatus = findViewById(R.id.tvSessionStatus)
        btnToggleAdvanced = findViewById(R.id.btnToggleAdvanced)
        layoutAdvanced = findViewById(R.id.layoutAdvanced)

        etApiId.setText(prefs.getString("api_id", ""))
        etApiHash.setText(prefs.getString("api_hash", ""))
        etPhone.setText(prefs.getString("phone", ""))

        updateSessionStatus()

        btnToggleAdvanced.setOnClickListener {
            layoutAdvanced.visibility = if (layoutAdvanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        btnSendCode.setOnClickListener { sendCode() }
        btnVerifyCode.setOnClickListener { verifyCode() }
    }

    override fun onResume() {
        super.onResume()
        updateSessionStatus()
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun updateSessionStatus() {
        val sessionFile = File(filesDir, "virapay_session.session")
        if (sessionFile.exists() && sessionFile.length() > 0) {
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = "✅ اکانت تلگرام متصل و فعال است"
        } else {
            tvStatus.visibility = View.GONE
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

    /**
     * Extracts credentials. If custom api_id or api_hash are not provided,
     * it gracefully falls back to AppConfig built-in Telegram credentials.
     */
    private fun inputs(): Triple<Int, String, String>? {
        val rawId = Digits.normalize(etApiId.value()).toIntOrNull()
        val id = if (rawId != null && rawId > 0) rawId else AppConfig.DEFAULT_API_ID
        val hash = etApiHash.value().ifBlank { AppConfig.DEFAULT_API_HASH }
        val phone = Digits.normalize(etPhone.value())

        if (phone.isEmpty()) {
            toast(R.string.fill_telegram)
            return null
        }
        return Triple(id, hash, phone)
    }

    private fun sendCode() {
        val (id, hash, phone) = inputs() ?: return
        save()
        val dir = filesDir.absolutePath
        runPython(btnSendCode) { it.callAttr("send_login_code", dir, id, hash, phone).toString() }
    }

    private fun verifyCode() {
        val (id, hash, phone) = inputs() ?: return
        val code = Digits.normalize(etOtp.value())
        if (code.isEmpty()) {
            toast(R.string.fill_otp)
            return
        }
        save()
        val dir = filesDir.absolutePath
        runPython(btnVerifyCode) {
            val res = it.callAttr("verify_login_code", dir, id, hash, phone, code).toString()
            runOnUiThread { updateSessionStatus() }
            res
        }
    }

    /** Runs a call into virapay_engine.py off the main thread; the result goes to the log + a toast. */
    private fun runPython(button: MaterialButton, call: (PyObject) -> String) {
        button.isEnabled = false
        thread {
            val result = try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                call(Python.getInstance().getModule("virapay_engine"))
            } catch (e: Exception) {
                "❌ ${e.message}"
            }
            LogBus.append(result)
            runOnUiThread {
                button.isEnabled = true
                toast(result)
                updateSessionStatus()
            }
        }
    }
}
