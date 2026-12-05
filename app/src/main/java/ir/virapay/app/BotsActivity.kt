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
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.switchmaterial.SwitchMaterial
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import kotlin.concurrent.thread
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Manage store bots. Each store can have:
 * - Store name as header
 * - Telegram store bot (id, username, admin)
 * - Bale store bot (id, username, prefer)
 * - Bank cards assigned to this store
 * - Dedicated per-store payment detection phrase and confirm button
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

        findViewById<View>(R.id.btnAdd).setOnClickListener { showBotDialog(null) }

        Fonts.apply(findViewById(android.R.id.content))
        render()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || !::llList.isInitialized) return
        render()
    }

    /** «بانک · •••• ۱۱۱۱ · دارنده» for the card picker and shop rows. */
    private fun cardLabel(card: Card): String {
        val bank = BankCardHelper.detect(card.sender, card.number, card.bankOverride).name
        val last4 = card.number.takeLast(4)
        return "$bank · \u2066•••• $last4\u2069 · ${card.holder}"
    }

    private fun render() {
        val bots = Store.bots(this)
        val allCards = Store.cards(this)
        tvEmpty.visibility = if (bots.isEmpty()) View.VISIBLE else View.GONE
        llList.removeAllViews()
        for (bot in bots) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_bot, llList, false)
            
            val displayName = if (bot.name.isNotBlank()) bot.name else bot.displayLabel()
            v.findViewById<TextView>(R.id.tvName).text = displayName

            val linked = Links.cardsOf(bot, allCards)
            val cardsCount = linked.size
            val countText = when {
                cardsCount > 0 -> "$cardsCount کارت متصل"
                bot.isVitrin() && bot.hasLegacySms() -> "سرشمارهٔ قدیمی"
                else -> getString(R.string.shop_inactive)
            }
            if (bot.isVitrin()) {
                v.findViewById<TextView>(R.id.tvCardsCount).text = "ویترین · $countText"
                v.findViewById<TextView>(R.id.tvLine1).text = "سایت: " + (bot.apiUrl.ifBlank { "ثبت نشده" })
                v.findViewById<TextView>(R.id.tvLine2).text = when {
                    linked.isNotEmpty() -> "کارت‌ها: " + linked.joinToString("، ") { cardLabel(it) }
                    bot.hasLegacySms() -> "سرشمارهٔ قدیمی: " + bot.smsSender
                    else -> "کارت‌ها: انتخاب نشده"
                }
                v.findViewById<TextView>(R.id.tvDetectionPhrase).text =
                    if (linked.isEmpty() && !bot.hasLegacySms()) "⚠️ " + getString(R.string.need_vitrin) else
                        "تأیید خودکار با پیامک کارت‌های انتخاب‌شده"
                v.findViewById<TextView>(R.id.tvConfirmBtn).text =
                    if (bot.apiToken.isNotBlank()) "توکن: ثبت شده" else "توکن: ثبت نشده"
            } else {
                v.findViewById<TextView>(R.id.tvCardsCount).text = countText

                val tgInfo = if (bot.username.isNotBlank()) {
                    val adminPart = if (bot.admin.isNotBlank()) " | ادمین: @${bot.admin}" else ""
                    val idPart = if (bot.botId.isNotBlank()) " (آیدی: ${bot.botId})" else ""
                    "@${bot.username}$idPart$adminPart"
                } else {
                    "ثبت نشده"
                }
                v.findViewById<TextView>(R.id.tvLine1).text = "تلگرام: $tgInfo"

                val baleInfo = if (bot.baleUsername.isNotBlank()) {
                    val idPart = if (bot.baleBotId.isNotBlank()) " (آیدی: ${bot.baleBotId})" else ""
                    "@${bot.baleUsername}$idPart"
                } else {
                    "ثبت نشده"
                }
                v.findViewById<TextView>(R.id.tvLine2).text = "بله: $baleInfo"

                val phrase = if (bot.detectionPhrase.isNotBlank()) bot.detectionPhrase else "آیا سند واریزی فوق مورد تایید است"
                val btn = if (bot.confirmButton.isNotBlank()) bot.confirmButton else "تایید"
                v.findViewById<TextView>(R.id.tvDetectionPhrase).text = "عبارت تشخیص پرداخت: «$phrase»"
                v.findViewById<TextView>(R.id.tvConfirmBtn).text = "دکمه تأیید ربات: «$btn»"
            }

            bot.dest?.let { d ->
                val tvBtn = v.findViewById<TextView>(R.id.tvConfirmBtn)
                val deliverLabel = deliverLabels()[Destination.DELIVER_KEYS.indexOf(d.deliver).coerceAtLeast(0)]
                val mode = if (bot.isVitrin()) "" else " · " + getString(
                    if (destMode(bot) == "deposit") R.string.dest_mode_deposit else R.string.dest_mode_legacy
                )
                tvBtn.text = tvBtn.text.toString() + "\n🔐 " + d.store + " · " + deliverLabel + mode
            }

            v.findViewById<View>(R.id.btnEdit).setOnClickListener { showBotDialog(bot) }
            v.findViewById<View>(R.id.btnDelete).setOnClickListener { confirmDelete(bot) }
            llList.addView(v)
        }
        Fonts.apply(llList)
    }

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

    private fun showBotDialog(existing: Bot?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_bot, null)
        val tilName = view.findViewById<TextInputLayout>(R.id.tilStoreName)
        val tilId = view.findViewById<TextInputLayout>(R.id.tilBotId)
        val tilUser = view.findViewById<TextInputLayout>(R.id.tilBotUsername)
        val tilAdmin = view.findViewById<TextInputLayout>(R.id.tilBotAdmin)
        val tilBaleId = view.findViewById<TextInputLayout>(R.id.tilBaleBotId)
        val tilBaleUser = view.findViewById<TextInputLayout>(R.id.tilBaleBotUser)
        val tilPhrase = view.findViewById<TextInputLayout>(R.id.tilDetectionPhrase)
        val tilBtn = view.findViewById<TextInputLayout>(R.id.tilConfirmButton)
        val tilApiUrl = view.findViewById<TextInputLayout>(R.id.tilApiUrl)
        val tilApiToken = view.findViewById<TextInputLayout>(R.id.tilApiToken)

        val etName = view.findViewById<TextInputEditText>(R.id.etStoreName)
        val etId = view.findViewById<TextInputEditText>(R.id.etBotId)
        val etUser = view.findViewById<TextInputEditText>(R.id.etBotUsername)
        val etAdmin = view.findViewById<TextInputEditText>(R.id.etBotAdmin)
        val etBaleId = view.findViewById<TextInputEditText>(R.id.etBaleBotId)
        val etBaleUser = view.findViewById<TextInputEditText>(R.id.etBaleBotUser)
        val etPhrase = view.findViewById<TextInputEditText>(R.id.etDetectionPhrase)
        val etBtn = view.findViewById<TextInputEditText>(R.id.etConfirmButton)
        val etApiUrl = view.findViewById<TextInputEditText>(R.id.etApiUrl)
        val etApiToken = view.findViewById<TextInputEditText>(R.id.etApiToken)
        // Legacy (before beta8) site sender/sample saved on the shop: kept and honoured until removed here.
        var legacySender = existing?.smsSender.orEmpty()
        var legacySample = existing?.smsSample.orEmpty()
        val boxLegacy = view.findViewById<View>(R.id.boxLegacySms)
        val tvLegacy = view.findViewById<TextView>(R.id.tvLegacySms)
        if (existing?.isVitrin() == true && existing.hasLegacySms()) {
            boxLegacy.visibility = View.VISIBLE
            tvLegacy.text = getString(R.string.shop_legacy_note, legacySender)
            view.findViewById<View>(R.id.btnLegacyRemove).setOnClickListener {
                legacySender = ""
                legacySample = ""
                boxLegacy.visibility = View.GONE
                toast(R.string.shop_legacy_removed)
            }
        }

        // Card picker: every card, up to Links.MAX_PER_SHOP checked.
        val allCards = Store.cards(this)
        val otherBots = Store.bots(this).filter { it.id != existing?.id }
        var selected: List<String> = existing?.cardIds?.filter { id -> allCards.any { it.id == id } } ?: emptyList()
        val llPick = view.findViewById<LinearLayout>(R.id.llCardPick)
        val tvCounter = view.findViewById<TextView>(R.id.tvCardsCounter)
        val tvHint = view.findViewById<TextView>(R.id.tvCardsHint)
        fun paintCounter() {
            tvCounter.text = getString(R.string.shop_cards_counter, selected.size)
            tvCounter.setTextColor(getColor(if (selected.isEmpty()) R.color.vp_error else R.color.vp_text_secondary))
        }
        if (allCards.isEmpty()) {
            tvHint.text = getString(R.string.shop_cards_empty)
            tvCounter.visibility = View.GONE
        }
        for (card in allCards) {
            val cb = com.google.android.material.checkbox.MaterialCheckBox(this)
            val shared = Links.shopsOf(card.id, otherBots)
            cb.text = cardLabel(card) + if (shared.isEmpty()) "" else
                "\n" + getString(R.string.shop_cards_shared, shared.joinToString("، ") { it.displayLabel() })
            cb.textSize = 13f
            cb.layoutDirection = View.LAYOUT_DIRECTION_RTL
            cb.textDirection = View.TEXT_DIRECTION_RTL
            cb.setTextColor(getColor(R.color.vp_text))
            cb.isChecked = card.id in selected
            cb.setOnCheckedChangeListener { button, checked ->
                val next = Links.toggle(selected, card.id, checked)
                if (next == null) {
                    button.isChecked = false
                    toast(R.string.shop_cards_limit)
                } else {
                    selected = next
                }
                paintCounter()
            }
            llPick.addView(cb)
        }
        paintCounter()

        val boxKiosk = view.findViewById<View>(R.id.boxKiosk)
        val boxVitrin = view.findViewById<View>(R.id.boxVitrin)
        val actKind = view.findViewById<MaterialAutoCompleteTextView>(R.id.actKind)
        val kindLabels = arrayOf(getString(R.string.store_kind_kiosk), getString(R.string.store_kind_vitrin))
        val kindKeys = arrayOf("kiosk", "vitrin")
        var kind = if (existing?.isVitrin() == true) "vitrin" else "kiosk"
        actKind.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, kindLabels))
        fun paintKind() {
            val vitrin = kind == "vitrin"
            actKind.setText(kindLabels[if (vitrin) 1 else 0], false)
            boxKiosk.visibility = if (vitrin) View.GONE else View.VISIBLE
            boxVitrin.visibility = if (vitrin) View.VISIBLE else View.GONE
        }
        paintKind()
        actKind.setOnItemClickListener { _, _, pos, _ ->
            kind = kindKeys[pos]
            paintKind()
        }

        val btnPrefer = view.findViewById<TextView>(R.id.btnPrefer)
        val preferKeys = arrayOf("first", "telegram", "bale")
        val preferLabels = arrayOf(
            getString(R.string.prefer_first),
            getString(R.string.prefer_telegram),
            getString(R.string.prefer_bale)
        )
        var preferIndex = preferKeys.indexOf(existing?.prefer ?: "first").coerceAtLeast(0)
        fun paintPrefer() {
            btnPrefer.text = getString(R.string.prefer_cycle, preferLabels[preferIndex])
        }
        paintPrefer()
        btnPrefer.setOnClickListener {
            preferIndex = (preferIndex + 1) % preferKeys.size
            paintPrefer()
        }

        if (existing != null) {
            etName.setText(existing.name)
            etId.setText(existing.botId)
            etUser.setText(existing.username)
            etAdmin.setText(existing.admin)
            etBaleId.setText(existing.baleBotId)
            etBaleUser.setText(existing.baleUsername)
            etPhrase.setText(existing.detectionPhrase)
            etBtn.setText(existing.confirmButton)
            etApiUrl.setText(existing.apiUrl)
            etApiToken.setText(existing.apiToken)
        } else {
            etPhrase.setText("آیا سند واریزی فوق مورد تایید است")
            etBtn.setText("تایید")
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
                listOf(
                    tilName, tilId, tilUser, tilAdmin, tilBaleId, tilBaleUser, tilPhrase, tilBtn,
                    tilApiUrl, tilApiToken
                ).forEach { it.error = null }

                val name = etName.text?.toString().orEmpty().trim()
                val botId = Digits.normalize(etId.text?.toString().orEmpty().trim())
                val user = etUser.text?.toString().orEmpty().trim().removePrefix("@")
                val admin = etAdmin.text?.toString().orEmpty().trim().removePrefix("@")
                val baleId = Digits.normalize(etBaleId.text?.toString().orEmpty().trim())
                val baleUser = etBaleUser.text?.toString().orEmpty().trim().removePrefix("@")
                val phrase = etPhrase.text?.toString().orEmpty().trim()
                val btnText = etBtn.text?.toString().orEmpty().trim()
                val apiUrl = etApiUrl.text?.toString().orEmpty().trim()
                val apiToken = etApiToken.text?.toString().orEmpty().trim()

                var ok = true
                if (kind == "vitrin") {
                    if (name.isEmpty()) {
                        tilName.error = "نام فروشگاه را وارد کنید"
                        ok = false
                    }
                    val uri = android.net.Uri.parse(apiUrl)
                    if (uri.scheme != "https" || uri.host.isNullOrBlank() || !uri.userInfo.isNullOrBlank()) {
                        tilApiUrl.error = "آدرس باید https باشد و نام کاربری داخل آدرس نباشد"
                        ok = false
                    }
                    if (apiToken.isEmpty()) {
                        tilApiToken.error = "توکن سایت را وارد کنید"
                        ok = false
                    }
                } else {
                if (user.isEmpty() && baleUser.isEmpty()) {
                    tilUser.error = getString(R.string.shop_need_one)
                    tilBaleUser.error = getString(R.string.shop_need_one)
                    ok = false
                }
                if (user.isNotEmpty()) {
                    if (botId.isEmpty() || !botId.all { it in '0'..'9' }) {
                        tilId.error = getString(R.string.err_bot_id); ok = false
                    }
                    if (!USERNAME.matches(user) || !user.endsWith("bot", ignoreCase = true)) {
                        tilUser.error = getString(R.string.err_bot_username); ok = false
                    } else if (Store.bots(this).any {
                            it.id != existing?.id && it.username.equals(user, ignoreCase = true)
                        }
                    ) {
                        tilUser.error = getString(R.string.err_bot_duplicate); ok = false
                    }
                    if (!USERNAME.matches(admin)) {
                        tilAdmin.error = getString(R.string.err_admin_username); ok = false
                    }
                }
                if (baleUser.isNotEmpty() && !USERNAME.matches(baleUser)) {
                    tilBaleUser.error = getString(R.string.err_bot_username); ok = false
                } else if (baleUser.isNotEmpty() && Store.bots(this).any {
                        it.id != existing?.id && it.baleUsername.equals(baleUser, ignoreCase = true)
                    }
                ) {
                    tilBaleUser.error = getString(R.string.err_bot_duplicate); ok = false
                }

                if (phrase.isEmpty()) {
                    tilPhrase.error = "عبارت تشخیص پرداخت این فروشگاه را وارد کنید"
                    ok = false
                }
                if (btnText.isEmpty()) {
                    tilBtn.error = "نام دکمه تایید این فروشگاه را وارد کنید"
                    ok = false
                }
                }

                val finalDest = destUi.collect()
                if (destUi.error) ok = false
                Links.validate(selected, allCards.map { it.id }.toSet())?.let { toast(it); ok = false }

                if (!ok) return@setOnClickListener

                val savedKind = if (kind == "vitrin") "vitrin" else "kiosk"
                val keepLegacy = savedKind == "vitrin" && legacySender.isNotBlank() && legacySample.isNotBlank()
                val save = {
                Store.upsertBot(
                    this,
                    Bot(
                        existing?.id ?: Bot.newId(),
                        if (savedKind == "vitrin") "" else botId,
                        if (savedKind == "vitrin") "" else user,
                        if (savedKind == "vitrin") "" else admin,
                        if (savedKind == "vitrin") "" else baleId,
                        if (savedKind == "vitrin") "" else baleUser,
                        preferKeys[preferIndex],
                        name,
                        if (savedKind == "vitrin") phrase.ifEmpty { "آیا سند واریزی فوق مورد تایید است" } else phrase,
                        if (savedKind == "vitrin") btnText.ifEmpty { "تایید" } else btnText,
                        savedKind,
                        if (savedKind == "vitrin") apiUrl else "",
                        if (savedKind == "vitrin") apiToken else "",
                        if (keepLegacy) legacySender else "",
                        if (keepLegacy) legacySample else "",
                        finalDest,
                        selected.distinct()
                    )
                )
                dialog.dismiss()
                render()
                }
                if (selected.isEmpty() && !keepLegacy) {
                    // A shop without cards is saved but stays inactive: say so plainly before saving.
                    showWithFont(
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.shop_cards_none_title)
                            .setMessage(R.string.shop_cards_none_message)
                            .setPositiveButton(R.string.shop_cards_none_save) { _, _ -> save() }
                            .setNegativeButton(R.string.cancel, null)
                            .create()
                    )
                } else {
                    save()
                }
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

    /** deposit | legacy, as last decided by the gateway's `ping` (dest_modes.json in the app's private dir). */
    private fun destMode(bot: Bot): String = try {
        val o = JSONObject(java.io.File(filesDir, "dest_modes.json").readText()).optJSONObject(bot.id)
        if (o != null && o.optString("store") == bot.dest?.store && o.optString("mode") == "deposit") "deposit" else "legacy"
    } catch (e: Exception) {
        "legacy"
    }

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
                scanLauncher.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt(getString(R.string.dest_scan_prompt))
                        .setBeepEnabled(false)
                        .setOrientationLocked(false)
                )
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
                        if (d.kind == "bot") {
                            bits.add(getString(if (o.optString("mode") == "deposit") R.string.dest_mode_deposit else R.string.dest_mode_legacy))
                        } else {
                            bits.add("HTTP " + o.opt("status"))
                        }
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

    companion object {
        private val USERNAME = Regex("^[a-zA-Z0-9_]{3,32}$")
    }
}
