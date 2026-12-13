package ir.virapay.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Lists the accesses the gateway needs, says why, and opens this phone's own
 * settings for each one. A green tick appears when that access is on.
 */
class PermissionsActivity : BaseActivity() {

    private lateinit var list: LinearLayout
    private var pendingRuntime: String? = null
    private val askedRuntime = HashSet<String>()
    private var askedBackground = false

    private val runtimeLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            pendingRuntime = null
            render()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)
        setupTopBar(R.string.access_title)
        list = findViewById(R.id.llPerms)
        findViewById<MaterialButton>(R.id.btnAccessDone).setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        if (askedBackground) {
            askedBackground = false
            askBackgroundConfirmed()
        }
        render()
    }

    private fun render() {
        list.removeAllViews()
        for (row in rows()) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_permission, list, false)
            v.findViewById<TextView>(R.id.tvPermTitle).setText(row.title)
            v.findViewById<TextView>(R.id.tvPermWhy).setText(row.why)
            val state = v.findViewById<TextView>(R.id.tvPermState)
            if (row.granted()) {
                state.text = getString(R.string.access_on)
                state.setTextColor(ContextCompat.getColor(this, R.color.vp_success))
                v.isClickable = false
            } else {
                state.setText(R.string.access_go)
                state.setTextColor(ContextCompat.getColor(this, R.color.vp_error))
                v.setOnClickListener { open(row) }
            }
            list.addView(v)
        }
        Fonts.apply(list)
    }

    private fun open(row: Row) {
        when (row.id) {
            "sms" -> askOrSettings(row.id, arrayOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS))
            "send" -> askOrSettings(row.id, arrayOf(Manifest.permission.SEND_SMS))
            "notif" -> askOrSettings(row.id, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            "camera" -> askOrSettings(row.id, arrayOf(Manifest.permission.CAMERA))
            "battery" -> startSafe(BatteryGuard.requestIgnoreIntent(packageName))
            "bg" -> {
                askedBackground = true
                if (!BatteryGuard.openOemOrAppSettings(this)) askedBackground = false
            }
            "install" -> startSafe(installIntent())
        }
    }

    private fun askOrSettings(id: String, perms: Array<String>) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        if (id !in askedRuntime) {
            askedRuntime.add(id)
            pendingRuntime = id
            runtimeLauncher.launch(missing.toTypedArray())
        } else {
            pendingRuntime = null
            startSafe(BatteryGuard.appDetailsIntent(packageName))
        }
    }

    private fun askBackgroundConfirmed() {
        if (BatteryGuard.isOemAutostartConfirmed(this)) return
        val dialog = MaterialAlertDialogBuilder(this)
            .setMessage(R.string.access_bg_ask)
            .setPositiveButton(R.string.access_yes) { _, _ ->
                BatteryGuard.markOemAutostartConfirmed(this)
                render()
            }
            .setNegativeButton(R.string.access_not_yet, null)
            .create()
        showWithFont(dialog)
    }

    private fun installIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
        } else {
            BatteryGuard.appDetailsIntent(packageName)
        }
    }

    private fun startSafe(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(BatteryGuard.appDetailsIntent(packageName))
            } catch (_: Exception) {
            }
        }
    }

    private fun granted(vararg perms: String): Boolean =
        perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun rows(): List<Row> {
        val out = ArrayList<Row>()
        out.add(Row("sms", R.string.access_sms_title, R.string.access_sms_why) {
            granted(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS)
        })
        out.add(Row("send", R.string.access_send_title, R.string.access_send_why) {
            granted(Manifest.permission.SEND_SMS)
        })
        if (Build.VERSION.SDK_INT >= 33) {
            out.add(Row("notif", R.string.access_notif_title, R.string.access_notif_why) {
                granted(Manifest.permission.POST_NOTIFICATIONS)
            })
        }
        out.add(Row("camera", R.string.access_camera_title, R.string.access_camera_why) {
            granted(Manifest.permission.CAMERA)
        })
        out.add(Row("battery", R.string.access_battery_title, R.string.access_battery_why) {
            BatteryGuard.isIgnoringBatteryOptimizations(this)
        })
        out.add(Row("bg", R.string.access_bg_title, R.string.access_bg_why) {
            BatteryGuard.isOemAutostartConfirmed(this) && !BatteryGuard.isBackgroundRestricted(this)
        })
        out.add(Row("install", R.string.access_install_title, R.string.access_install_why) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) packageManager.canRequestPackageInstalls() else true
        })
        return out
    }

    private class Row(
        val id: String,
        val title: Int,
        val why: Int,
        val granted: () -> Boolean
    )

    companion object {
        fun ready(ctx: android.content.Context): Boolean {
            val sms = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
            val battery = BatteryGuard.isIgnoringBatteryOptimizations(ctx)
            return sms && battery
        }
    }
}
