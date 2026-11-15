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
 * In-app updater based on GitHub Releases.
 * Latest stable release -> tag without "v" = version -> SemVer compare with BuildConfig.VERSION_NAME.
 * Draft and pre-release are ignored. A private repository works when the About screen has a
 * GitHub token; the token stays on the phone and is sent only to api.github.com or github.com.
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

    enum class Status { OK, NOT_ACCESSIBLE, BAD_TOKEN, NETWORK_ERROR, NO_RELEASE }

    data class Result(val status: Status, val release: Release?) {
        fun hasUpdate(): Boolean = release != null && SemVer.isNewer(release.version, BuildConfig.VERSION_NAME)
    }

    private const val PREFS = "ViraPayUpdater"
    private const val CACHE_TTL = 6 * 3600_000L
    private const val FAIL_TTL = 3600_000L
    private const val TOKEN_KEY = "github_token"

    fun githubToken(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN_KEY, "").orEmpty().trim()

    /** Saves the token on this phone only. A change drops the cached release check. */
    fun saveGithubToken(ctx: Context, token: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = token.trim()
        val prev = p.getString(TOKEN_KEY, "").orEmpty()
        val edit = p.edit().putString(TOKEN_KEY, next)
        if (prev != next) edit.remove("expires").remove("json").remove("status")
        edit.apply()
    }

    /** Bearer value, or null when the user left the token empty. */
    internal fun authorizationValue(token: String): String? {
        val t = token.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        return "Bearer $t"
    }

    /** The token must not be sent to the file host that GitHub redirects to. */
    internal fun hostAllowsAuth(host: String): Boolean {
        val h = host.lowercase()
        return h == "api.github.com" || h == "github.com"
    }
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
            val api = a.optString("url", "")
            val browser = a.optString("browser_download_url", "")
            val apkUrl = if (api.startsWith("https://api.github.com/")) api else browser
            return Release(
                version, o.optString("body", ""), o.optString("html_url", ""),
                apkUrl, a.optLong("size", -1), sha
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
        val token = githubToken(ctx)
        if (token.isNotEmpty() && authorizationValue(token) == null) {
            p.edit().putString("status", Status.BAD_TOKEN.name).remove("json")
                .putLong("expires", now + FAIL_TTL).apply()
            return Result(Status.BAD_TOKEN, null)
        }
        val status = try {
            val c = open(apiUrl, "application/vnd.github+json", token, followRedirects = true)
            when (val code = c.responseCode) {
                200 -> {
                    json = c.inputStream.bufferedReader().use { it.readText() }
                    if (parseRelease(json!!) != null) Status.OK else Status.NO_RELEASE
                }
                401 -> Status.BAD_TOKEN.also { LogBus.append("⚠️ Update check: HTTP 401") }
                403, 404 -> Status.NOT_ACCESSIBLE.also { LogBus.append("⚠️ Update check: HTTP $code") }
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
        val token = githubToken(ctx)
        var url = rel.apkUrl
        var body: HttpURLConnection? = null
        for (hop in 0 until 5) {
            val c = open(url, "application/octet-stream", token, followRedirects = false)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException(ctx.getString(R.string.update_err_download))
                url = nextUrl(url, loc)
                continue
            }
            if (code != 200) {
                c.disconnect()
                throw IllegalStateException(ctx.getString(R.string.update_err_download))
            }
            body = c
            break
        }
        val c = body ?: throw IllegalStateException(ctx.getString(R.string.update_err_download))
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

    internal fun nextUrl(current: String, location: String): String {
        val loc = location.trim()
        if (loc.startsWith("https://") || loc.startsWith("http://")) return loc
        return URL(URL(current), loc).toString()
    }

    private fun open(url: String, accept: String, token: String, followRedirects: Boolean): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.instanceFollowRedirects = followRedirects
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
        val host = runCatching { URL(url).host }.getOrDefault("")
        if (hostAllowsAuth(host)) {
            authorizationValue(token)?.let { c.setRequestProperty("Authorization", it) }
        }
        return c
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
