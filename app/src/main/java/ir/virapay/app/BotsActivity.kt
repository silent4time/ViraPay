package ir.virapay.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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

    private fun render() {
        val bots = Store.bots(this)
        tvEmpty.visibility = if (bots.isEmpty()) View.VISIBLE else View.GONE
        llList.removeAllViews()
        for (bot in bots) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_bot, llList, false)
            
            // Header: Store Name
            val displayName = if (bot.name.isNotBlank()) bot.name else bot.displayLabel()
            v.findViewById<TextView>(R.id.tvName).text = displayName

            // Cards count
            val cardsCount = Store.cardsOf(this, bot.id).size
            v.findViewById<TextView>(R.id.tvCardsCount).text = "$cardsCount کارت متصل"

            // Telegram bot line
            val tgInfo = if (bot.username.isNotBlank()) {
                val adminPart = if (bot.admin.isNotBlank()) " | ادمین: @${bot.admin}" else ""
                val idPart = if (bot.botId.isNotBlank()) " (آیدی: ${bot.botId})" else ""
                "@${bot.username}$idPart$adminPart"
            } else {
                "ثبت نشده"
            }
            v.findViewById<TextView>(R.id.tvLine1).text = "تلگرام: $tgInfo"

            // Bale bot line
            val baleInfo = if (bot.baleUsername.isNotBlank()) {
                val idPart = if (bot.baleBotId.isNotBlank()) " (آیدی: ${bot.baleBotId})" else ""
                "@${bot.baleUsername}$idPart"
            } else {
                "ثبت نشده"
            }
            v.findViewById<TextView>(R.id.tvLine2).text = "بله: $baleInfo"

            // Per-store detection phrase and confirm button
            val phrase = if (bot.detectionPhrase.isNotBlank()) bot.detectionPhrase else "آیا سند واریزی فوق مورد تایید است"
            val btn = if (bot.confirmButton.isNotBlank()) bot.confirmButton else "تایید"
            v.findViewById<TextView>(R.id.tvDetectionPhrase).text = "عبارت تشخیص پرداخت: «$phrase»"
            v.findViewById<TextView>(R.id.tvConfirmBtn).text = "دکمه تأیید ربات: «$btn»"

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

        val etName = view.findViewById<TextInputEditText>(R.id.etStoreName)
        val etId = view.findViewById<TextInputEditText>(R.id.etBotId)
        val etUser = view.findViewById<TextInputEditText>(R.id.etBotUsername)
        val etAdmin = view.findViewById<TextInputEditText>(R.id.etBotAdmin)
        val etBaleId = view.findViewById<TextInputEditText>(R.id.etBaleBotId)
        val etBaleUser = view.findViewById<TextInputEditText>(R.id.etBaleBotUser)
        val etPhrase = view.findViewById<TextInputEditText>(R.id.etDetectionPhrase)
        val etBtn = view.findViewById<TextInputEditText>(R.id.etConfirmButton)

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
        } else {
            etPhrase.setText("آیا سند واریزی فوق مورد تایید است")
            etBtn.setText("تایید")
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "افزودن فروشگاه جدید" else "ویرایش فروشگاه")
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                listOf(tilName, tilId, tilUser, tilAdmin, tilBaleId, tilBaleUser, tilPhrase, tilBtn).forEach { it.error = null }

                val name = etName.text?.toString().orEmpty().trim()
                val botId = Digits.normalize(etId.text?.toString().orEmpty().trim())
                val user = etUser.text?.toString().orEmpty().trim().removePrefix("@")
                val admin = etAdmin.text?.toString().orEmpty().trim().removePrefix("@")
                val baleId = Digits.normalize(etBaleId.text?.toString().orEmpty().trim())
                val baleUser = etBaleUser.text?.toString().orEmpty().trim().removePrefix("@")
                val phrase = etPhrase.text?.toString().orEmpty().trim()
                val btnText = etBtn.text?.toString().orEmpty().trim()

                var ok = true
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

                if (!ok) return@setOnClickListener

                Store.upsertBot(
                    this,
                    Bot(
                        existing?.id ?: Bot.newId(),
                        botId,
                        user,
                        admin,
                        baleId,
                        baleUser,
                        preferKeys[preferIndex],
                        name,
                        phrase.ifEmpty { "آیا سند واریزی فوق مورد تایید است" },
                        btnText.ifEmpty { "تایید" }
                    )
                )
                dialog.dismiss()
                render()
            }
        }
        showWithFont(dialog)
    }

    companion object {
        private val USERNAME = Regex("^[a-zA-Z0-9_]{3,32}$")
    }
}
