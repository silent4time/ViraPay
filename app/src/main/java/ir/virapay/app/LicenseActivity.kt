package ir.virapay.app

import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlin.concurrent.thread

/**
 * Activation screen. Reachable from Settings (and from About when an update needs a license).
 * AppConfig.LICENSE_ENABLED only controls feature limits, not this screen.
 *
 * Once a license is active on this phone the screen is read-only: green "active" line, the key
 * shown masked (first 4 + last 4), no activate button. A key is bound to one phone on the server,
 * so there is intentionally no "remove" action.
 */
class LicenseActivity : BaseActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvActive: TextView
    private lateinit var tilKey: TextInputLayout
    private lateinit var etKey: TextInputEditText
    private lateinit var btnActivate: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_license)
        setupTopBar(R.string.section_license)

        tvStatus = findViewById(R.id.tvLicStatus)
        tvActive = findViewById(R.id.tvLicActive)
        tilKey = findViewById(R.id.tilKey)
        etKey = findViewById(R.id.etKey)
        btnActivate = findViewById(R.id.btnActivate)
        findViewById<TextView>(R.id.tvDevice).text =
            getString(R.string.license_device, LicenseFormat.ltr(LicenseManager.deviceHash(this).take(16)))

        refresh()
        btnActivate.setOnClickListener {
            val key = etKey.text?.toString().orEmpty().trim()
            if (key.isEmpty()) {
                toast(R.string.license_enter_key)
                return@setOnClickListener
            }
            btnActivate.isEnabled = false
            thread {
                val result = LicenseManager.activate(applicationContext, key)
                runOnUiThread {
                    btnActivate.isEnabled = true
                    when (result) {
                        is LicenseManager.Result.Ok -> {
                            Updater.clearCache(applicationContext)
                            toast(R.string.license_ok)
                        }
                        is LicenseManager.Result.Error -> toast(errorText(result.code))
                    }
                    refresh()
                }
            }
        }
    }

    private fun refresh() {
        val active = LicenseManager.isLicensed(this)
        val state = getString(
            when {
                active -> R.string.license_active
                LicenseManager.enabled() -> R.string.license_free
                else -> R.string.license_none
            }
        )
        tvStatus.text = getString(R.string.license_status, state)
        if (active) {
            tvActive.visibility = View.VISIBLE
            tvStatus.setTextColor(getColor(R.color.vp_success))
            val masked = LicenseManager.storedKey(this)?.let { LicenseFormat.maskKey(it) }
                ?.takeIf { it.isNotEmpty() } ?: LicenseFormat.UNKNOWN_MASK
            etKey.setText(masked)
            etKey.isFocusable = false
            etKey.isFocusableInTouchMode = false
            etKey.isCursorVisible = false
            etKey.isLongClickable = false
            etKey.keyListener = null
            tilKey.helperText = getString(R.string.license_bound_helper)
            btnActivate.visibility = View.GONE
        } else {
            tvActive.visibility = View.GONE
            tvStatus.setTextColor(getColor(R.color.vp_text))
            btnActivate.visibility = View.VISIBLE
            if (!AppConfig.licenseServerConfigured() || !AppConfig.licensePublicKeyConfigured()) {
                btnActivate.isEnabled = false
            }
        }
        Fonts.apply(findViewById(R.id.content))
    }

    private fun errorText(code: String): Int = when (code) {
        "invalid_key" -> R.string.license_err_invalid
        "already_used" -> R.string.license_err_used
        "revoked" -> R.string.license_err_revoked
        "network" -> R.string.license_err_network
        "not_configured" -> R.string.license_err_not_configured
        else -> R.string.license_err_generic
    }
}
