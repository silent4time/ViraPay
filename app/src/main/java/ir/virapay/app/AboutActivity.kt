package ir.virapay.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import kotlin.concurrent.thread

/** About: builder, bug report, message to the builder. No extra permissions are needed. */
class AboutActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        setupTopBar(R.string.about_title)

        val pro = BuildConfig.IS_PRO
        findViewById<android.widget.ImageView>(R.id.ivAboutLogo).setImageResource(
            if (pro) R.drawable.virapay_logo_pro else R.drawable.virapay_logo
        )
        findViewById<TextView>(R.id.tvAppName).setText(if (pro) R.string.app_name_pro else R.string.app_name)
        findViewById<TextView>(R.id.tvVersion).text = getString(
            if (pro) R.string.about_version_pro else R.string.about_version,
            "\u200E" + versionName()
        )
        findViewById<TextView>(R.id.tvBuilder).text = AppConfig.BUILDER_NAME

        findViewById<MaterialButton>(R.id.btnReport).setOnClickListener { showReportDialog() }
        val btnMessage = findViewById<MaterialButton>(R.id.btnMessage)
        val btnLicense = findViewById<MaterialButton>(R.id.btnLicense)
        if (pro) {
            findViewById<View>(R.id.boxMessage).visibility = View.GONE
            btnLicense.visibility = View.GONE
        } else {
            btnMessage.setText(R.string.support_ticket)
            btnMessage.setOnClickListener { startActivity(Intent(this, ChatActivity::class.java)) }
            btnLicense.setOnClickListener { startActivity(Intent(this, LicenseActivity::class.java)) }
        }

        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        tvChangelog = findViewById(R.id.tvChangelog)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnActivateLicense = findViewById(R.id.btnActivateLicense)
        btnCheckUpdate.setOnClickListener { runCheck(force = true) }
        btnUpdate.setOnClickListener { startUpdate() }
        btnActivateLicense.setOnClickListener {
            startActivity(Intent(this, LicenseActivity::class.java))
        }
        runCheck(force = false)
        if (intent.getBooleanExtra(EXTRA_SUPPORT, false)) {
            startActivity(Intent(this, ChatActivity::class.java))
        }
    }

    private lateinit var tvUpdateStatus: TextView
    private lateinit var tvChangelog: TextView
    private lateinit var btnUpdate: MaterialButton
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var btnActivateLicense: MaterialButton
    private var pending: Updater.Release? = null
    private var downloaded: java.io.File? = null
    private var busy = false

    override fun onResume() {
        super.onResume()
        if (!BuildConfig.IS_PRO) {
            showMessageBadge(SupportChat.cachedUnread(this))
            thread {
                val n = SupportChat.refreshUnread(this)
                runOnUiThread { if (!isFinishing && n != null) showMessageBadge(n) }
            }
        }
        // Returning from the "install unknown apps" screen: continue if allowed now.
        val f = downloaded
        if (f != null && f.exists() && Updater.canInstall(this)) launchInstaller(f)
        // Back from the license screen with a freshly activated license: check again.
        if (btnActivateLicense.visibility == android.view.View.VISIBLE &&
            !LicenseManager.storedToken(this).isNullOrBlank()
        ) runCheck(force = true)
    }

    private fun runCheck(force: Boolean) {
        if (busy) return
        busy = true
        btnCheckUpdate.isEnabled = false
        tvUpdateStatus.setText(R.string.update_checking)
        Thread {
            val r = Updater.check(this, force)
            runOnUiThread {
                busy = false
                if (isFinishing) return@runOnUiThread
                btnCheckUpdate.isEnabled = true
                showResult(r)
            }
        }.start()
    }

    private fun showResult(r: Updater.Result) {
        val current = BuildConfig.VERSION_NAME
        pending = null
        btnUpdate.visibility = android.view.View.GONE
        tvChangelog.visibility = android.view.View.GONE
        btnActivateLicense.visibility = android.view.View.GONE
        when {
            r.hasUpdate() -> {
                val rel = r.release!!
                pending = rel
                tvUpdateStatus.text = getString(R.string.update_available, rel.version, current)
                if (rel.body.isNotBlank()) {
                    tvChangelog.text = rel.body.trim()
                    tvChangelog.visibility = android.view.View.VISIBLE
                }
                btnUpdate.visibility = android.view.View.VISIBLE
            }
            r.status == Updater.Status.OK || r.status == Updater.Status.NO_RELEASE ->
                tvUpdateStatus.text = getString(R.string.update_latest, "\u200E$current")
            r.status == Updater.Status.NOT_ACCESSIBLE -> tvUpdateStatus.setText(R.string.update_not_accessible)
            r.status == Updater.Status.LICENSE_REQUIRED -> {
                tvUpdateStatus.setText(R.string.update_license_required)
                btnActivateLicense.visibility = android.view.View.VISIBLE
            }
            r.status == Updater.Status.NOT_CONFIGURED -> tvUpdateStatus.setText(R.string.update_not_configured)
            r.status == Updater.Status.RATE_LIMITED -> tvUpdateStatus.setText(R.string.update_rate_limited)
            else -> tvUpdateStatus.setText(R.string.update_network_error)
        }
        Fonts.apply(findViewById(R.id.content))
    }

    private fun startUpdate() {
        val rel = pending ?: return
        val f = downloaded
        if (f != null && f.exists() && f.name == "ViraPay-${rel.version}.apk") { installOrAsk(f); return }
        if (busy) return
        busy = true
        btnUpdate.isEnabled = false
        btnCheckUpdate.isEnabled = false
        btnUpdate.text = getString(R.string.update_downloading, "۰")
        Thread {
            val result = runCatching {
                // The download link is short-lived: refresh it from the server when (nearly) expired.
                val fresh = if (rel.expires * 1000 < System.currentTimeMillis() + 60_000) {
                    Updater.check(this, force = true).release?.takeIf { it.version == rel.version }
                        ?: throw IllegalStateException(getString(R.string.update_err_download))
                } else rel
                Updater.download(this, fresh) { pct ->
                    runOnUiThread { btnUpdate.text = getString(R.string.update_downloading, faDigits(pct)) }
                }
            }
            runOnUiThread {
                busy = false
                btnUpdate.isEnabled = true
                btnCheckUpdate.isEnabled = true
                btnUpdate.setText(R.string.update_now)
                result.onSuccess { downloaded = it; installOrAsk(it) }
                    .onFailure { toast(it.message ?: getString(R.string.update_err_download)) }
            }
        }.start()
    }

    private fun installOrAsk(f: java.io.File) {
        if (Updater.canInstall(this)) {
            launchInstaller(f)
        } else {
            toast(R.string.update_need_permission)
            try { startActivity(Updater.unknownSourcesIntent(this)) } catch (e: ActivityNotFoundException) { toast(R.string.no_app_found) }
        }
    }

    private fun launchInstaller(f: java.io.File) {
        downloaded = null
        Updater.prepareAutoStartBeforeInstall(this)
        try {
            startActivity(Updater.installIntent(this, f))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_app_found)
        }
    }

    private fun faDigits(n: Int): String =
        n.toString().map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    private fun deviceInfo(): String =
        "ViraPay ${versionName()} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | " +
            "${Build.MANUFACTURER} ${Build.MODEL}"

    private fun showReportDialog() {
        thread {
            val logs = LogBus.snapshot().takeLast(2500)
            val text = SupportMask.clean(deviceInfo() + "\n\n" + logs).take(4000)
            val err = if (text.isBlank()) "empty" else SupportChat.send(this, ChatActivity.MODE_MINE, "", text, null, null, null, 0L)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                toast(if (err.isEmpty()) R.string.report_sent else R.string.report_fail)
            }
        }
    }

    private fun showMessageBadge(n: Int) {
        val badge = findViewById<TextView>(R.id.tvMessageBadge)
        if (n <= 0) {
            badge.visibility = android.view.View.GONE
            return
        }
        badge.visibility = android.view.View.VISIBLE
        badge.text = Jalali.persianDigits(n.toString())
    }

    companion object {
        const val EXTRA_SUPPORT = "support"
    }
}
