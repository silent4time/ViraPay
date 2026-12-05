package ir.virapay.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Battery-exemption and OEM autostart helpers.
 *
 * The 15 s inbox poll can stall for minutes when an OEM battery manager
 * freezes a dataSync foreground service. The system exemption dialog plus a
 * best-effort link to each maker's autostart screen is the fix; a
 * process-lifetime wake lock is not used.
 */
object BatteryGuard {

    const val PREF_PROMPT_DONE = "battery_prompt_done"

    data class OemIntentSpec(
        val packageName: String,
        val className: String? = null,
        val action: String? = null
    )

    /** Normalized family: xiaomi, huawei, oppo, vivo, samsung, or null. */
    fun familyOf(manufacturer: String, brand: String = "", model: String = ""): String? {
        val s = listOf(manufacturer, brand, model).joinToString(" ").lowercase()
        return when {
            listOf("xiaomi", "redmi", "poco", "blackshark").any { it in s } -> "xiaomi"
            listOf("huawei", "honor").any { it in s } -> "huawei"
            listOf("oppo", "realme", "oneplus", "coloros").any { it in s } -> "oppo"
            listOf("vivo", "iqoo").any { it in s } -> "vivo"
            "samsung" in s -> "samsung"
            else -> null
        }
    }

    fun deviceFamily(): String? = familyOf(Build.MANUFACTURER ?: "", Build.BRAND ?: "", Build.MODEL ?: "")

    /** Best-effort components, tried in order. All launches are wrapped by the caller. */
    fun oemSpecsFor(family: String?): List<OemIntentSpec> = when (family) {
        "xiaomi" -> listOf(
            OemIntentSpec("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            OemIntentSpec("com.miui.securitycenter", action = "miui.intent.action.OP_AUTO_START"),
            OemIntentSpec("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
            OemIntentSpec("com.miui.securitycenter", action = "miui.intent.action.POWER_HIDE_MODE_APP_LIST")
        )
        "huawei" -> listOf(
            OemIntentSpec("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            OemIntentSpec("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            OemIntentSpec("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            OemIntentSpec("com.hihonor.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        )
        "oppo" -> listOf(
            OemIntentSpec("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            OemIntentSpec("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            OemIntentSpec("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            OemIntentSpec("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            OemIntentSpec("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
        )
        "vivo" -> listOf(
            OemIntentSpec("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            OemIntentSpec("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            OemIntentSpec("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        )
        "samsung" -> listOf(
            OemIntentSpec("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            OemIntentSpec("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            OemIntentSpec("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity")
        )
        else -> emptyList()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return true
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (e: Exception) {
            true
        }
    }

    fun requestIgnoreIntent(packageName: String): Intent {
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
    }

    fun appDetailsIntent(packageName: String): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
    }

    fun statusLabelRes(context: Context): Int =
        if (isIgnoringBatteryOptimizations(context)) R.string.battery_unrestricted
        else R.string.battery_restricted

    fun statusColorRes(context: Context): Int =
        if (isIgnoringBatteryOptimizations(context)) R.color.vp_success
        else R.color.vp_error

    fun settingsSubtitle(context: Context): String {
        val base = context.getString(statusLabelRes(context))
        return if (!isIgnoringBatteryOptimizations(context) && deviceFamily() != null) {
            context.getString(R.string.battery_settings_sub_oem, base)
        } else {
            base
        }
    }

    fun logIfRestricted(context: Context) {
        if (!isIgnoringBatteryOptimizations(context)) {
            LogBus.append(context.getString(R.string.log_battery_restricted))
        }
    }

    /**
     * First run after install: explain and request exemption when not already unrestricted.
     * Marked done after the dialog is shown (or skipped because already exempt).
     */
    fun maybePromptOnFirstRun(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREF_PROMPT_DONE, false)) return
        if (isIgnoringBatteryOptimizations(activity)) {
            prefs.edit().putBoolean(PREF_PROMPT_DONE, true).apply()
            return
        }
        prefs.edit().putBoolean(PREF_PROMPT_DONE, true).apply()
        showExplainAndFix(activity)
    }

    /** Called when the user starts the gateway while still battery-optimized. */
    fun promptWhenStartingGateway(activity: AppCompatActivity) {
        if (isIgnoringBatteryOptimizations(activity)) return
        showExplainAndFix(activity)
    }

    fun showExplainAndFix(activity: AppCompatActivity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val unrestricted = isIgnoringBatteryOptimizations(activity)
        val message = if (unrestricted && deviceFamily() != null) {
            activity.getString(R.string.battery_dialog_oem_only)
        } else if (unrestricted) {
            activity.getString(R.string.battery_already_ok)
        } else {
            activity.getString(R.string.battery_dialog_message)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.battery_dialog_title)
            .setMessage(message)
            .setNegativeButton(R.string.later, null)
            .create()
        if (!unrestricted) {
            dialog.setButton(AlertDialog.BUTTON_POSITIVE, activity.getString(R.string.battery_allow)) { _, _ ->
                openExemptionRequest(activity)
            }
        }
        if (deviceFamily() != null || !unrestricted) {
            val oemLabel = activity.getString(R.string.battery_oem_settings)
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, oemLabel) { _, _ ->
                openOemOrAppSettings(activity)
            }
        }
        dialog.setOnShowListener { Fonts.apply(dialog.window?.decorView) }
        try {
            dialog.show()
            Fonts.apply(dialog.window?.decorView)
        } catch (e: Exception) {
            if (!unrestricted) openExemptionRequest(activity)
        }
    }

    fun openExemptionRequest(activity: Activity): Boolean {
        if (isIgnoringBatteryOptimizations(activity)) return true
        val request = requestIgnoreIntent(activity.packageName)
        if (tryStart(activity, request)) return true
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (tryStart(activity, list)) return true
        return openOemOrAppSettings(activity)
    }

    fun openOemOrAppSettings(activity: Activity): Boolean {
        val pkg = activity.packageName
        val pm = activity.packageManager
        for (spec in oemSpecsFor(deviceFamily())) {
            val intent = intentFromSpec(spec)
            if (canResolve(pm, intent) && tryStart(activity, intent)) return true
        }
        return tryStart(activity, appDetailsIntent(pkg))
    }

    fun intentFromSpec(spec: OemIntentSpec): Intent {
        val intent = Intent()
        if (!spec.action.isNullOrBlank()) intent.action = spec.action
        if (!spec.className.isNullOrBlank()) {
            intent.setClassName(spec.packageName, spec.className)
        } else {
            intent.setPackage(spec.packageName)
        }
        return intent
    }

    private fun canResolve(pm: PackageManager, intent: Intent): Boolean {
        return try {
            intent.resolveActivity(pm) != null
        } catch (e: Exception) {
            false
        }
    }

    private fun tryStart(activity: Activity, intent: Intent): Boolean {
        return try {
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun bindStatusViews(status: android.widget.TextView, fixButton: View?) {
        val ctx = status.context
        val ok = isIgnoringBatteryOptimizations(ctx)
        status.setText(statusLabelRes(ctx))
        status.setTextColor(androidx.core.content.ContextCompat.getColor(ctx, statusColorRes(ctx)))
        fixButton?.visibility = if (ok) View.GONE else View.VISIBLE
    }
}
