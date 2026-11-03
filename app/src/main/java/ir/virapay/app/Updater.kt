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
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app updater based on GitHub Releases (modelled on Carunit-login-WP src/Updater.php):
 * latest release -> tag without "v" = version -> SemVer compare with BuildConfig.VERSION_NAME.
 * Result is cached 6h (failure 1h); draft / pre-release are ignored.
 * APK asset must be named ViraPay-<version>.apk; size and sha256 (GitHub "digest") are verified,
 * and the APK must be signed with the same certificate as the installed app.
 */
object Updater {
    data class Release(
        val version: String,
        val body: String,
        val htmlUrl: String,
        val apkUrl: String,
        val apkSize: Long,
        val sha256: String?
    )

    enum class Status { OK, NOT_ACCESSIBLE, NETWORK_ERROR, NO_RELEASE }

    data class Result(val status: Status, val release: Release?) {
        fun hasUpdate(): Boolean = release != null && SemVer.isNewer(release.version, BuildConfig.VERSION_NAME)
    }

    private const val PREFS = "ViraPayUpdater"
    private const val CACHE_TTL = 6 * 3600_000L
    private const val FAIL_TTL = 3600_000L
    private const val CHANNEL_ID = "virapay_updates"
    private const val NOTIF_ID = 4107
    private val APK_RE = Regex("^ViraPay-.+\\.apk$")

    val apiUrl: String get() = "https://api.github.com/repos/${AppConfig.UPDATE_REPO}/releases/latest"

    /** Parses a GitHub release JSON; null for draft/prerelease/no APK asset. */
    fun parseRelease(json: String): Release? {
        val o = JSONObject(json)
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val version = SemVer.normalize(o.optString("tag_name"))
        if (!SemVer.isValid(version)) return null
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (!APK_RE.matches(name)) continue
            val digest = a.optString("digest", "")
            val sha = if (digest.startsWith("sha256:")) digest.removePrefix("sha256:").lowercase() else null
            return Release(
                version, o.optString("body", ""), o.optString("html_url", ""),
                a.optString("browser_download_url"), a.optLong("size", -1), sha
            )
        }
        return null
    }

    /** Blocking. Uses the cache unless [force]. Call off the main thread. */
    fun check(ctx: Context, force: Boolean = false): Result {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now < p.getLong("expires", 0)) {
            val st = runCatching { Status.valueOf(p.getString("status", "") ?: "") }.getOrNull()
            if (st != null) {
                val raw = p.getString("json", null)
                return Result(st, raw?.let { runCatching { parseRelease(it) }.getOrNull() })
            }
        }
        var json: String? = null
        val status = try {
            val c = URL(apiUrl).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
            when (val code = c.responseCode) {
                200 -> {
                    json = c.inputStream.bufferedReader().use { it.readText() }
                    if (parseRelease(json!!) != null) Status.OK else Status.NO_RELEASE
                }
                401, 403, 404 -> Status.NOT_ACCESSIBLE.also { LogBus.append("⚠️ Update check: HTTP $code") }
                else -> Status.NETWORK_ERROR.also { LogBus.append("⚠️ Update check: HTTP $code") }
            }
        } catch (e: Exception) {
            Status.NETWORK_ERROR
        }
        p.edit()
            .putString("status", status.name)
            .putString("json", json)
            .putLong("expires", now + if (status == Status.OK) CACHE_TTL else FAIL_TTL)
            .apply()
        return Result(status, json?.let { runCatching { parseRelease(it) }.getOrNull() })
    }

    /** Background check (respects cache); notifies once per new version. */
    fun checkInBackground(ctx: Context) {
        val app = ctx.applicationContext
        Thread {
            try {
                val r = check(app)
                if (r.hasUpdate()) notifyOnce(app, r.release!!)
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun notifyOnce(ctx: Context, rel: Release) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString("notified", "") == rel.version) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, ctx.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val pi = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, AboutActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.update_notif_title, rel.version))
            .setContentText(ctx.getString(R.string.update_notif_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n)
            p.edit().putString("notified", rel.version).apply()
        } catch (_: SecurityException) {
        }
    }

    /** Blocking download + verification. Returns the verified file or throws with a Persian message. */
    fun download(ctx: Context, rel: Release, progress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "ViraPay-${rel.version}.apk")
        val c = URL(rel.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.instanceFollowRedirects = true
        c.setRequestProperty("Accept", "application/octet-stream")
        c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
        if (c.responseCode != 200) throw IllegalStateException(ctx.getString(R.string.update_err_download))
        val total = if (rel.apkSize > 0) rel.apkSize else c.contentLengthLong
        val md = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var last = -1
        c.inputStream.use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    o.write(buf, 0, n)
                    md.update(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        }
        if (rel.apkSize > 0 && out.length() != rel.apkSize) fail(out, ctx, R.string.update_err_verify)
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (rel.sha256 != null && sha != rel.sha256) fail(out, ctx, R.string.update_err_verify)
        if (!sameSigner(ctx, out)) fail(out, ctx, R.string.update_err_signer)
        return out
    }

    private fun fail(f: File, ctx: Context, msg: Int): Nothing {
        f.delete()
        throw IllegalStateException(ctx.getString(msg))
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(ctx: Context, apk: File): Boolean {
        val pm = ctx.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                val flag = PackageManager.GET_SIGNING_CERTIFICATES
                val a = pm.getPackageArchiveInfo(apk.path, flag)?.signingInfo ?: return false
                val me = pm.getPackageInfo(ctx.packageName, flag).signingInfo ?: return false
                val sa = (if (a.hasMultipleSigners()) a.apkContentsSigners else a.signingCertificateHistory).toSet()
                val sm = (if (me.hasMultipleSigners()) me.apkContentsSigners else me.signingCertificateHistory).toSet()
                sa.intersect(sm).isNotEmpty()
            } else {
                val a = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)?.signatures ?: return false
                val me = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures
                a.toSet() == me.toSet()
            }
        } catch (e: Exception) {
            false
        }
    }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun unknownSourcesIntent(ctx: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:" + ctx.packageName))

    fun installIntent(ctx: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".updates", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
