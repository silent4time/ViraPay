package ir.virapay.app

import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.concurrent.thread

/** One page for the backup file actions. Pro also stores the update-zip password here. */
class BackupFilesActivity : BaseActivity() {

    private class Item(
        @StringRes val title: Int,
        val icon: String,
        val onClick: () -> Unit
    )

    private lateinit var llItems: LinearLayout

    private val pickBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        askPassword(R.string.data_restore, confirm = false) { password -> restore(uri, password) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setupTopBar(R.string.data_files)
        llItems = findViewById(R.id.llItems)
        render()
    }

    private fun render() {
        val items = pageItems(BuildConfig.IS_PRO)
        llItems.removeAllViews()
        for (item in items) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_setting, llItems, false)
            v.findViewById<TextView>(R.id.tvItemIcon).text = item.icon
            v.findViewById<TextView>(R.id.tvItemTitle).setText(item.title)
            v.findViewById<TextView>(R.id.tvItemSub).visibility = View.GONE
            v.setOnClickListener { item.onClick() }
            llItems.addView(v)
        }
        Fonts.apply(llItems)
    }

    private fun pageItems(pro: Boolean): List<Item> {
        val items = mutableListOf(
            Item(R.string.data_backup, "💾") {
                askPassword(R.string.data_backup, confirm = true) { password -> manualBackup(password) }
            },
            Item(R.string.data_restore, "📥") {
                pickBackup.launch(arrayOf("*/*"))
            }
        )
        if (pro) {
            items.add(Item(R.string.pro_zip_password, "🔒") {
                askPassword(R.string.pro_zip_password, confirm = false) { password ->
                    ZipSecret.save(this, password)
                    toast(R.string.pro_zip_saved)
                }
            })
        }
        return items
    }

    private fun askPassword(@StringRes title: Int, confirm: Boolean, onReady: (String) -> Unit) {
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
            .setTitle(title)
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
            }
        }
    }

    companion object {
        fun titles(pro: Boolean): List<Int> = buildList {
            add(R.string.data_backup)
            add(R.string.data_restore)
            if (pro) add(R.string.pro_zip_password)
        }
    }
}
