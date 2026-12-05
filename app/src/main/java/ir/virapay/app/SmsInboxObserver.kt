package ir.virapay.app

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony

/**
 * Second wake path when SMS_RECEIVED is dropped by the OEM: any change to the
 * SMS provider wakes the engine, which then polls the inbox (15 s fallback
 * remains). Debounced so a burst of provider callbacks is one wake.
 */
class SmsInboxObserver(private val context: Context) : ContentObserver(Handler(Looper.getMainLooper())) {

    private val debounce = Handler(Looper.getMainLooper())
    private val runWake = Runnable { GatewayService.wakeEngine(context, "sms") }

    override fun onChange(selfChange: Boolean) {
        onChange(selfChange, null)
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        debounce.removeCallbacks(runWake)
        debounce.postDelayed(runWake, 250)
    }

    fun register() {
        try {
            context.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, this)
        } catch (e: Exception) {
            LogBus.append("⚠️ ناظر صندوق پیامک ثبت نشد: ${e.message}")
        }
    }

    fun unregister() {
        try {
            debounce.removeCallbacks(runWake)
            context.contentResolver.unregisterContentObserver(this)
        } catch (_: Exception) {
        }
    }
}
