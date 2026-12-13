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
import kotlin.concurrent.thread

/** Tells both editions when a new message arrives. One watcher for the whole process. */
object MailWatch {
    private const val CHANNEL = "vp_mail"
    @Volatile private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        thread(name = "vp-mail", isDaemon = true) {
            while (true) {
                try {
                    check(app)
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(90_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun check(ctx: Context) {
        val fresh = SupportMail.arrivals(ctx)
        if (fresh.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.mail_channel), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = Intent(ctx, if (BuildConfig.IS_PRO) InboxActivity::class.java else AboutActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (!BuildConfig.IS_PRO) open.putExtra(AboutActivity.EXTRA_SUPPORT, true)
        val pending = PendingIntent.getActivity(
            ctx, 70, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fresh.take(3).forEach { row ->
            val note = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(ctx.getString(R.string.mail_arrived))
                .setContentText(row.second.take(120))
                .setStyle(NotificationCompat.BigTextStyle().bigText(row.second))
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            NotificationManagerCompat.from(ctx).notify(8000 + (row.first.hashCode() and 0xffff), note)
        }
    }
}
