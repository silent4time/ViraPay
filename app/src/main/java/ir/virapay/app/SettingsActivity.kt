package ir.virapay.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlin.concurrent.thread

class SettingsActivity : BaseActivity() {

    private class Item(
        val icon: String,
        val title: Int,
        val subtitle: () -> String,
        val onClick: () -> Unit
    )

    private lateinit var llItems: LinearLayout

    private val pickBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        askPassword(confirm = false) { password -> restore(uri, password) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupTopBar(R.string.settings)
        llItems = findViewById(R.id.llItems)
    }

    override fun onResume() {
        super.onResume()
        render()
        thread {
            SupportChat.refreshUnread(this)
            runOnUiThread { if (!isFinishing) render() }
        }
    }

    private fun render() {
        val items = mutableListOf(
            Item("🔓", R.string.access_title, {
                if (PermissionsActivity.ready(this)) getString(R.string.access_on) else getString(R.string.access_go)
            }) {
                startActivity(Intent(this, PermissionsActivity::class.java))
            },
            Item("🤖", R.string.bots_title, { getString(R.string.settings_count_bots, Store.bots(this).size) }) {
                startActivity(Intent(this, BotsActivity::class.java))
            },
            Item("💳", R.string.cards_title, { getString(R.string.settings_count_cards, Store.cards(this).size) }) {
                startActivity(Intent(this, CardsActivity::class.java))
            },
            Item("🔑", R.string.change_pin, { getString(R.string.settings_pin_sub) }) { showChangePinDialog() }
        )
        items.add(
            Item("🛡️", R.string.section_license, {
                getString(
                    when {
                        LicenseManager.isLicensed(this) -> R.string.license_active
                        LicenseManager.enabled() -> R.string.license_free
                        else -> R.string.license_none
                    }
                )
            }) { startActivity(Intent(this, LicenseActivity::class.java)) }
        )
        items.add(
            Item("✉️", if (BuildConfig.IS_PRO) R.string.support_inbox else R.string.support_ticket, {
                val n = SupportChat.cachedUnread(this)
                if (n > 0) getString(R.string.support_unread_count, Jalali.persianDigits(n.toString()))
                else getString(R.string.support_inbox_sub)
            }) {
                val target = if (BuildConfig.IS_PRO) InboxActivity::class.java else ChatActivity::class.java
                startActivity(Intent(this, target))
            }
        )
        items.add(Item("💾", R.string.data_backup, { "" }) {
            askPassword(confirm = true) { password -> manualBackup(password) }
        })
        items.add(Item("📥", R.string.data_restore, { "" }) {
            pickBackup.launch(arrayOf("*/*"))
        })
        if (BuildConfig.IS_PRO) {
            items.add(Item("🔒", R.string.pro_zip_password, { "" }) {
                askPassword(confirm = false) { password ->
                    ZipSecret.save(this, password)
                    toast(R.string.pro_zip_saved)
                }
            })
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

    private fun askPassword(confirm: Boolean, onReady: (String) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val first = EditText(this).apply {
            hint = getString(R.string.data_backup_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val second = EditText(this).apply {
            hint = getString(R.string.data_backup_password_again)
            inputType = first.inputType
            visibility = if (confirm) View.VISIBLE else View.GONE
        }
        box.addView(first)
        box.addView(second)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (confirm) R.string.data_backup else R.string.data_restore)
            .setView(box)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = first.text?.toString().orEmpty()
                when {
                    password.length < 4 -> toast(R.string.data_backup_password_short)
                    confirm && password != second.text?.toString().orEmpty() -> toast(R.string.data_backup_password_mismatch)
                    else -> {
                        dialog.dismiss()
                        onReady(password)
                    }
                }
            }
        }
        showWithFont(dialog)
    }

    private fun manualBackup(password: String) {
        thread {
            val bytes = try {
                Backup.export(this, password)
            } catch (e: Exception) {
                null
            }
            if (bytes == null) {
                runOnUiThread { if (!isFinishing) toast(R.string.data_backup_fail) }
                return@thread
            }
            Backup.rememberPassword(this, password)
            if (BuildConfig.IS_PRO) BackupWorker.schedule(this)
            val name = Backup.filename(BuildConfig.IS_PRO, System.currentTimeMillis())
            val saved = Backup.saveToDownloads(this, name, bytes)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (saved) toast(R.string.data_backup_saved) else saveWithPicker(name, bytes)
            }
        }
    }

    private fun saveWithPicker(name: String, bytes: ByteArray) {
        pendingBytes = bytes
        createBackup.launch(name)
    }

    private var pendingBytes: ByteArray? = null

    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = pendingBytes
        pendingBytes = null
        if (uri == null || bytes == null) {
            toast(R.string.data_backup_fail)
            return@registerForActivityResult
        }
        thread {
            val ok = try {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
            } catch (e: Exception) {
                false
            }
            runOnUiThread { if (!isFinishing) toast(if (ok) R.string.data_backup_saved else R.string.data_backup_fail) }
        }
    }

    private fun restore(uri: Uri, password: String) {
        thread {
            val bytes = try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                null
            }
            val status = if (bytes == null) Backup.Status.CORRUPT else Backup.import(this, bytes, password)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                toast(when (status) {
                    Backup.Status.OK -> R.string.data_restore_ok
                    Backup.Status.WRONG_PASSWORD -> R.string.data_backup_wrong_password
                    Backup.Status.WRONG_EDITION -> R.string.data_backup_wrong_edition
                    Backup.Status.NEWER -> R.string.data_backup_newer
                    else -> R.string.data_backup_corrupt
                })
                if (status == Backup.Status.OK) render()
            }
        }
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
