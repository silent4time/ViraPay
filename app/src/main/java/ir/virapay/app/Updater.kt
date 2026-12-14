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
 * In-app updater. Both editions read the public release list at [apiUrl].
 * No token is shipped in the APK. Regular downloads the APK. Pro downloads a
 * password zip and opens it with the password stored in Android Keystore.
 * The APK certificate SHA-256 must match [PINNED_CERT_SHA256] and the installed app.
 */
object Updater {
    const val RELEASES_REPO = "silent4time/ViraPay-releases"
    const val PINNED_CERT_SHA256 = "1aadcb93167f387e12067c057e82f90e880622981411d7867dc357fc1a64e292"
    data class Release(
        val version: String,
        val body: String,
        val htmlUrl: String,
        val apkUrl: String,
        val apkSize: Long,
        val sha256: String?,
        /** Unix seconds after which [apkUrl] (a short-lived signed link) is no longer valid. */
        val expires: Long = 0
    )

    enum class Status { OK, NOT_ACCESSIBLE, NETWORK_ERROR, NO_RELEASE, LICENSE_REQUIRED, NOT_CONFIGURED, RATE_LIMITED }

    data class Result(val status: Status, val release: Release?) {
        fun hasUpdate(): Boolean = release != null && SemVer.isNewer(release.version, BuildConfig.VERSION_NAME)
    }

    /** New prefs file for server-based checks (old cached GitHub answers are not reused). */
    private const val PREFS = "ViraPayUpdaterServer"
    /** 2.0.1 kept a GitHub token here; it is wiped on first run of this version. */
    private const val LEGACY_PREFS = "ViraPayUpdater"
    private const val CACHE_TTL = 6 * 3600_000L
    private const val FAIL_TTL = 3600_000L
    private const val CHANNEL_ID = "virapay_updates"
    private const val NOTIF_ID = 4107

    val apiUrl: String get() = "https://api.github.com/repos/$RELEASES_REPO/releases/latest"

    fun configured(): Boolean = true

    fun pinnedCert(sha256: String): Boolean = sha256.equals(PINNED_CERT_SHA256, ignoreCase = true)

    /** Parses a public GitHub release. Drafts and pre-releases are ignored. */
    fun parseRelease(json: String, pro: Boolean = BuildConfig.IS_PRO): Release? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val version = SemVer.normalize(o.optString("tag_name").ifBlank { o.optString("version") })
        if (!SemVer.isValid(version)) return null
        val assets = o.optJSONArray("assets") ?: return null
        val want = if (pro) Regex("^ViraPayPro-.+\\.zip$") else Regex("^ViraPay-(?!Pro).+\\.apk$")
        val prefix = "https://github.com/$RELEASES_REPO/releases/download/"
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!want.matches(name)) continue
            val url = asset.optString("browser_download_url").ifBlank { asset.optString("url") }
            if (!url.startsWith(prefix)) return null
            val digest = asset.optString("digest").removePrefix("sha256:").lowercase()
            val sha = digest.takeIf { Regex("^[0-9a-f]{64}$").matches(it) }
            return Release(version, o.optString("body", ""), o.optString("html_url"), url, asset.optLong("size", -1), sha, 0)
        }
        return null
    }

    /** Maps server error codes/HTTP status to a Status. */
    fun statusFor(code: Int, error: String): Status = when {
        error == "license_required" || code == 403 && error.isEmpty() -> Status.LICENSE_REQUIRED
        error == "rate_limited" || code == 429 -> Status.RATE_LIMITED
        error == "no_release" || code == 404 -> Status.NO_RELEASE
        error == "not_configured" || code == 503 -> Status.NOT_ACCESSIBLE
        else -> Status.NETWORK_ERROR
    }

    /** Removes the GitHub token (and old cache) that 2.0.1 stored on the phone. */
    fun purgeLegacy(ctx: Context) {
        val old = ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        if (old.all.isNotEmpty()) old.edit().clear().apply()
    }

    /** Drops the cached answer, e.g. right after a license is activated. */
    fun clearCache(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("expires").remove("json").remove("status").apply()
    }

    /** Blocking. Uses the cache unless [force]. Call off the main thread. */
    fun check(ctx: Context, force: Boolean = false): Result {
        purgeLegacy(ctx)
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
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
            val code = c.responseCode
            if (code == 200) {
                json = c.inputStream.bufferedReader().use { it.readText() }
                if (parseRelease(json!!) != null) Status.OK else Status.NO_RELEASE
            } else {
                val err = runCatching {
                    JSONObject(c.errorStream.bufferedReader().use { it.readText() }).optString("error")
                }.getOrDefault("")
                LogBus.append("⚠️ Update check: HTTP $code $err")
                statusFor(code, err)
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

    /** Blocking download + verification. Returns the verified APK or throws with a Persian message. */
    fun download(ctx: Context, rel: Release, progress: (Int) -> Unit): File {
        if (!rel.apkUrl.startsWith("https://github.com/$RELEASES_REPO/releases/download/")) {
            throw IllegalStateException(ctx.getString(R.string.update_err_download))
        }
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val packed = File(dir, if (BuildConfig.IS_PRO) "update.zip" else "update.apk")
        val c = openDownload(rel.apkUrl)
        val total = if (rel.apkSize > 0) rel.apkSize else c.contentLengthLong
        val md = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var last = -1
        c.inputStream.use { input ->
            packed.outputStream().use { o ->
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
        if (rel.apkSize > 0 && packed.length() != rel.apkSize) fail(packed, ctx, R.string.update_err_verify)
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (rel.sha256 != null && sha != rel.sha256) fail(packed, ctx, R.string.update_err_verify)
        val apk = if (BuildConfig.IS_PRO) openZip(ctx, packed, dir) else packed
        if (!trustedApk(ctx, apk)) fail(apk, ctx, R.string.update_err_signer)
        return apk
    }

    /** Opens the Pro update zip. A wrong password is not a network error. */
    fun openZip(ctx: Context, zip: File, dir: File): File {
        val password = ZipSecret.load(ctx) ?: throw IllegalStateException(ctx.getString(R.string.update_need_zip_password))
        return try {
            unzip(zip, password, dir)
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(ctx.getString(R.string.update_zip_wrong))
        }
    }

    fun unzip(zip: File, password: String, dir: File): File {
        val archive = net.lingala.zip4j.ZipFile(zip, password.toCharArray())
        archive.extractAll(dir.absolutePath)
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".apk") && it != zip }
            ?: throw IllegalStateException("no apk")
    }

    fun trustedApk(ctx: Context, apk: File): Boolean {
        val sha = apkCertSha256(apk) ?: return false
        return pinnedCert(sha) && sameSigner(ctx, apk)
    }

    fun apkCertSha256(apk: File): String? {
        return try {
            java.util.jar.JarFile(apk).use { jar ->
                val entry = jar.entries().asSequence().firstOrNull {
                    val n = it.name.uppercase()
                    n.startsWith("META-INF/") && (n.endsWith(".RSA") || n.endsWith(".EC") || n.endsWith(".DSA"))
                } ?: return null
                val certs = java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificates(jar.getInputStream(entry))
                val cert = certs.firstOrNull() ?: return null
                MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun openDownload(url: String): HttpURLConnection {
        var current = url
        repeat(5) {
            if (!allowedDownload(current, first = current == url)) {
                throw IllegalStateException("download")
            }
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.setRequestProperty("Accept", "application/octet-stream")
            c.setRequestProperty("User-Agent", "ViraPay/" + BuildConfig.VERSION_NAME)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IllegalStateException("download")
                c.disconnect()
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code != 200) throw IllegalStateException("download")
            return c
        }
        throw IllegalStateException("download")
    }

    private fun allowedDownload(url: String, first: Boolean): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        if (first) return url.startsWith("https://github.com/$RELEASES_REPO/releases/download/")
        return host == "github.com" || host.endsWith(".githubusercontent.com")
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

    /**
     * Call right before the installer opens. If the gateway is on, remember (flushed to disk with commit(),
     * because the package replacement kills this process) that it must come back by itself after the update.
     */
    fun prepareAutoStartBeforeInstall(ctx: Context) = AutoStart.markBeforeInstall(ctx)

    fun installIntent(ctx: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".updates", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
