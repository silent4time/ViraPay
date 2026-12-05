package ir.virapay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlin.concurrent.thread

class GatewayService : Service() {

    companion object {
        private const val CHANNEL_ID = "virapay_gateway"
        private const val NOTIF_ID = 1

        @Volatile
        var running = false

        /** idle | connecting | connected | error */
        @Volatile
        var connection = "idle"

        /** Per-channel: idle | connecting | connected | error | disabled | unconfigured */
        @Volatile
        var telegramConnection = "idle"

        @Volatile
        var baleConnection = "idle"

        /** idle | connecting | connected | error | auth | disabled */
        @Volatile
        var apiConnection = "idle"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
        } catch (e: Exception) {
            LogBus.append("❌ Cannot start foreground service: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        if (running) return START_STICKY

        Updater.checkInBackground(this)

        // Settings come from storage so a system restart (null intent) still works
        val prefs = getSharedPreferences("ViraPayPrefs", Context.MODE_PRIVATE)
        val rawApiId = prefs.getString("api_id", "")?.toIntOrNull()
        val apiId = if (rawApiId != null && rawApiId > 0) rawApiId else AppConfig.DEFAULT_API_ID
        val apiHash = prefs.getString("api_hash", "").takeIf { !it.isNullOrBlank() } ?: AppConfig.DEFAULT_API_HASH
        val configObj = org.json.JSONObject(
            Store.configJson(this, LicenseManager.maxBots(this), LicenseManager.maxCards(this))
        )
        val tgEnabled = prefs.getBoolean("telegram_enabled", true)
        val baleEnabled = prefs.getBoolean("bale_enabled", false)
        // Global detection phrase was removed from settings (per-store only since 1.9.6):
        // ignore any stale pay_triggers / pay_approve_label prefs and always send the defaults.
        val triggerText = "یک پرداخت جدید انجام شده است\nخرید سرویس جدید"
        val triggerArr = org.json.JSONArray()
        triggerText.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { triggerArr.put(it) }
        configObj.put(
            "rules",
            org.json.JSONObject()
                .put("triggers", triggerArr)
                .put(
                    "approve_label",
                    "تایید پرداخت"
                )
        )
        configObj.put(
            "channels",
            org.json.JSONObject()
                .put("telegram", org.json.JSONObject().put("enabled", tgEnabled))
                .put(
                    "bale",
                    org.json.JSONObject()
                        .put("enabled", baleEnabled)
                        .put("token", prefs.getString("bale_token", "") ?: "")
                        .put("chat_id", prefs.getString("bale_chat_id", "") ?: "")
                )
        )
        val config = configObj.toString()
        val botsArr = configObj.getJSONArray("bots")
        if (botsArr.length() == 0) {
            LogBus.append("❌ فروشگاهی برای شروع درگاه نیست. کیوسک به کارت نیاز دارد و ویترین به آدرس، توکن و سرشماره.")
            stopSelf()
            return START_NOT_STICKY
        }

        var useTg = false
        var useBale = false
        var useApi = false
        for (i in 0 until botsArr.length()) {
            val bot = botsArr.getJSONObject(i)
            if (bot.optString("kind") == "vitrin") {
                useApi = true
            } else {
                if (bot.optJSONObject("dest") != null) useApi = true
                if (bot.optString("username").isNotBlank()) useTg = true
                if (bot.optString("bale_username").isNotBlank()) useBale = true
            }
        }

        running = true
        val baleSession = java.io.File(filesDir, "bale_admin.session")
        telegramConnection = if (tgEnabled && useTg) "connecting" else "disabled"
        baleConnection = when {
            !baleEnabled || !useBale -> "disabled"
            !baleSession.exists() || baleSession.length() == 0L -> "unconfigured"
            else -> "connecting"
        }
        apiConnection = if (useApi) "connecting" else "disabled"
        connection = "connecting"
        val service = this
        thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                Python.getInstance().getModule("virapay_engine").callAttr(
                    "start_gateway_loop", service, filesDir.absolutePath, apiId, apiHash, config
                )
            } catch (e: Exception) {
                connection = "error"
                LogBus.append("❌ Service error: ${e.message}")
            } finally {
                running = false
                connection = "idle"
                telegramConnection = "idle"
                baleConnection = "idle"
                apiConnection = "idle"
                LogBus.append("🔴 Gateway stopped. / درگاه متوقف شد.")
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            if (Python.isStarted()) {
                Python.getInstance().getModule("virapay_engine").callAttr("stop_gateway")
            }
        } catch (e: Exception) {
            LogBus.append("Stop error: ${e.message}")
        }
        super.onDestroy()
    }

    // ---- Called from Python (virapay_engine.py) ----

    fun appendLog(msg: String) = LogBus.append(msg)

    fun getSmsInboxJson(): String = SmsReader.readInboxJson(this)

    fun setConnection(state: String) {
        connection = state
    }

    /** Called from Python. One channel failing must not clear the other. */
    fun setChannelConnection(channel: String, state: String) {
        when (channel) {
            "bale" -> baleConnection = state
            "api" -> apiConnection = state
            else -> telegramConnection = state
        }
        val channels = listOf(telegramConnection, baleConnection, apiConnection)
        connection = when {
            channels.any { it == "connected" } -> "connected"
            channels.any { it == "connecting" } -> "connecting"
            channels.any { it == "error" || it == "auth" } -> "error"
            else -> "idle"
        }
    }

    fun recordTransaction(bot: String, card: String, rial: Long, ok: Boolean,
                          source: String = "", bank: String = "", userId: String = "") {
        Stats.record(applicationContext, bot, card, rial, ok, source, bank, userId)
    }

    /**
     * Called from Python (deposit pipeline, SPEC §6.3). Sends one VP1 text to the SMS-panel line
     * and waits for the radio's result. Returns ok | no_permission | error:<code> | timeout.
     */
    fun sendVp1Sms(line: String, text: String): String = Vp1Sender.send(applicationContext, line, text)

    /** Called from Python with the receipt photo bytes. Returns OCR text, or ENGINE:reason. */
    fun ocrReceipt(data: ByteArray?): String = ReceiptOcr.recognize(applicationContext, data)

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ViraPay Gateway", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.gateway_running))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
