package ir.virapay.app

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import androidx.activity.result.ActivityResultLauncher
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
    const val PREF_OEM_AUTOSTART = "oem_autostart_confirmed"
    private const val PREFS = "ViraPayPrefs"

    /** What the row and prompts should show. Pure, so it is unit-tested. */
    data class Snapshot(
        val ignoringBattery: Boolean,
        val backgroundRestricted: Boolean,
        val family: String?,
        val oemConfirmed: Boolean
    ) {
        /** Android-readable limits: battery optimization or the API 28+ background restriction. */
        val hardRestricted: Boolean get() = !ignoringBattery || backgroundRestricted

        val level: Level
            get() = when {
                hardRestricted -> Level.RESTRICTED
                !family.isNullOrEmpty() && !oemConfirmed -> Level.OEM_PENDING
                else -> Level.OK
            }

        val shouldPromptOnStart: Boolean get() = hardRestricted
        val shouldAskOemConfirm: Boolean get() = !hardRestricted && !family.isNullOrEmpty() && !oemConfirmed
        val fullyOk: Boolean get() = level == Level.OK
    }

    enum class Level { OK, OEM_PENDING, RESTRICTED }

    /** Set just before an exemption or autostart screen is opened; consumed in [onReturned]. */
    @Volatile
    var pendingReturn: String? = null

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

    /** API 28+: the user turned on "Restrict background activity" for this app. Below 28, always false. */
    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.isBackgroundRestricted == true
        } catch (e: Exception) {
            false
        }
    }

    fun isOemAutostartConfirmed(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_OEM_AUTOSTART, false)

    fun markOemAutostartConfirmed(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_OEM_AUTOSTART, true).apply()
    }

    fun snapshot(context: Context, family: String? = deviceFamily()): Snapshot = Snapshot(
        ignoringBattery = isIgnoringBatteryOptimizations(context),
        backgroundRestricted = isBackgroundRestricted(context),
        family = family,
        oemConfirmed = isOemAutostartConfirmed(context)
    )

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

    fun statusLabelRes(snap: Snapshot): Int = when (snap.level) {
        Level.OK -> R.string.battery_unrestricted
        Level.OEM_PENDING -> R.string.battery_oem_pending
        Level.RESTRICTED -> R.string.battery_restricted
    }

    fun statusColorRes(snap: Snapshot): Int = when (snap.level) {
        Level.OK -> R.color.vp_success
        Level.OEM_PENDING -> R.color.vp_gold
        Level.RESTRICTED -> R.color.vp_error
    }

    fun settingsSubtitle(context: Context, snap: Snapshot = snapshot(context)): String {
        val label = context.getString(statusLabelRes(snap))
        return if (snap.level == Level.RESTRICTED && snap.family != null) {
            context.getString(R.string.battery_settings_sub_oem, label)
        } else {
            label
        }
    }

    fun logIfRestricted(context: Context, snap: Snapshot = snapshot(context)) {
        if (snap.hardRestricted) {
            LogBus.append(context.getString(R.string.log_battery_restricted))
        }
    }

    /**
     * First run after install: explain and request exemption when not already unrestricted.
     * Marked done after the dialog is shown (or skipped because already exempt).
     */
    fun maybePromptOnFirstRun(activity: AppCompatActivity, launcher: ActivityResultLauncher<Intent>? = null) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREF_PROMPT_DONE, false)) return
        val snap = snapshot(activity)
        prefs.edit().putBoolean(PREF_PROMPT_DONE, true).apply()
        if (snap.fullyOk) return
        showExplainAndFix(activity, launcher)
    }

    /** Called when the user starts the gateway. Only the readable (hard) limits trigger a prompt. */
    fun promptWhenStartingGateway(activity: AppCompatActivity, launcher: ActivityResultLauncher<Intent>? = null) {
        if (!snapshot(activity).shouldPromptOnStart) return
        showExplainAndFix(activity, launcher)
    }

    fun showExplainAndFix(activity: AppCompatActivity, launcher: ActivityResultLauncher<Intent>? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        val snap = snapshot(activity)
        val message = when (snap.level) {
            Level.OK -> activity.getString(R.string.battery_already_ok)
            Level.OEM_PENDING -> activity.getString(R.string.battery_dialog_oem_only)
            Level.RESTRICTED -> activity.getString(R.string.battery_dialog_message)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.battery_dialog_title)
            .setMessage(message)
            .setNegativeButton(R.string.later, null)
            .create()
        if (snap.hardRestricted) {
            dialog.setButton(AlertDialog.BUTTON_POSITIVE, activity.getString(R.string.battery_allow)) { _, _ ->
                openExemptionRequest(activity, launcher)
            }
        }
        if (snap.level != Level.OK) {
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, activity.getString(R.string.battery_oem_settings)) { _, _ ->
                openOemOrAppSettings(activity, launcher)
            }
        }
        dialog.setOnShowListener { Fonts.apply(dialog.window?.decorView) }
        try {
            dialog.show()
            Fonts.apply(dialog.window?.decorView)
        } catch (e: Exception) {
            if (snap.hardRestricted) openExemptionRequest(activity, launcher)
        }
    }

    fun openExemptionRequest(activity: Activity, launcher: ActivityResultLauncher<Intent>? = null): Boolean {
        if (isIgnoringBatteryOptimizations(activity) && !isBackgroundRestricted(activity)) return true
        val request = requestIgnoreIntent(activity.packageName)
        if (tryStart(activity, request, launcher, "exemption")) return true
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (tryStart(activity, list, launcher, "exemption")) return true
        return openOemOrAppSettings(activity, launcher)
    }

    fun openOemOrAppSettings(activity: Activity, launcher: ActivityResultLauncher<Intent>? = null): Boolean {
        val pkg = activity.packageName
        val pm = activity.packageManager
        for (spec in oemSpecsFor(deviceFamily())) {
            val intent = intentFromSpec(spec)
            if (canResolve(pm, intent) && tryStart(activity, intent, launcher, "oem")) return true
        }
        return tryStart(activity, appDetailsIntent(pkg), launcher, "oem")
    }

    /**
     * Call from the Activity Result callback (and it is safe after onResume too).
     * Re-reads the system flags; if the user just came back from an autostart screen,
     * asks them to confirm «آزاد کردم» because that OEM switch cannot be read by API.
     */
    fun onReturned(activity: AppCompatActivity, refresh: () -> Unit) {
        val kind = pendingReturn
        pendingReturn = null
        refresh()
        if (kind == "oem" && snapshot(activity).shouldAskOemConfirm) {
            askOemAutostartConfirm(activity, refresh)
        }
    }

    fun askOemAutostartConfirm(activity: AppCompatActivity, refresh: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.battery_oem_confirm_title)
            .setMessage(R.string.battery_oem_confirm_message)
            .setPositiveButton(R.string.battery_oem_confirm_yes) { _, _ ->
                markOemAutostartConfirmed(activity)
                refresh()
            }
            .setNegativeButton(R.string.battery_oem_confirm_no, null)
            .create()
        dialog.setOnShowListener { Fonts.apply(dialog.window?.decorView) }
        try {
            dialog.show()
            Fonts.apply(dialog.window?.decorView)
        } catch (e: Exception) {
            // The row stays pending; the user can confirm the next time they open this section.
        }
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

    private fun tryStart(
        activity: Activity,
        intent: Intent,
        launcher: ActivityResultLauncher<Intent>?,
        kind: String
    ): Boolean {
        return try {
            pendingReturn = kind
            if (launcher != null) launcher.launch(intent) else activity.startActivity(intent)
            true
        } catch (e: Exception) {
            if (pendingReturn == kind) pendingReturn = null
            false
        }
    }

    fun bindStatusViews(status: android.widget.TextView, fixButton: View?, snap: Snapshot = snapshot(status.context)) {
        status.setText(statusLabelRes(snap))
        status.setTextColor(androidx.core.content.ContextCompat.getColor(status.context, statusColorRes(snap)))
        fixButton?.visibility = if (snap.fullyOk) View.GONE else View.VISIBLE
    }
}
