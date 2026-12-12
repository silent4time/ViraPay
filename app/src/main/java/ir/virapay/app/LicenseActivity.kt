package ir.virapay.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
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
        }
        setupPrices()
        tilKey = findViewById(R.id.tilKey)
        etKey = findViewById(R.id.etKey)
        btnActivate = findViewById(R.id.btnActivate)
        findViewById<TextView>(R.id.tvDevice).text =
            getString(R.string.license_device, LicenseFormat.ltr(LicenseManager.deviceHash(this)))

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
                    if (BuildConfig.IS_PRO) fillPriceFields(remote)
                }
            }
        }
    }

    private fun bindPlanLabels() {
        val labels = plans.map { getString(R.string.license_plan_item, it.months) }
        spPlan.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        showPrice()
    }

    private fun setupPrices() {
        val panel = findViewById<View>(R.id.panelPrices)
        if (!BuildConfig.IS_PRO) {
            panel.visibility = View.GONE
            return
        }
        panel.visibility = View.VISIBLE
        fillPriceFields(LicenseCatalog.PLANS)
        findViewById<View>(R.id.btnSavePrices).setOnClickListener { savePrices() }
        findViewById<View>(R.id.btnInbox).setOnClickListener {
            startActivity(Intent(this, InboxActivity::class.java))
        }
    }

    private fun priceField(id: Int): EditText = findViewById(id)

    private fun fillPriceFields(list: List<LicenseCatalog.Plan>) {
        fun put(months: Int, id: Int) {
            val plan = list.firstOrNull { it.months == months } ?: return
            priceField(id).setText((plan.rial / 10).toString())
        }
        put(1, R.id.etPrice1)
        put(3, R.id.etPrice3)
        put(6, R.id.etPrice6)
        put(12, R.id.etPrice12)
    }

    private fun savePrices() {
        fun toman(id: Int): Long? = priceField(id).text?.toString()?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        val months = listOf(1 to R.id.etPrice1, 3 to R.id.etPrice3, 6 to R.id.etPrice6, 12 to R.id.etPrice12)
        val next = ArrayList<LicenseCatalog.Plan>()
        for ((m, id) in months) {
            val t = toman(id)
            if (t == null) {
                toast(R.string.license_prices_fail)
                return
            }
            next.add(LicenseCatalog.Plan(m, t * 10))
        }
        thread {
            val ok = LicenseTrade.publishPrices(next)
            runOnUiThread { toast(if (ok) R.string.license_prices_ok else R.string.license_prices_fail) }
        }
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
        val device = LicenseManager.deviceHash(this)
        val current = LicenseManager.storedToken(this)
        thread {
            val (offer, err) = LicenseTrade.openOrder(device, plan.months, current)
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
                poll(offer.orderId, device)
            }
        }
    }

    private fun poll(orderId: String, device: String) {
        val generation = ++pollGeneration
        thread {
            while (generation == pollGeneration && !isFinishing) {
                val st = LicenseTrade.poll(device, orderId)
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
                    Thread.sleep(4000)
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
}
