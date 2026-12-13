package ir.virapay.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import org.json.JSONObject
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
        if (pro) {
            btnMessage.setText(R.string.support_inbox)
            btnMessage.setOnClickListener { startActivity(Intent(this, InboxActivity::class.java)) }
        } else {
            btnMessage.setOnClickListener { showMessageDialog() }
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
        if (intent.getBooleanExtra(EXTRA_SUPPORT, false)) showMessageDialog()
    }

    private var fileLabel: TextView? = null
    private var attachedName: String? = null
    private var attachedBytes: ByteArray? = null
    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        thread {
            val name = fileName(uri)
            val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            runOnUiThread {
                if (bytes == null) return@runOnUiThread
                if (bytes.size > MAX_FILE) {
                    toast(R.string.support_file_big)
                    return@runOnUiThread
                }
                attachedName = name
                attachedBytes = bytes
                fileLabel?.text = name
            }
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
        val options = arrayOf(getString(R.string.report_via_apps), getString(R.string.report_via_github))
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.report_bug)
            .setItems(options) { _, which ->
                if (which == 0) {
                    val logs = LogBus.snapshot().takeLast(3000)
                    share(getString(R.string.report_bug), deviceInfo() + "\n\n" + logs)
                } else {
                    open(AppConfig.ISSUES_URL)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dialog)
    }

    private fun showMessageDialog() {
        attachedName = null
        attachedBytes = null
        val view = layoutInflater.inflate(R.layout.dialog_message, null)
        val et = view.findViewById<TextInputEditText>(R.id.etMessage)
        val attach = view.findViewById<CheckBox>(R.id.chkAttach)
        fileLabel = view.findViewById(R.id.tvFileName)
        view.findViewById<android.view.View>(R.id.btnAttachFile).setOnClickListener { pickFile.launch("*/*") }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.message_builder)
            .setView(view)
            .setPositiveButton(R.string.send, null)
            .setNeutralButton(R.string.open_telegram) { _, _ -> open("https://t.me/" + AppConfig.CONTACT_TELEGRAM) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        view.findViewById<android.view.View>(R.id.btnShareFallback).setOnClickListener {
            val text = et.text?.toString().orEmpty().trim()
            if (text.isEmpty()) toast(R.string.message_empty)
            else share(getString(R.string.message_builder), text + "\n\n— " + deviceInfo())
        }
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = SupportMask.clean(et.text?.toString().orEmpty().trim()).take(2000)
                if (text.isEmpty()) {
                    toast(R.string.message_empty)
                    return@setOnClickListener
                }
                val body = JSONObject()
                    .put("device", LicenseManager.deviceHash(this))
                    .put("text", text)
                    .put("license_note", licenseNote() + " · " + LicenseManager.deviceHash(this).take(8))
                if (attach.isChecked) {
                    body.put("version", versionName())
                    body.put("model", Build.MANUFACTURER + " " + Build.MODEL)
                    body.put("logs", SupportMask.clean(LogBus.snapshot().takeLast(4000)).take(2000))
                }
                val bytes = attachedBytes
                if (bytes != null) {
                    body.put("filename", attachedName ?: "file")
                    body.put("file_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
                thread {
                    val (ticket, err) = LicenseTrade.sendSupport(body)
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        if (ticket != null) {
                            toast(getString(R.string.support_sent, ticket))
                            dialog.dismiss()
                        } else {
                            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            toast(if (err == "limited") R.string.support_limit else R.string.support_fail)
                        }
                    }
                }
            }
        }
        dialog.setOnDismissListener { fileLabel = null }
        showWithFont(dialog)
    }

    private fun licenseNote(): String =
        if (LicenseManager.isLicensed(this)) "لایسنس: فعال" else "لایسنس: رایگان"

    private fun fileName(uri: Uri): String {
        val cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val name = it.getString(0)
                if (!name.isNullOrBlank()) return name.take(80)
            }
        }
        return "file"
    }

    private fun share(subject: String, body: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "ViraPay - $subject")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(Intent.createChooser(send, subject))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_app_found)
        }
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_app_found)
        }
    }

    companion object {
        const val EXTRA_SUPPORT = "support"
        private const val MAX_FILE = 2 * 1024 * 1024
    }
}
