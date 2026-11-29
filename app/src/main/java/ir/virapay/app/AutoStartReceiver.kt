package ir.virapay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat

/**
 * Restarts the gateway automatically after reboot, package update, or when the
 * network (including VPN) becomes available again — but only if the user had
 * previously turned the gateway on.
 */
class AutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val prefs = context.getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_desired_running", false)) return

        val shouldStart = when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> true
            ConnectivityManager.CONNECTIVITY_ACTION -> isNetworkAvailable(context)
            else -> false
        }

        if (shouldStart && !GatewayService.running) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, GatewayService::class.java)
                )
                LogBus.append("✅ Auto-start: gateway restarted ($action)")
            } catch (e: Exception) {
                LogBus.append("❌ Auto-start failed: ${e.message}")
            }
        }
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
