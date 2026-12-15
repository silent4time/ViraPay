package ir.virapay.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlin.concurrent.thread

/**
 * Free builds show «نسخه رایگان» and a line that opens the plan list.
 * Buying and renewing use the same path: the phone asks the license server for the
 * publisher's card, the user pays, and ViraPay Pro confirms the SMS.
 */
class LicenseActivity : BaseActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvActive: TextView
    private lateinit var tvRemain: TextView
    private lateinit var btnGetFull: TextView
    private lateinit var panelBuy: View
    private lateinit var panelPay: View
    private lateinit var spPlan: Spinner
    private lateinit var tvPrice: TextView
    private lateinit var btnBuy: MaterialButton
    private lateinit var tvPayCard: TextView
    private lateinit var tvPayAmount: TextView
    private lateinit var tilKey: TextInputLayout
    private lateinit var etKey: TextInputEditText
    private lateinit var btnActivate: MaterialButton

    private lateinit var tvPayWait: TextView
    private lateinit var btnSendReceipt: View
    private var plans: List<LicenseCatalog.Plan> = LicenseCatalog.PLANS
    private var pollGeneration = 0

    private val pickKey = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = readKeyFile(uri)
        if (text.isNullOrBlank() || LicenseIssuer.parsePrivate(text) == null || !LicenseIssuer.matchesEmbedded(text)) {
            toast(R.string.issue_bad_key)
            return@registerForActivityResult
        }
        getSharedPreferences("virapay_issue", Context.MODE_PRIVATE).edit().putString("key", text.trim()).apply()
        toast(R.string.issue_saved)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_license)
        setupTopBar(R.string.section_license)

        tvStatus = findViewById(R.id.tvLicStatus)
        tvActive = findViewById(R.id.tvLicActive)
        tvRemain = findViewById(R.id.tvRemain)
        btnGetFull = findViewById(R.id.btnGetFull)
        panelBuy = findViewById(R.id.panelBuy)
        panelPay = findViewById(R.id.panelPay)
        spPlan = findViewById(R.id.spPlan)
        tvPrice = findViewById(R.id.tvPrice)
        btnBuy = findViewById(R.id.btnBuy)
        tvPayCard = findViewById(R.id.tvPayCard)
        tvPayAmount = findViewById(R.id.tvPayAmount)
        tvPayWait = findViewById(R.id.tvPayWait)
        btnSendReceipt = findViewById(R.id.btnSendReceipt)
        btnSendReceipt.setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java).putExtra(AboutActivity.EXTRA_SUPPORT, true))
        }
        if (BuildConfig.IS_PRO) {
            findViewById<TextView>(R.id.tvFullFeatures).setText(R.string.license_pro_features)
            setupIssue()
        }
        setupPrices()
        tilKey = findViewById(R.id.tilKey)
        etKey = findViewById(R.id.etKey)
        btnActivate = findViewById(R.id.btnActivate)
        findViewById<TextView>(R.id.tvDevice).text =
            getString(R.string.license_device, LicenseFormat.ltr(LicenseManager.deviceHash(this)))
        findViewById<View>(R.id.btnCopyDevice).setOnClickListener {
            copyText(LicenseManager.deviceHash(this))
        }

        val labels = plans.map { getString(R.string.license_plan_item, it.months) }
        spPlan.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spPlan.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = showPrice()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        btnGetFull.setOnClickListener {
            panelBuy.visibility = View.VISIBLE
            btnGetFull.visibility = View.GONE
            showPrice()
        }
        btnBuy.setOnClickListener { startOrder() }
        btnActivate.setOnClickListener { activateTyped() }
        refresh()
        thread {
            val remote = LicenseTrade.plans()
            if (remote != null) runOnUiThread {
                if (!isFinishing) {
                    plans = remote
                    bindPlanLabels()
                }
            }
        }
    }

    private fun bindPlanLabels() {
        val labels = plans.map { getString(R.string.license_plan_item, it.months) }
        spPlan.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        showPrice()
    }

    internal fun setupIssue() {
        val panel = findViewById<View>(R.id.panelIssue)
        panel.visibility = View.VISIBLE
        val prefs = getSharedPreferences("virapay_issue", Context.MODE_PRIVATE)
        val etDevice = findViewById<TextInputEditText>(R.id.etIssueDevice)
        val sp = findViewById<Spinner>(R.id.spIssuePlan)
        val etTg = findViewById<TextInputEditText>(R.id.etIssueTgToken)
        val etTgChat = findViewById<TextInputEditText>(R.id.etIssueTgChat)
        val etBale = findViewById<TextInputEditText>(R.id.etIssueBaleToken)
        val etBaleChat = findViewById<TextInputEditText>(R.id.etIssueBaleChat)
        val tvResult = findViewById<TextView>(R.id.tvIssueResult)
        sp.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            LicenseCatalog.PLANS.map { getString(R.string.license_plan_item, it.months) },
        )
        etTg.setText(prefs.getString("tg", ""))
        etTgChat.setText(prefs.getString("tg_chat", ""))
        etBale.setText(prefs.getString("bale", ""))
        etBaleChat.setText(prefs.getString("bale_chat", ""))
        val botFields = listOf(etTg, etTgChat, etBale, etBaleChat)
        val btnUpload = findViewById<View>(R.id.btnUploadKey)
        btnUpload.setOnClickListener {
            if (!btnUpload.isEnabled) return@setOnClickListener
            pickKey.launch(arrayOf("*/*"))
        }
        applyBotLock(botsLocked(prefs), botFields, btnUpload)
        findViewById<View>(R.id.btnIssueSave).setOnClickListener {
            prefs.edit()
                .putString("tg", etTg.text?.toString().orEmpty().trim())
                .putString("tg_chat", etTgChat.text?.toString().orEmpty().trim())
                .putString("bale", etBale.text?.toString().orEmpty().trim())
                .putString("bale_chat", etBaleChat.text?.toString().orEmpty().trim())
                .putBoolean(BOTS_LOCKED, true)
                .apply()
            applyBotLock(true, botFields, btnUpload)
            toast(R.string.issue_saved)
        }
        findViewById<View>(R.id.btnIssueEdit).setOnClickListener {
            prefs.edit().putBoolean(BOTS_LOCKED, false).apply()
            applyBotLock(false, botFields, btnUpload)
        }
        findViewById<View>(R.id.btnIssue).setOnClickListener {
            val device = etDevice.text?.toString().orEmpty()
            val months = LicenseCatalog.PLANS[sp.selectedItemPosition.coerceIn(0, LicenseCatalog.PLANS.lastIndex)].months
            val key = prefs.getString("key", "").orEmpty().ifBlank { BuildConfig.LICENSE_SIGNING_KEY }
            if (key.isBlank()) {
                toast(R.string.issue_no_key)
                return@setOnClickListener
            }
            val hex = device.trim().lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
            if (hex.length != 64) {
                toast(R.string.issue_bad_device)
                return@setOnClickListener
            }
            findViewById<View>(R.id.btnIssue).isEnabled = false
            val tgToken = etTg.text?.toString().orEmpty().trim()
            val tgChat = etTgChat.text?.toString().orEmpty().trim()
            val baleToken = etBale.text?.toString().orEmpty().trim()
            val baleChat = etBaleChat.text?.toString().orEmpty().trim()
            prefs.edit().putString("tg", tgToken).putString("tg_chat", tgChat)
                .putString("bale", baleToken).putString("bale_chat", baleChat).apply()
            thread {
                val token = LicenseIssuer.issue(hex, months, key)
                val note = if (token == null) "" else buildString {
                    append("لایسنس ویراپی\n")
                    append("مدت: ").append(months).append(" ماه\n")
                    append("کد گوشی:\n").append(hex).append('\n')
                    val userCode = ChatEngine.userCode(this@LicenseActivity, hex)
                    if (userCode.isNotBlank()) append("کد کاربر:\n").append(userCode).append('\n')
                    append("کد لایسنس:\n").append(token)
                }
                val tg = token != null && LicenseIssuer.sendArchive("telegram", tgToken, tgChat, note)
                val bale = token != null && LicenseIssuer.sendArchive("bale", baleToken, baleChat, note)
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    findViewById<View>(R.id.btnIssue).isEnabled = true
                    if (token == null) {
                        toast(R.string.issue_bad_key)
                        return@runOnUiThread
                    }
                    tvResult.text = token
                    copyText(token, announce = false)
                    findViewById<View>(R.id.btnCopyLicense).setOnClickListener { copyText(token) }
                    toast(R.string.issue_made)
                    toast(when {
                        tg && bale -> R.string.issue_sent_both
                        tg || bale -> R.string.issue_sent_one
                        else -> R.string.issue_sent_none
                    })
                }
            }
        }
    }

    private fun applyBotLock(locked: Boolean, fields: List<TextInputEditText>, upload: View) {
        val enabled = !locked
        for (field in fields) {
            var parent = field.parent
            while (parent != null && parent !is TextInputLayout) parent = parent.parent
            (parent as? TextInputLayout)?.isEnabled = enabled
            field.isEnabled = enabled
            if (!enabled) field.clearFocus()
        }
        upload.isEnabled = enabled
    }

    private fun readKeyFile(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { input ->
            val bytes = input.readBytes()
            if (bytes.size > 64 * 1024) null else bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }
    } catch (e: Exception) {
        null
    }

    private fun copyText(value: String, announce: Boolean = true) {
        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("virapay", value))
        if (announce) toast(R.string.copied)
    }

    private fun setupPrices() {
        findViewById<View>(R.id.panelPrices).visibility = View.GONE
    }

    override fun onDestroy() {
        pollGeneration++
        super.onDestroy()
    }

    private fun selectedPlan(): LicenseCatalog.Plan = plans[spPlan.selectedItemPosition.coerceIn(0, plans.lastIndex)]

    private fun showPrice() {
        val plan = selectedPlan()
        tvPrice.text = getString(R.string.license_price, group(plan.rial), group(plan.toman))
    }

    private fun startOrder() {
        if (BuildConfig.IS_PRO) return
        val plan = selectedPlan()
        btnBuy.isEnabled = false
        thread {
            val (offer, err) = LicenseTrade.openOrder(this, plan.months)
            runOnUiThread {
                btnBuy.isEnabled = true
                if (offer == null) {
                    toast(when (err) {
                        "card_missing" -> R.string.license_card_missing
                        "amount_busy" -> R.string.license_amount_busy
                        else -> R.string.license_order_fail
                    })
                    return@runOnUiThread
                }
                panelPay.visibility = View.VISIBLE
                btnSendReceipt.visibility = View.VISIBLE
                tvPayWait.setText(R.string.license_waiting)
                tvPayCard.text = getString(R.string.license_pay_card, LicenseFormat.ltr(groupCard(offer.card)))
                tvPayAmount.text = getString(R.string.license_pay_amount, group(offer.rial))
                poll(offer.orderId)
            }
        }
    }

    private fun poll(orderId: String) {
        val generation = ++pollGeneration
        thread {
            while (generation == pollGeneration && !isFinishing) {
                val st = LicenseTrade.poll(applicationContext, orderId)
                if (st?.state == "confirmed" && !st.token.isNullOrBlank()) {
                    val result = LicenseManager.activate(applicationContext, st.token)
                    runOnUiThread {
                        if (result is LicenseManager.Result.Ok) {
                            Updater.clearCache(applicationContext)
                            toast(R.string.license_ok)
                            panelPay.visibility = View.GONE
                            refresh()
                        } else toast(R.string.license_err_generic)
                    }
                    return@thread
                }
                if (st?.state == "rejected") {
                    runOnUiThread {
                        tvPayWait.setText(R.string.license_rejected)
                        btnSendReceipt.visibility = View.GONE
                    }
                    return@thread
                }
                if (st?.state == "review") {
                    runOnUiThread {
                        tvPayWait.setText(R.string.license_review_wait)
                        btnSendReceipt.visibility = View.VISIBLE
                    }
                }
                if (st?.state == "expired") {
                    runOnUiThread { toast(R.string.license_order_fail) }
                    return@thread
                }
                try {
                    Thread.sleep(8000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun activateTyped() {
        val key = etKey.text?.toString().orEmpty().trim()
        if (key.isEmpty()) {
            toast(R.string.license_enter_key)
            return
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

    private fun refresh() {
        val active = LicenseManager.isLicensed(this)
        val pro = BuildConfig.IS_PRO
        val state = getString(
            when {
                pro -> R.string.license_pro_note
                active -> R.string.license_active
                LicenseManager.enabled() -> R.string.license_free
                else -> R.string.license_none
            }
        )
        tvStatus.text = if (pro) state else getString(R.string.license_status, state)
        tvActive.visibility = if (active && !pro) View.VISIBLE else View.GONE
        if (active) tvStatus.setTextColor(getColor(R.color.vp_success)) else tvStatus.setTextColor(getColor(R.color.vp_text))

        if (active && !pro) {
            val exp = LicenseManager.expiresAt(this)
            val now = LicenseManager.trustedNow(this)
            tvRemain.visibility = View.VISIBLE
            tvRemain.text = if (exp == null) {
                getString(R.string.license_remain_unlimited)
            } else {
                val left = (exp - now).coerceAtLeast(0)
                val days = left / 86400
                val hours = (left % 86400) / 3600
                getString(R.string.license_remain, getString(R.string.license_remain_days, days, hours))
            }
            btnGetFull.visibility = View.GONE
            panelBuy.visibility = View.VISIBLE
            btnBuy.setText(R.string.license_renew)
            showPrice()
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
        } else if (!pro) {
            tvRemain.visibility = View.GONE
            if (panelBuy.visibility != View.VISIBLE) btnGetFull.visibility = View.VISIBLE
            btnBuy.setText(R.string.license_buy)
            btnActivate.visibility = View.VISIBLE
            if (!AppConfig.licensePublicKeyConfigured()) btnActivate.isEnabled = false
        } else {
            tvStatus.text = getString(R.string.license_status, getString(R.string.license_pro_status))
            tvStatus.setTextColor(getColor(R.color.vp_success))
            tvActive.visibility = View.VISIBLE
            tvActive.setText(R.string.license_pro_banner)
            tvRemain.visibility = View.VISIBLE
            tvRemain.setText(R.string.license_remain_unlimited)
            btnGetFull.visibility = View.GONE
            panelBuy.visibility = View.GONE
            panelPay.visibility = View.GONE
            tilKey.visibility = View.GONE
            btnActivate.visibility = View.GONE
        }
        Fonts.apply(findViewById(R.id.content))
    }

    private fun group(n: Long): String = "%,d".format(n)
    private fun groupCard(n: String): String = n.filter { it.isDigit() }.chunked(4).joinToString(" ")

    private fun errorText(code: String): Int = when (code) {
        "bad_signature" -> R.string.license_err_invalid
        "wrong_device" -> R.string.license_err_device
        "expired" -> R.string.license_err_expired
        "not_configured" -> R.string.license_err_not_configured
        else -> R.string.license_err_generic
    }

    companion object {
        internal const val BOTS_LOCKED = "bots_locked"

        /**
         * ذخیره تنظیمات locks the bot fields until ویرایش.
         * Settings already stored before that flag existed open locked.
         * A phone with nothing stored stays editable so the first entry works.
         */
        internal fun botsLocked(prefs: SharedPreferences): Boolean {
            if (prefs.contains(BOTS_LOCKED)) return prefs.getBoolean(BOTS_LOCKED, false)
            return listOf("tg", "tg_chat", "bale", "bale_chat").any {
                !prefs.getString(it, null).isNullOrBlank()
            }
        }
    }
}
