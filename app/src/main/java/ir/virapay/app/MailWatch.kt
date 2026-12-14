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

/** Tells both editions when the server has a new unread message. One watch for the process. */
object MailWatch {
    private const val CHANNEL = "vp_mail"
    private const val PREFS = "virapay_support"
    @Volatile private var started = false
    @Volatile private var loops = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        try {
            ContextCompat.startForegroundService(app, Intent(app, ChatLinkService::class.java))
        } catch (_: Exception) {
            runLoops(app)
        }
    }

    fun runLoops(app: Context) {
        if (loops) return
        loops = true
        thread(name = "vp-mail-stream", isDaemon = true) {
            var pause = 400L
            while (true) {
                val began = System.currentTimeMillis()
                try {
                    SupportChat.follow(app) { text ->
                        notify(app, text.ifBlank { app.getString(R.string.mail_arrived) })
                    }
                } catch (_: Exception) {
                }
                val lived = System.currentTimeMillis() - began
                pause = if (lived > 8_000) 400L else (pause * 2).coerceAtMost(5_000L)
                try {
                    Thread.sleep(pause)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
        thread(name = "vp-mail", isDaemon = true) {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            while (true) {
                try {
                    val before = SupportChat.cachedUnread(app)
                    val count = SupportChat.refreshUnread(app)
                    if (count != null) {
                        val primed = prefs.getBoolean("primed", false)
                        prefs.edit().putInt("mail_unread", count).putBoolean("primed", true).apply()
                        if (primed && count > before) {
                            val text = SupportChat.cachedLatest(app).ifBlank { app.getString(R.string.mail_arrived) }
                            notify(app, text)
                        }
                    }
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(20_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun notify(ctx: Context, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.mail_channel), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = Intent(ctx, if (BuildConfig.IS_PRO) InboxActivity::class.java else ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            ctx, 70, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val note = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(ctx.getString(R.string.mail_arrived))
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        NotificationManagerCompat.from(ctx).notify(8010, note)
    }
}