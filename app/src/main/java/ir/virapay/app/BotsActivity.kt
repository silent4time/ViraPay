package ir.virapay.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.switchmaterial.SwitchMaterial
import com.journeyapps.barcodescanner.ScanContract
import org.json.JSONObject
import kotlin.concurrent.thread
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Manage shops. A shop is a site or a bot. A bot may have both a Telegram bot and a Bale bot.
 * Both shop kinds are confirmed through the same signed HTTPS webhook.
 */
class BotsActivity : BaseActivity() {

    private lateinit var llList: LinearLayout
    private lateinit var tvEmpty: TextView

    /** The open shop dialog receives the scanned QR text / the SEND_SMS answer through these. */
    private var onScanned: ((String?) -> Unit)? = null
    private var onSmsPermission: ((Boolean) -> Unit)? = null

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        onScanned?.invoke(result.contents)
    }

    private val smsPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onSmsPermission?.invoke(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_bots)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        llList = findViewById(R.id.llList)
        tvEmpty = findViewById(R.id.tvEmpty)

        findViewById<View>(R.id.btnAdd).setOnClickListener {
            if (Store.bots(this).size >= LicenseManager.maxBots(this)) toast(R.string.limit_bots)
            else showBotDialog(null)
        }

        Fonts.apply(findViewById(android.R.id.content))
        render()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || !::llList.isInitialized) return
        render()
    }

    private fun render() {
        val bots = Store.bots(this)
        tvEmpty.visibility = if (bots.isEmpty()) View.VISIBLE else View.GONE
        llList.removeAllViews()
        for (bot in bots) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_bot, llList, false)
            v.findViewById<TextView>(R.id.tvName).text = bot.displayLabel()

            val shopCards = Store.cardsOf(this, bot.id)
            v.findViewById<TextView>(R.id.tvCardsCount).text = if (bot.amountMode.isBlank()) {
                getString(R.string.shop_kind_cards, bot.kindLabel(), shopCards.size)
            } else {
                getString(
                    R.string.shop_kind_cards_mode,
                    bot.kindLabel(),
                    getString(if (bot.amountMode == Bot.AMOUNT_UNIQUE) R.string.amount_mode_unique else R.string.amount_mode_fixed),
                    shopCards.size
                )
            }
            v.findViewById<TextView>(R.id.tvLine1).text = getString(
                R.string.webhook_line,
                if (bot.apiUrl.isBlank()) getString(R.string.webhook_not_set) else ltr(bot.apiUrl)
            )
            v.findViewById<TextView>(R.id.tvLine2).text = when {
                shopCards.isNotEmpty() ->
                    "کارت‌ها:\n" + shopCards.joinToString("\n") {
                        BankCardHelper.forCard(it).name + " · " + formatCardNumber(it)
                    }
                bot.hasLegacySms() -> "سرشمارهٔ قدیمی: " + bot.smsSender
                else -> "کارت‌ها: انتخاب نشده"
            }

            // Old Telegram/Bale bot shops (and any shop without a webhook) stay off until it is entered.
            val tvStatus = v.findViewById<TextView>(R.id.tvDetectionPhrase)
            val (statusText, statusColor) = when {
                bot.needsWebhook() -> getString(R.string.webhook_badge_needed) to R.color.vp_error
                !bot.isReady() -> getString(R.string.webhook_badge_no_card) to R.color.vp_gold
                else -> getString(R.string.webhook_badge_ready) to R.color.vp_success
            }
            tvStatus.visibility = View.VISIBLE
            tvStatus.text = statusText
            tvStatus.setTextColor(ContextCompat.getColor(this, statusColor))

            val tvToken = v.findViewById<TextView>(R.id.tvConfirmBtn)
            tvToken.text = getString(if (bot.apiToken.isNotBlank()) R.string.webhook_token_set else R.string.webhook_token_unset)
            bot.dest?.takeIf { bot.isVitrin() }?.let { d ->
                val deliverLabel = deliverLabels()[Destination.DELIVER_KEYS.indexOf(d.deliver).coerceAtLeast(0)]
                tvToken.text = tvToken.text.toString() + "\n🔐 " + d.store + " · " + deliverLabel
            }

            v.findViewById<View>(R.id.btnEdit).setOnClickListener { showBotDialog(bot) }
            val btnDelete = v.findViewById<View>(R.id.btnDelete)
            if (LicenseShop.isLicenseShop(bot)) btnDelete.visibility = View.GONE
            else btnDelete.setOnClickListener { confirmDelete(bot) }
            llList.addView(v)
        }
        Fonts.apply(llList)
    }

    private fun ltr(text: String): String =
        BidiFormatter.getInstance(true).unicodeWrap(text, TextDirectionHeuristicsCompat.LTR)

    private fun formatCardNumber(card: Card): String = ltr(card.grouped())

    private fun confirmDelete(bot: Bot) {
        val n = Store.cardsOf(this, bot.id).size
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_bot_title)
            .setMessage(getString(R.string.delete_bot_message, bot.displayLabel(), n))
            .setPositiveButton(R.string.delete) { _, _ ->
                Store.deleteBot(this, bot.id)
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dialog)
    }

    private fun showMessage(msg: String) {
        if (isFinishing) return
        val d = MaterialAlertDialogBuilder(this)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        showWithFont(d)
    }

    /**
     * Add or edit a shop. A site (ViraCard) and a bot (virabot) have exactly the same fields:
     * name, webhook address, token, «تست اتصال» and up to 10 cards. A site may also import ViraCard's VP1 QR.
     */
    private fun showBotDialog(existing: Bot?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_bot, null)
        val tilName = view.findViewById<TextInputLayout>(R.id.tilStoreName)
        val tilApiUrl = view.findViewById<TextInputLayout>(R.id.tilApiUrl)
        val tilApiToken = view.findViewById<TextInputLayout>(R.id.tilApiToken)
        val etName = view.findViewById<TextInputEditText>(R.id.etStoreName)
        val etApiUrl = view.findViewById<TextInputEditText>(R.id.etApiUrl)
        val etApiToken = view.findViewById<TextInputEditText>(R.id.etApiToken)
        val etSmsSender = view.findViewById<TextInputEditText>(R.id.etSmsSender)
        val etSmsSample = view.findViewById<TextInputEditText>(R.id.etSmsSample)
        val tvWebhookHelp = view.findViewById<TextView>(R.id.tvWebhookHelp)
        val boxDestSection = view.findViewById<View>(R.id.boxDestSection)

        val actKind = view.findViewById<MaterialAutoCompleteTextView>(R.id.actKind)
        val tilAmount = view.findViewById<TextInputLayout>(R.id.tilAmountMode)
        val actAmount = view.findViewById<MaterialAutoCompleteTextView>(R.id.actAmountMode)
        val tilShopTg = view.findViewById<TextInputLayout>(R.id.tilShopTg)
        val tilShopBale = view.findViewById<TextInputLayout>(R.id.tilShopBale)
        val etShopTg = view.findViewById<TextInputEditText>(R.id.etShopTg)
        val etShopBale = view.findViewById<TextInputEditText>(R.id.etShopBale)
        val tilBackupTg = view.findViewById<TextInputLayout>(R.id.tilBackupTg)
        val tilBackupBale = view.findViewById<TextInputLayout>(R.id.tilBackupBale)
        val etBackupTg = view.findViewById<TextInputEditText>(R.id.etBackupTg)
        val etBackupBale = view.findViewById<TextInputEditText>(R.id.etBackupBale)
        val kindLabels = arrayOf(getString(R.string.store_kind_kiosk), getString(R.string.store_kind_vitrin))
        val kindKeys = arrayOf(Bot.KIND_BOT, Bot.KIND_SITE)
        val amountLabels = arrayOf(getString(R.string.amount_mode_fixed), getString(R.string.amount_mode_unique))
        val amountKeys = arrayOf(Bot.AMOUNT_FIXED, Bot.AMOUNT_UNIQUE)
        var kind = if (existing?.isVitrin() == true) Bot.KIND_SITE else Bot.KIND_BOT
        var amountMode = if (existing?.amountMode == Bot.AMOUNT_UNIQUE) Bot.AMOUNT_UNIQUE else Bot.AMOUNT_FIXED
        actKind.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, kindLabels))
        actAmount.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, amountLabels))
        fun paintAmount() {
            val unique = amountMode == Bot.AMOUNT_UNIQUE
            actAmount.setText(amountLabels[if (unique) 1 else 0], false)
            tilAmount.helperText = getString(if (unique) R.string.amount_mode_help_unique else R.string.amount_mode_help_fixed)
        }
        fun paintKind() {
            val site = kind == Bot.KIND_SITE
            actKind.setText(kindLabels[if (site) 1 else 0], false)
            tvWebhookHelp.setText(if (site) R.string.webhook_help_site else R.string.webhook_help_bot)
            val bots = if (site) View.GONE else View.VISIBLE
            tilShopTg.visibility = bots
            tilShopBale.visibility = bots
            // VP1 SMS is a ViraCard feature; a bot is confirmed only through its webhook.
            boxDestSection.visibility = if (site) View.VISIBLE else View.GONE
        }
        paintKind()
        paintAmount()
        actKind.setOnItemClickListener { _, _, pos, _ ->
            kind = kindKeys[pos]
            paintKind()
        }
        actAmount.setOnItemClickListener { _, _, pos, _ ->
            amountMode = amountKeys[pos]
            paintAmount()
        }

        if (existing != null) {
            etName.setText(existing.name)
            etApiUrl.setText(existing.apiUrl)
            etApiToken.setText(existing.apiToken)
            etSmsSender.setText(existing.smsSender)
            etSmsSample.setText(existing.smsSample)
            etBackupTg.setText(existing.backupTelegram)
            etBackupBale.setText(existing.backupBale)
            etShopTg.setText(existing.telegramUser)
            etShopBale.setText(existing.baleUser)
        }
        val lockedShop = LicenseShop.isLicenseShop(existing)
        if (lockedShop) {
            etName.isEnabled = false
            etApiUrl.isEnabled = false
            etApiToken.isEnabled = false
            actKind.isEnabled = false
            view.findViewById<View>(R.id.btnScanWebhookQr).visibility = View.GONE
            tilName.helperText = getString(R.string.license_shop_locked)
            val boxPrices = view.findViewById<View>(R.id.boxLicensePrices)
            boxPrices.visibility = View.VISIBLE
            val priceIds = listOf(1 to R.id.etLicPrice1, 3 to R.id.etLicPrice3, 6 to R.id.etLicPrice6, 12 to R.id.etLicPrice12)
            fun showPrices(list: List<LicenseCatalog.Plan>) {
                for ((months, id) in priceIds) {
                    val plan = list.firstOrNull { it.months == months } ?: continue
                    view.findViewById<TextInputEditText>(id).setText((plan.rial / 10).toString())
                }
            }
            showPrices(LicenseCatalog.PLANS)
            thread {
                val remote = LicenseTrade.plans()
                if (remote != null) runOnUiThread { if (!isFinishing) showPrices(remote) }
            }
        }

        val boxCards = view.findViewById<LinearLayout>(R.id.boxShopCards)
        val tvCardCount = view.findViewById<TextView>(R.id.tvShopCardsCount)
        val allCards = Store.cards(this)
        val selected = ArrayList<String>()
        selected.addAll(existing?.cardIds ?: emptyList())
        fun paintCount() {
            tvCardCount.text = getString(R.string.shop_cards_count, selected.size)
        }
        paintCount()
        if (allCards.isEmpty()) {
            val empty = TextView(this)
            empty.text = getString(R.string.card_shops_none)
            boxCards.addView(empty)
        } else {
            for (card in allCards) {
                val check = CheckBox(this)
                check.text = BankCardHelper.forCard(card).name + " · " + formatCardNumber(card)
                check.isChecked = card.id in selected
                check.setOnCheckedChangeListener { _, checked ->
                    if (check.tag == "sync") return@setOnCheckedChangeListener
                    val next = Links.toggle(selected.toList(), card.id, checked)
                    if (next == null) {
                        check.tag = "sync"
                        check.isChecked = false
                        check.tag = null
                        toast(R.string.shop_cards_max)
                        return@setOnCheckedChangeListener
                    }
                    selected.clear()
                    selected.addAll(next)
                    paintCount()
                }
                boxCards.addView(check)
            }
        }

        // «اسکن بارکد QR»: fills the webhook address, token, (empty) name and shop type for a site or a bot.
        // It sets its own callback right before launching, so it never shares a result with the VP1 QR scan below.
        view.findViewById<View>(R.id.btnScanWebhookQr).setOnClickListener {
            onScanned = { text ->
                if (text != null) {
                    when (val r = WebhookQr.parse(text)) {
                        is WebhookQr.Result.Error -> toast(r.messageFa)
                        is WebhookQr.Result.Ok -> {
                            val h = r.hook
                            etApiUrl.setText(h.api)
                            etApiToken.setText(h.token)
                            if (etName.text?.toString().orEmpty().trim().isEmpty() && h.name.isNotBlank()) {
                                etName.setText(h.name)
                                tilName.error = null
                            }
                            kind = if (h.kind == "wc") Bot.KIND_SITE else Bot.KIND_BOT
                            paintKind()
                            tilApiUrl.error = null
                            tilApiToken.error = null
                            toast(R.string.webhook_scan_ok)
                        }
                    }
                }
            }
            scanLauncher.launch(QrScanActivity.options(getString(R.string.webhook_scan_prompt)))
        }

        view.findViewById<View>(R.id.btnTestPing).setOnClickListener {
            tilApiUrl.error = null
            tilApiToken.error = null
            val url = etApiUrl.text?.toString().orEmpty().trim()
            val token = etApiToken.text?.toString().orEmpty().trim()
            val name = etName.text?.toString().orEmpty().trim()
            if (!DestinationQr.isSafeHttps(url)) {
                tilApiUrl.error = getString(R.string.webhook_err_url)
                return@setOnClickListener
            }
            if (token.isEmpty()) {
                tilApiToken.error = getString(R.string.webhook_err_token)
                return@setOnClickListener
            }
            toast(R.string.dest_testing)
            thread {
                val msg = try {
                    startPython()
                    val out = Python.getInstance().getModule("virapay_engine")
                        .callAttr("probe_shop", url, token, name, amountMode).toString()
                    val o = JSONObject(out)
                    if (o.optBoolean("ok")) {
                        getString(R.string.webhook_test_ok) + "\n" + getString(
                            if (o.optBoolean("inquiry")) R.string.webhook_test_inquiry else R.string.webhook_test_no_inquiry
                        )
                    } else if (o.optInt("status") == 404) {
                        getString(R.string.webhook_test_missing)
                    } else {
                        val why = o.optString("error").ifBlank {
                            if (o.isNull("status")) getString(R.string.webhook_test_no_answer) else "HTTP " + o.opt("status")
                        }
                        getString(R.string.webhook_test_fail, why)
                    }
                } catch (e: Exception) {
                    getString(R.string.webhook_test_fail, e.javaClass.simpleName)
                }
                runOnUiThread { showMessage(msg) }
            }
        }

        val destUi = DestUi(view, existing, { kind }) {
            Triple(etApiUrl.text?.toString().orEmpty().trim(), etApiToken.text?.toString().orEmpty().trim(),
                etName.text?.toString().orEmpty().trim())
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "افزودن فروشگاه جدید" else "ویرایش فروشگاه")
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                listOf(tilName, tilApiUrl, tilApiToken, tilShopTg, tilShopBale, tilBackupTg, tilBackupBale).forEach { it.error = null }

                val name = if (lockedShop) LicenseShop.NAME else etName.text?.toString().orEmpty().trim()
                val apiUrl = if (lockedShop) LicenseShop.hookUrl() else etApiUrl.text?.toString().orEmpty().trim()
                val apiToken = if (lockedShop) BuildConfig.LICENSE_SHOP_TOKEN.trim() else etApiToken.text?.toString().orEmpty().trim()
                val smsSender = etSmsSender.text?.toString().orEmpty().trim()
                val smsSample = etSmsSample.text?.toString().orEmpty().trim()
                val site = !lockedShop && kind == Bot.KIND_SITE
                val backupTg = Bot.cleanBackupToken(etBackupTg.text?.toString().orEmpty())
                val backupBale = Bot.cleanBackupToken(etBackupBale.text?.toString().orEmpty())
                val shopTg = Bot.cleanUser(etShopTg.text?.toString().orEmpty())
                val shopBale = Bot.cleanUser(etShopBale.text?.toString().orEmpty())

                // The same checks for a site and a bot.
                var ok = true
                if (name.isEmpty()) {
                    tilName.error = getString(R.string.shop_err_name)
                    ok = false
                }
                if (!DestinationQr.isSafeHttps(apiUrl)) {
                    tilApiUrl.error = getString(R.string.webhook_err_url)
                    ok = false
                }
                if (apiToken.isEmpty()) {
                    tilApiToken.error = getString(R.string.webhook_err_token)
                    ok = false
                }
                if (selected.isEmpty() && !(site && existing?.hasLegacySms() == true)) {
                    toast(R.string.shop_need_card)
                    ok = false
                }
                if (!site) {
                    if (shopTg == null) {
                        tilShopTg.error = getString(R.string.shop_user_bad)
                        ok = false
                    }
                    if (shopBale == null) {
                        tilShopBale.error = getString(R.string.shop_user_bad)
                        ok = false
                    }
                    if (shopTg != null && shopBale != null && shopTg.isEmpty() && shopBale.isEmpty()) {
                        tilShopTg.error = getString(R.string.shop_bots_need)
                        ok = false
                    }
                }
                if (backupTg == null) {
                    tilBackupTg.error = getString(R.string.backup_token_bad)
                    ok = false
                }
                if (backupBale == null) {
                    tilBackupBale.error = getString(R.string.backup_token_bad)
                    ok = false
                }
                if (backupTg != null && backupBale != null && backupTg.isEmpty() && backupBale.isEmpty()) {
                    tilBackupTg.error = getString(R.string.backup_need)
                    ok = false
                }

                val finalDest = if (site) destUi.collect() else null
                if (site && destUi.error) ok = false

                if (!ok) return@setOnClickListener

                val pricePlans = if (lockedShop) {
                    val ids = listOf(1 to R.id.etLicPrice1, 3 to R.id.etLicPrice3, 6 to R.id.etLicPrice6, 12 to R.id.etLicPrice12)
                    val next = ArrayList<LicenseCatalog.Plan>()
                    for ((months, id) in ids) {
                        val toman = view.findViewById<TextInputEditText>(id).text?.toString()?.trim()?.toLongOrNull()
                        if (toman == null || toman <= 0) {
                            toast(R.string.license_prices_fail)
                            return@setOnClickListener
                        }
                        next.add(LicenseCatalog.Plan(months, toman * 10))
                    }
                    next
                } else null

                val saved = Bot(
                        id = if (lockedShop) LicenseShop.ID else (existing?.id ?: Bot.newId()),
                        name = name,
                        kind = if (site) Bot.KIND_SITE else Bot.KIND_BOT,
                        apiUrl = apiUrl,
                        apiToken = apiToken,
                        smsSender = if (site) smsSender else "",
                        smsSample = if (site) smsSample else "",
                        dest = finalDest,
                        cardIds = selected.toList(),
                        legacyTelegram = existing?.legacyTelegram.orEmpty(),
                        legacyBale = existing?.legacyBale.orEmpty(),
                        telegramUser = if (site) "" else shopTg.orEmpty(),
                        baleUser = if (site) "" else shopBale.orEmpty(),
                        backupTelegram = backupTg ?: "",
                        backupBale = backupBale ?: "",
                        amountMode = amountMode
                    )
                Store.upsertBot(this, saved)
                if (pricePlans != null) {
                    thread {
                        val okPrices = LicenseTrade.publishPrices(pricePlans)
                        runOnUiThread { toast(if (okPrices) R.string.license_prices_ok else R.string.license_prices_fail) }
                    }
                }
                if (lockedShop) {
                    val card = Store.cards(this).firstOrNull { it.id in selected }
                    if (card != null) {
                        thread {
                            LicenseTrade.publishCard(card.number, card.holder)
                        }
                    }
                }
                dialog.dismiss()
                render()
            }
        }
        dialog.setOnDismissListener {
            onScanned = null
            onSmsPermission = null
        }
        destUi.dialog = dialog
        showWithFont(dialog)
        destUi.paint()
    }

    private fun deliverLabels() = arrayOf(
        getString(R.string.dest_deliver_https), getString(R.string.dest_deliver_both), getString(R.string.dest_deliver_vp1)
    )

    private fun startPython() {
        if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
    }

    /**
     * The «تأیید خودکار با واریز» part of the shop dialog (SPEC §2.2, §6.4): QR / JSON import,
     * panel line(s), delivery mode, VP1 switch with SEND_SMS opt-in, HTTPS test and VP1 test SMS.
     */
    private inner class DestUi(
        view: View,
        private val existing: Bot?,
        private val kindNow: () -> String,
        private val shopApi: () -> Triple<String, String, String>
    ) {
        var dialog: AlertDialog? = null
        var error = false
        private var dest: Destination? = existing?.dest

        private val tvStatus = view.findViewById<TextView>(R.id.tvDestStatus)
        private val box = view.findViewById<View>(R.id.boxDestOptions)
        private val tilApi = view.findViewById<TextInputLayout>(R.id.tilDestApi)
        private val tilToken = view.findViewById<TextInputLayout>(R.id.tilDestToken)
        private val tilLine = view.findViewById<TextInputLayout>(R.id.tilLinePrimary)
        private val tilBackup = view.findViewById<TextInputLayout>(R.id.tilLineBackup)
        private val etApi = view.findViewById<TextInputEditText>(R.id.etDestApi)
        private val etToken = view.findViewById<TextInputEditText>(R.id.etDestToken)
        private val etLine = view.findViewById<TextInputEditText>(R.id.etLinePrimary)
        private val etBackup = view.findViewById<TextInputEditText>(R.id.etLineBackup)
        private val tvLineShortWarn = view.findViewById<TextView>(R.id.tvLineShortWarn)
        private val actDeliver = view.findViewById<MaterialAutoCompleteTextView>(R.id.actDeliver)
        private val switchVp1 = view.findViewById<SwitchMaterial>(R.id.switchVp1)
        private val tvNote = view.findViewById<TextView>(R.id.tvVp1Note)
        private var deliverIndex = 0
        private val labels = deliverLabels()

        init {
            actDeliver.setAdapter(ArrayAdapter(this@BotsActivity, android.R.layout.simple_dropdown_item_1line, labels))
            actDeliver.setOnItemClickListener { _, _, pos, _ -> deliverIndex = pos }
            load(dest)
            view.findViewById<View>(R.id.btnDestScan).setOnClickListener {
                onScanned = { text -> if (text != null) import(text) }
                scanLauncher.launch(QrScanActivity.options(getString(R.string.dest_scan_prompt)))
            }
            view.findViewById<View>(R.id.btnDestPaste).setOnClickListener { askPaste() }
            view.findViewById<View>(R.id.btnDestRemove).setOnClickListener {
                dest = null
                load(null)
                paint()
            }
            switchVp1.setOnCheckedChangeListener { _, on -> if (on) ensureSmsPermission() }
            view.findViewById<View>(R.id.btnDestTestHttps).setOnClickListener { testHttps() }
            view.findViewById<View>(R.id.btnDestTestSms).setOnClickListener { testSms() }
            val lineWatch = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { refreshLineWarning() }
            }
            etLine.addTextChangedListener(lineWatch)
            etBackup.addTextChangedListener(lineWatch)
            refreshLineWarning()
        }

        private fun load(d: Destination?) {
            etApi.setText(d?.api.orEmpty())
            etToken.setText(d?.token.orEmpty())
            etLine.setText(d?.linePrimary.orEmpty())
            etBackup.setText(d?.lineBackup.orEmpty())
            deliverIndex = Destination.DELIVER_KEYS.indexOf(d?.deliver ?: "https").coerceAtLeast(0)
            actDeliver.setText(labels[deliverIndex], false)
            switchVp1.setOnCheckedChangeListener(null)
            switchVp1.isChecked = d?.vp1Enabled == true
            switchVp1.setOnCheckedChangeListener { _, on -> if (on) ensureSmsPermission() }
            refreshLineWarning()
        }

        /** Advisory only (A1): 4–8 digit Iranian lines may show a premium-SMS dialog; saving is still allowed. */
        private fun refreshLineWarning() {
            val shortLine = Destination.isShortPanelLine(etLine.text?.toString().orEmpty()) ||
                Destination.isShortPanelLine(etBackup.text?.toString().orEmpty())
            tvLineShortWarn.visibility = if (shortLine) View.VISIBLE else View.GONE
        }

        fun paint() {
            val d = dest
            box.visibility = if (d == null) View.GONE else View.VISIBLE
            if (d == null) {
                tvStatus.text = getString(R.string.dest_none)
                return
            }
            dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val bot = d.kind == "bot"
            tilApi.visibility = if (bot) View.VISIBLE else View.GONE
            tilToken.visibility = if (bot) View.VISIBLE else View.GONE
            val sent = Vp1Sender.sentToday(this@BotsActivity)
            tvStatus.text = getString(R.string.dest_status, d.name.ifBlank { d.store }, d.store, d.maskedSecret()) +
                "\n" + getString(R.string.dest_sent_today, sent)
            tvNote.text = getString(R.string.dest_vp1_note)
            dialog?.window?.decorView?.let { Fonts.apply(it) }
        }

        private fun askPaste() {
            val input = TextInputEditText(this@BotsActivity).apply {
                hint = getString(R.string.dest_paste_hint)
                minLines = 3
                textDirection = View.TEXT_DIRECTION_LTR
            }
            val d = MaterialAlertDialogBuilder(this@BotsActivity)
                .setTitle(R.string.dest_paste_title)
                .setView(input)
                .setPositiveButton(R.string.dest_read) { _, _ -> import(input.text?.toString().orEmpty()) }
                .setNegativeButton(R.string.cancel, null)
                .create()
            d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            showWithFont(d)
        }

        private fun import(text: String) {
            when (val r = DestinationQr.parse(text)) {
                is DestinationQr.Result.Error -> toast(r.messageFa)
                is DestinationQr.Result.Ok -> {
                    val got = r.dest
                    val wantKind = if (kindNow() == "vitrin") "wc" else "bot"
                    if (got.kind != wantKind) {
                        toast(if (got.kind == "wc") R.string.dest_kind_mismatch_wc else R.string.dest_kind_mismatch_bot)
                        return
                    }
                    val others = Store.bots(this@BotsActivity).filter { it.id != existing?.id }.mapNotNull { it.dest }
                    when (DestinationQr.compare(got, dest, others)) {
                        "conflict" -> toast(R.string.dest_conflict)
                        "rotate" -> {
                            val ask = MaterialAlertDialogBuilder(this@BotsActivity)
                                .setTitle(R.string.dest_rotate_title)
                                .setMessage(R.string.dest_rotate_message)
                                .setPositiveButton(R.string.dest_replace) { _, _ -> accept(got) }
                                .setNegativeButton(R.string.cancel, null)
                                .create()
                            showWithFont(ask)
                        }
                        else -> accept(got)
                    }
                }
            }
        }

        /** Keep the user's own line/delivery choices when only the key changes. */
        private fun accept(got: Destination) {
            val keep = dest?.takeIf { it.store == got.store }
            val merged = got.copy(
                api = got.api.ifBlank { keep?.api.orEmpty() },
                token = got.token.ifBlank { keep?.token.orEmpty() },
                linePrimary = got.linePrimary.ifBlank { keep?.linePrimary.orEmpty() },
                lineBackup = keep?.lineBackup.orEmpty(),
                deliver = keep?.deliver ?: "https",
                vp1Enabled = keep?.vp1Enabled ?: false
            )
            dest = merged
            load(merged)
            paint()
            toast(getString(R.string.dest_imported, merged.name.ifBlank { merged.store }))
        }

        private fun ensureSmsPermission() {
            if (Vp1Sender.hasPermission(this@BotsActivity)) return
            val ask = MaterialAlertDialogBuilder(this@BotsActivity)
                .setTitle(R.string.dest_sms_rationale_title)
                .setMessage(R.string.dest_sms_rationale)
                .setPositiveButton(R.string.dest_allow) { _, _ ->
                    onSmsPermission = { granted -> if (!granted) smsDenied() }
                    smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)
                }
                .setNegativeButton(R.string.cancel) { _, _ -> switchVp1.isChecked = false }
                .setOnCancelListener { switchVp1.isChecked = false }
                .create()
            showWithFont(ask)
        }

        /** Android 15+ «restricted settings» blocks SMS permissions for apps installed from a file (U8). */
        private fun smsDenied() {
            switchVp1.isChecked = false
            if (Build.VERSION.SDK_INT >= 33) {
                val help = MaterialAlertDialogBuilder(this@BotsActivity)
                    .setTitle(R.string.dest_sms_rationale_title)
                    .setMessage(R.string.dest_sms_restricted)
                    .setPositiveButton(R.string.dest_open_app_info) { _, _ ->
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                        )
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .create()
                showWithFont(help)
            } else {
                toast(R.string.dest_sms_denied)
            }
        }

        /** Current form values on top of the imported destination; sets [error] and field errors. */
        fun collect(): Destination? {
            error = false
            listOf(tilApi, tilToken, tilLine, tilBackup).forEach { it.error = null }
            val d = dest ?: return null
            val line = Digits.normalize(etLine.text?.toString().orEmpty().trim()).replace(" ", "")
            val backup = Digits.normalize(etBackup.text?.toString().orEmpty().trim()).replace(" ", "")
            val api = etApi.text?.toString().orEmpty().trim()
            val token = etToken.text?.toString().orEmpty().trim()
            val vp1 = switchVp1.isChecked
            val lineRe = Regex("^[0-9+]{5,16}$")
            if (line.isNotEmpty() && !lineRe.matches(line)) { tilLine.error = getString(R.string.dest_err_line); error = true }
            if (backup.isNotEmpty() && !lineRe.matches(backup)) { tilBackup.error = getString(R.string.dest_err_line); error = true }
            if (vp1 && line.isEmpty()) { tilLine.error = getString(R.string.dest_err_line); error = true }
            refreshLineWarning()
            if (d.kind == "bot") {
                if (!DestinationQr.isSafeHttps(api)) { tilApi.error = getString(R.string.dest_err_api); error = true }
                if (token.length < 16 || token.any { it.isWhitespace() }) { tilToken.error = getString(R.string.dest_err_token); error = true }
            }
            val deliver = if (vp1) Destination.DELIVER_KEYS[deliverIndex] else "https"
            return d.copy(
                api = if (d.kind == "bot") api else "",
                token = if (d.kind == "bot") token else "",
                linePrimary = line, lineBackup = backup, deliver = deliver, vp1Enabled = vp1
            )
        }

        private fun testHttps() {
            val d = collect() ?: return
            if (error) return
            val (shopUrl, shopToken, name) = shopApi()
            toast(R.string.dest_testing)
            thread {
                val msg = try {
                    startPython()
                    val out = Python.getInstance().getModule("virapay_engine").callAttr(
                        "probe_destination", d.toJson().toString(), BuildConfig.VERSION_NAME, shopUrl, shopToken, name
                    ).toString()
                    val o = JSONObject(out)
                    if (o.optBoolean("ok")) {
                        val bits = ArrayList<String>()
                        bits.add("HTTP " + o.opt("status"))
                        val ping = o.optLong("last_vp1_ping", 0L)
                        val now = o.optLong("server_time", 0L)
                        if (ping > 0 && now >= ping) bits.add(getString(R.string.dest_sms_seen, (now - ping).toString()))
                        getString(R.string.dest_https_ok, bits.joinToString(" · "))
                    } else {
                        val why = o.optString("error").ifBlank { "HTTP " + o.opt("status") }
                        getString(R.string.dest_https_fail, why)
                    }
                } catch (e: Exception) {
                    getString(R.string.dest_https_fail, e.javaClass.simpleName)
                }
                runOnUiThread { showInfo(msg) }
            }
        }

        private fun testSms() {
            val d = collect() ?: return
            if (error) return
            if (d.linePrimary.isEmpty()) { tilLine.error = getString(R.string.dest_err_line); return }
            if (!Vp1Sender.hasPermission(this@BotsActivity)) {
                switchVp1.isChecked = true  // asks for the permission with the rationale
                return
            }
            toast(R.string.dest_testing)
            thread {
                val msg = try {
                    startPython()
                    val text = Python.getInstance().getModule("deposit_route")
                        .callAttr("test_ping_text", d.toJson().toString()).toString()
                    if (text.isBlank()) {
                        getString(R.string.dest_sms_failed, "VP1")
                    } else {
                        var r = Vp1Sender.send(applicationContext, d.linePrimary, text)
                        if (r != "ok" && r != "no_permission" && d.lineBackup.isNotEmpty()) {
                            r = Vp1Sender.send(applicationContext, d.lineBackup, text)
                        }
                        if (r == "ok") getString(R.string.dest_sms_sent) else getString(R.string.dest_sms_failed, r)
                    }
                } catch (e: Exception) {
                    getString(R.string.dest_sms_failed, e.javaClass.simpleName)
                }
                runOnUiThread {
                    paint()
                    showInfo(msg)
                }
            }
        }

        private fun showInfo(msg: String) {
            if (isFinishing) return
            val d = MaterialAlertDialogBuilder(this@BotsActivity)
                .setMessage(msg)
                .setPositiveButton(android.R.string.ok, null)
                .create()
            showWithFont(d)
        }
    }
}
