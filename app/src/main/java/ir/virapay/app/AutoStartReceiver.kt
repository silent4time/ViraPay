package ir.virapay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Starts the gateway again after a package update, a reboot, or when the network (including VPN) comes back,
 * but only when [AutoStartPolicy] allows it (the user left it on, a license/SMS permission/ready shop exist).
 * If the system refuses, a notification lets the user open the app, which then starts the gateway.
 */
class AutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        try {
            ChatEngine.wake(context)
            BackupWorker.schedule(context)
        } catch (_: Exception) {
        }
        val reason = when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // An update by any route (in-app, file, store): if the gateway was meant to run, remember it
                // so the notification fallback and the app-open start still work when the system blocks us.
                if (AutoStart.desired(context)) {
                    context.getSharedPreferences(AutoStartPolicy.PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(AutoStartPolicy.KEY_PENDING, true).commit()
                }
                AutoStart.Reason.UPDATE
            }
            Intent.ACTION_BOOT_COMPLETED -> AutoStart.Reason.BOOT
            ConnectivityManager.CONNECTIVITY_ACTION -> {
                if (!isNetworkAvailable(context)) return
                AutoStart.Reason.OPEN
            }
            else -> return
        }
        if (action == ConnectivityManager.CONNECTIVITY_ACTION) {
            // A silent retry: no log line, no notification.
            if (!AutoStart.shouldStart(context)) return
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, GatewayService::class.java))
            } catch (_: Exception) {
            }
            return
        }
        AutoStart.tryStart(context, reason)
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
