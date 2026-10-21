package ir.virapay.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText

class SettingsActivity : BaseActivity() {

    private class Item(
        val icon: String,
        val title: Int,
        val subtitle: () -> String,
        val onClick: () -> Unit
    )

    private lateinit var llItems: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupTopBar(R.string.settings)
        llItems = findViewById(R.id.llItems)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val items = mutableListOf(
            Item("🔐", R.string.section_telegram, { telegramSubtitle() }) {
                startActivity(Intent(this, TelegramActivity::class.java))
            },
            Item("💬", R.string.section_bale, { baleSubtitle() }) {
                startActivity(Intent(this, BaleActivity::class.java))
            },
            Item("🤖", R.string.bots_title, { getString(R.string.settings_count_bots, Store.bots(this).size) }) {
                startActivity(Intent(this, BotsActivity::class.java))
            },
            Item("💳", R.string.cards_title, { getString(R.string.settings_count_cards, Store.cards(this).size) }) {
                startActivity(Intent(this, CardsActivity::class.java))
            },
            Item("🧾", R.string.detect_title, {
                getString(R.string.detect_sub, approveLabel())
            }) { showDetectDialog() },
            Item("🔑", R.string.change_pin, { getString(R.string.settings_pin_sub) }) { showChangePinDialog() }
        )
        if (LicenseManager.enabled()) {
            items.add(
                Item("🛡️", R.string.section_license, {
                    getString(if (LicenseManager.isLicensed(this)) R.string.license_active else R.string.license_free)
                }) { startActivity(Intent(this, LicenseActivity::class.java)) }
            )
        }
        items.add(
            Item("ℹ️", R.string.about_title, { getString(R.string.settings_about_sub) }) {
                startActivity(Intent(this, AboutActivity::class.java))
            }
        )

        llItems.removeAllViews()
        for (item in items) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_setting, llItems, false)
            v.findViewById<TextView>(R.id.tvItemIcon).text = item.icon
            v.findViewById<TextView>(R.id.tvItemTitle).setText(item.title)
            v.findViewById<TextView>(R.id.tvItemSub).text = item.subtitle()
            v.setOnClickListener { item.onClick() }
            llItems.addView(v)
        }
        Fonts.apply(llItems)
    }

    private fun telegramSubtitle(): String {
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("telegram_enabled", true)) return getString(R.string.channel_disabled)
        val session = java.io.File(filesDir, "virapay_session.session")
        val on = prefs.getBoolean("telegram_authorized", false) && session.exists() && session.length() > 0
        return getString(if (on) R.string.channel_connected else R.string.settings_telegram_sub)
    }

    private fun baleSubtitle(): String {
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("bale_enabled", false)) return getString(R.string.channel_disabled)
        val session = java.io.File(filesDir, "bale_admin.session")
        if (!session.exists() || session.length() == 0L) return getString(R.string.bale_need_token)
        val user = prefs.getString("bale_user_name", "").orEmpty()
        return if (user.isNotBlank()) getString(R.string.bale_ready_user, user) else getString(R.string.bale_ready)
    }

    private fun approveLabel(): String {
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        return prefs.getString("pay_approve_label", null)?.trim().orEmpty()
            .ifBlank { getString(R.string.detect_default_approve) }
    }

    private fun showDetectDialog() {
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_detect, null)
        val etTriggers = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etTriggers)
        val etApprove = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etApproveLabel)
        etTriggers.setText(
            prefs.getString("pay_triggers", null)?.ifBlank { null }
                ?: getString(R.string.detect_default_triggers)
        )
        etApprove.setText(approveLabel())
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detect_title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val triggers = etTriggers.text?.toString().orEmpty().trim()
                val label = etApprove.text?.toString().orEmpty().trim()
                prefs.edit()
                    .putString("pay_triggers", triggers.ifBlank { getString(R.string.detect_default_triggers) })
                    .putString("pay_approve_label", label.ifBlank { getString(R.string.detect_default_approve) })
                    .apply()
                toast(R.string.detect_saved)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dialog)
    }

    /** PIN: 4 to 6 digits; the current PIN is required to change it. */
    private fun showChangePinDialog() {
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_pin_change, null)
        val etOld = view.findViewById<TextInputEditText>(R.id.etOldPin)
        val etNew = view.findViewById<TextInputEditText>(R.id.etNewPin)
        val etConfirm = view.findViewById<TextInputEditText>(R.id.etConfirmPin)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.change_pin)
            .setView(view)
            .setPositiveButton(R.string.set_pin, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val old = etOld.text?.toString().orEmpty()
                val new = etNew.text?.toString().orEmpty()
                when {
                    !PinStore.verify(prefs, old) -> toast(R.string.pin_wrong)
                    !PinStore.isValid(new) -> toast(R.string.pin_short)
                    new != etConfirm.text?.toString().orEmpty() -> toast(R.string.pin_mismatch)
                    else -> {
                        PinStore.set(prefs, new)
                        toast(R.string.pin_changed)
                        dialog.dismiss()
                    }
                }
            }
        }
        showWithFont(dialog)
    }
}
