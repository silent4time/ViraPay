package ir.virapay.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/** Tells both editions the moment a message arrives. One live watch for the process. */
object MailWatch {
    private const val CHANNEL = "vp_mail"
    private const val PREFS = "virapay_support"
    @Volatile private var started = false

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        thread(name = "vp-mail", isDaemon = true) {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var since = prefs.getString("mail_since", "").orEmpty()
            while (true) {
                try {
                    since = SupportMail.stream(since) { id, body ->
                        val text = SupportMail.textFor(app, body)
                        if (!text.isNullOrBlank() && unseen(prefs, id)) notify(app, id, text)
                        if (id.isNotBlank()) {
                            since = id
                            prefs.edit().putString("mail_since", id).apply()
                        }
                    }
                    prefs.edit().putString("mail_since", since).apply()
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(3_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun unseen(prefs: SharedPreferences, id: String): Boolean {
        if (id.isBlank()) return false
        val seen = HashSet(prefs.getStringSet("seen", emptySet()) ?: emptySet())
        if (id in seen) return false
        seen.add(id)
        prefs.edit().putStringSet("seen", seen).apply()
        return true
    }

    private fun notify(ctx: Context, id: String, text: String) {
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
        val note = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(ctx.getString(R.string.mail_arrived))
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        NotificationManagerCompat.from(ctx).notify(8000 + (id.hashCode() and 0xffff), note)
    }
}