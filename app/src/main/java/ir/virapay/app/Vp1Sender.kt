package ir.virapay.app

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends one compact VP1 SMS (SPEC §1.1, §6.3) from this phone's SIM to the shop's SMS-panel line.
 *
 * - Only Latin VP1 text (≤160 chars, one part) is ever sent; the bank SMS body never leaves the phone.
 * - Uses the default SMS SIM ([SubscriptionManager.getDefaultSmsSubscriptionId]); no phone-state permission.
 * - Blocks until the radio reports the result of the *sent* intent (or [TIMEOUT_SECONDS]).
 * - Counts SMS sent today for the «پیامک‌های ارسالی امروز» counter.
 */
object Vp1Sender {
    private const val ACTION = "ir.virapay.app.VP1_SENT"
    private const val TIMEOUT_SECONDS = 60L
    private const val PREFS = "ViraPayVp1"
    private val TEXT = Regex("^VP1 [A-Z0-9 \\-]{20,150}$")
    private val LINE = Regex("^[0-9+]{5,16}$")

    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    fun send(ctx: Context, line: String, text: String): String {
        if (!hasPermission(ctx)) return "no_permission"
        if (!LINE.matches(line) || !TEXT.matches(text) || text.length > 160) return "error:bad_input"
        val manager = smsManager(ctx) ?: return "error:no_sms_manager"
        val result = AtomicInteger(Int.MIN_VALUE)
        val latch = CountDownLatch(1)
        val action = ACTION + "." + UUID.randomUUID().toString()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                result.set(resultCode)
                latch.countDown()
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            val sent = PendingIntent.getBroadcast(ctx, 0, Intent(action).setPackage(ctx.packageName), flags)
            manager.sendTextMessage(line, null, text, sent, null)
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                "timeout"
            } else if (result.get() == Activity.RESULT_OK) {
                countToday(ctx)
                "ok"
            } else {
                "error:" + result.get()
            }
        } catch (e: SecurityException) {
            "no_permission"
        } catch (e: Exception) {
            "error:" + (e.javaClass.simpleName)
        } finally {
            try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun smsManager(ctx: Context): SmsManager? = try {
        val sub = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base?.createForSubscriptionId(sub) else base
        } else {
            if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) SmsManager.getSmsManagerForSubscriptionId(sub)
            else SmsManager.getDefault()
        }
    } catch (e: Exception) {
        null
    }

    private fun dayKey(): String {
        val c = java.util.Calendar.getInstance()
        return "sent_" + c.get(java.util.Calendar.YEAR) + "_" + c.get(java.util.Calendar.DAY_OF_YEAR)
    }

    @Synchronized
    private fun countToday(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = dayKey()
        p.edit().clear().putInt(key, p.getInt(key, 0) + 1).apply()
    }

    fun sentToday(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(dayKey(), 0)
}
