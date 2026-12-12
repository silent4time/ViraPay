package ir.virapay.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Android side of the auto-start: reads the flags, asks [AutoStartPolicy], starts the gateway and,
 * when the system refuses (Android 12+ background limits, OEM task killers), leaves a notification
 * whose tap opens the app, which then starts the gateway by itself.
 * No shop address, token, SMS text or QR text is ever written to the log or the notification.
 */
object AutoStart {
    private const val CHANNEL_ID = "virapay_autostart"
    private const val NOTIF_ID = 4108

    enum class Reason { UPDATE, BOOT, SMS, OPEN }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(AutoStartPolicy.PREFS, Context.MODE_PRIVATE)

    fun desired(ctx: Context) = prefs(ctx).getBoolean(AutoStartPolicy.KEY_DESIRED, false)
    fun pending(ctx: Context) = prefs(ctx).getBoolean(AutoStartPolicy.KEY_PENDING, false)

    fun hasSmsPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

    fun shouldStart(ctx: Context): Boolean = AutoStartPolicy.shouldStart(
        desiredRunning = desired(ctx),
        pendingAfterUpdate = pending(ctx),
        isRunning = GatewayService.running,
        // Without a license the free limits apply (see MainActivity.startGateway), so the gateway may still run.
        hasLicense = LicenseManager.maxBots(ctx) > 0 && LicenseManager.maxCards(ctx) > 0,
        hasSmsPermission = hasSmsPermission(ctx),
        hasReadyShop = try { Store.readyShops(ctx).isNotEmpty() } catch (e: Exception) { false }
    )

    /** Written with commit() so it is on disk before the package replacement kills the process. */
    fun markBeforeInstall(ctx: Context) {
        if (!GatewayService.running && !desired(ctx)) return
        prefs(ctx).edit()
            .putBoolean(AutoStartPolicy.KEY_DESIRED, true)
            .putBoolean(AutoStartPolicy.KEY_PENDING, true)
            .commit()
    }

    /** The user pressed «توقف»: nothing may restart the gateway. */
    fun markStopped(ctx: Context) {
        prefs(ctx).edit()
            .putBoolean(AutoStartPolicy.KEY_DESIRED, false)
            .putBoolean(AutoStartPolicy.KEY_PENDING, false)
            .commit()
        cancelNotification(ctx)
    }

    /** The service is up: nothing is pending any more and the fallback notification goes away. */
    fun onServiceStarted(ctx: Context) {
        if (pending(ctx)) prefs(ctx).edit().putBoolean(AutoStartPolicy.KEY_PENDING, false).apply()
        cancelNotification(ctx)
    }

    /** Called from a receiver (no UI). Returns true when the start request was accepted by the system. */
    fun tryStart(ctx: Context, reason: Reason): Boolean {
        if (!shouldStart(ctx)) return false
        return try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, GatewayService::class.java))
            prefs(ctx).edit().putBoolean(AutoStartPolicy.KEY_PENDING, false).apply()
            LogBus.append(
                when (reason) {
                    Reason.UPDATE -> "✅ راه‌اندازی خودکار پس از به‌روزرسانی انجام شد"
                    Reason.BOOT -> "✅ راه‌اندازی خودکار پس از روشن شدن گوشی انجام شد"
                    Reason.SMS -> "✅ درگاه با رسیدن پیامک دوباره روشن شد"
                    Reason.OPEN -> "✅ درگاه هنگام باز شدن برنامه روشن شد"
                }
            )
            true
        } catch (e: Exception) {
            blocked(ctx, reason, e)
            false
        }
    }

    /** The system refused to start the service from the background: keep the wish and ask the user to tap. */
    fun blocked(ctx: Context, reason: Reason, e: Exception?) {
        prefs(ctx).edit().putBoolean(AutoStartPolicy.KEY_PENDING, true).apply()
        val why = e?.javaClass?.simpleName ?: "محدودیت سیستم"
        LogBus.append("⚠️ سیستم اجازهٔ روشن شدن خودکار درگاه را نداد ($why)؛ با ضربه روی اعلان، درگاه روشن می‌شود")
        notifyTap(ctx, reason)
    }

    private fun notifyTap(ctx: Context, reason: Reason) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, ctx.getString(R.string.autostart_channel), NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val open = PendingIntent.getActivity(
                ctx, 4108,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val text = ctx.getString(if (reason == Reason.UPDATE) R.string.autostart_notif_update else R.string.autostart_notif_boot)
            val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(ctx.getString(R.string.app_name))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n)
        } catch (_: Exception) {
            // No notification possible (permission or OEM): the next time the app is opened it starts the gateway anyway.
        }
    }

    fun cancelNotification(ctx: Context) {
        try {
            NotificationManagerCompat.from(ctx).cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }
}
