package ir.virapay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.core.content.ContextCompat

/**
 * Wakes the running gateway as soon as any SMS arrives. The receiver does not
 * read or forward the body: the engine re-reads the inbox and only sends
 * deposit SMS that pass the existing filters (OTP / password never leave).
 */
class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = context.getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_desired_running", false)) return
        if (GatewayService.running) {
            GatewayService.wakeEngine(context, "sms")
            return
        }
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, GatewayService::class.java)
            )
        } catch (e: Exception) {
            LogBus.append("⚠️ شروع درگاه پس از پیامک: ${e.message}")
        }
    }
}
