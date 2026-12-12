package ir.virapay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Wakes the running gateway as soon as any SMS arrives. The receiver does not
 * read or forward the body: the engine re-reads the inbox and only sends
 * deposit SMS that pass the existing filters (OTP / password never leave).
 * If the gateway is not running, [AutoStartPolicy] decides whether this SMS may start it again.
 */
class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (GatewayService.running) {
            GatewayService.wakeEngine(context, "sms")
            return
        }
        AutoStart.tryStart(context, AutoStart.Reason.SMS)
    }
}
