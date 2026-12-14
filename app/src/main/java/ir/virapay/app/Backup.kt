package ir.virapay.app

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.work.ListenableWorker
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One encrypted file of the app's own data.
 * The password is chosen by the person and stretched with PBKDF2-HMAC-SHA256,
 * then the archive is sealed with AES-GCM. A device-bound key would not open
 * on another phone, which is the point of a backup. The license signing key
 * is left out.
 */
object Backup {
    private const val MAGIC = "VPBK"
    private const val FORMAT = 1
    private const val ITERATIONS = 100_000
    private const val PASS_PREFS = "virapay_backup"
    private val random = SecureRandom()

    private val prefNames = listOf(
        "virapay_chat",
        "virapay_support",
        "ViraPayPrefs",
        "ViraPayLicense",
        "virapay_buy",
        "virapay_orders",
        "virapay_issue",
        "ViraPayUpdaterServer",
        "ViraPayUpdater",
        "ViraPayData",
        "ViraPayVp1",
    )

    /** License signing private key. Never written into a backup. */
    private val dropped = mapOf("virapay_issue" to setOf("key"))

    enum class Status { OK, WRONG_PASSWORD, WRONG_EDITION, CORRUPT, NEWER, SHORT }

    fun rememberPassword(ctx: Context, password: String) {
        ctx.getSharedPreferences(PASS_PREFS, Context.MODE_PRIVATE)
            .edit().putString("pass", password).apply()
    }

    fun rememberedPassword(ctx: Context): String? =
        ctx.getSharedPreferences(PASS_PREFS, Context.MODE_PRIVATE).getString("pass", null)?.takeIf { it.length >= 4 }

    fun filename(pro: Boolean, whenAt: Long): String {
        val p = Jalali.parts(whenAt)
        val stamp = String.format(Locale.US, "%04d-%02d-%02d_%02d-%02d", p.year, p.month, p.day, p.hour, p.minute)
        val stem = if (pro) "ViraPayPro-backup-" else "ViraPay-Regular-backup-"
        return stem + stamp + ".vpbak"
    }

    fun export(ctx: Context, password: String, pro: Boolean = BuildConfig.IS_PRO, iterations: Int = ITERATIONS): ByteArray {
        val plain = zip(ctx, pro)
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val key = pbkdf2(password, salt, iterations)
        val sealed = aes(Cipher.ENCRYPT_MODE, key, iv, plain)
        val out = ByteArrayOutputStream(42 + sealed.size)
        out.write(MAGIC.toByteArray(Charsets.US_ASCII))
        out.write(FORMAT)
        out.write(if (pro) 1 else 0)
        out.write(intBytes(BuildConfig.VERSION_CODE))
        out.write(intBytes(iterations))
        out.write(salt)
        out.write(iv)
        out.write(sealed)
        return out.toByteArray()
    }

    fun inspectEdition(bytes: ByteArray): Boolean? {
        if (bytes.size < 42 || String(bytes, 0, 4, Charsets.US_ASCII) != MAGIC) return null
        if (bytes[4].toInt() != FORMAT) return null
        return bytes[5].toInt() == 1
    }

    fun import(ctx: Context, bytes: ByteArray, password: String, pro: Boolean = BuildConfig.IS_PRO): Status {
        if (bytes.size < 42 + 16 || String(bytes, 0, 4, Charsets.US_ASCII) != MAGIC) return Status.CORRUPT
        val format = bytes[4].toInt() and 0xff
        if (format > FORMAT) return Status.NEWER
        if (format != FORMAT) return Status.CORRUPT
        val filePro = bytes[5].toInt() == 1
        if (filePro != pro) return Status.WRONG_EDITION
        val version = intAt(bytes, 6)
        if (version > BuildConfig.VERSION_CODE) return Status.NEWER
        val iterations = intAt(bytes, 10)
        if (iterations !in 1..2_000_000) return Status.CORRUPT
        val salt = bytes.copyOfRange(14, 30)
        val iv = bytes.copyOfRange(30, 42)
        val ct = bytes.copyOfRange(42, bytes.size)
        if (ct.size < 16) return Status.CORRUPT
        val plain = try {
            aes(Cipher.DECRYPT_MODE, pbkdf2(password, salt, iterations), iv, ct)
        } catch (e: Exception) {
            return Status.WRONG_PASSWORD
        }
        return try {
            unzip(ctx, plain, pro)
            Status.OK
        } catch (e: Exception) {
            Status.CORRUPT
        }
    }

    /** Daily channel send. Success and "nothing to send" both finish; a failed post is retried. */
    fun runAuto(ctx: Context, pro: Boolean = BuildConfig.IS_PRO): ListenableWorker.Result {
        if (!pro) return ListenableWorker.Result.success()
        val pass = rememberedPassword(ctx) ?: return ListenableWorker.Result.success()
        return try {
            val bytes = export(ctx, pass, pro)
            val name = filename(pro, System.currentTimeMillis())
            when (BackupArchive.sendConfigured(ctx, name, bytes)) {
                BackupArchive.Result.FAIL -> ListenableWorker.Result.retry()
                else -> ListenableWorker.Result.success()
            }
        } catch (e: Exception) {
            ListenableWorker.Result.retry()
        }
    }

    fun saveToDownloads(ctx: Context, name: String, bytes: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val values = ContentValues()
            values.put(MediaStore.Downloads.DISPLAY_NAME, name)
            values.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ViraPay")
            values.put(MediaStore.Downloads.IS_PENDING, 1)
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun zip(ctx: Context, pro: Boolean): ByteArray {
        checkpoint(ctx)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            put(zip, "manifest.json", JSONObject()
                .put("edition", if (pro) "pro" else "regular")
                .put("versionCode", BuildConfig.VERSION_CODE)
                .put("versionName", BuildConfig.VERSION_NAME)
                .toString().toByteArray(Charsets.UTF_8))
            for (name in prefNames) {
                put(zip, "prefs/$name.json", encodePrefs(ctx.getSharedPreferences(name, Context.MODE_PRIVATE), dropped[name].orEmpty()))
            }
            val db = ctx.getDatabasePath("virapay-chat-phone.db")
            if (db.exists()) put(zip, "db/virapay-chat-phone.db", db.readBytes())
            addTree(zip, File(ctx.filesDir, "chat-parts"), "chat-parts")
            addTree(zip, File(ctx.filesDir, "support-downloads"), "support-downloads")
        }
        return bos.toByteArray()
    }

    private fun unzip(ctx: Context, plain: ByteArray, pro: Boolean) {
        val entries = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(plain)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (name.contains("..") || name.startsWith("/") || name.contains('\\')) throw IllegalArgumentException("path")
                entries[name] = zip.readBytes()
            }
        }
        val manifest = JSONObject(String(entries["manifest.json"] ?: throw IllegalArgumentException("manifest"), Charsets.UTF_8))
        val edition = manifest.optString("edition")
        if ((edition == "pro") != pro) throw IllegalArgumentException("edition")
        if (manifest.optInt("versionCode") > BuildConfig.VERSION_CODE) throw IllegalArgumentException("version")
        for (name in prefNames) {
            val raw = entries["prefs/$name.json"] ?: continue
            writePrefs(ctx.getSharedPreferences(name, Context.MODE_PRIVATE), JSONObject(String(raw, Charsets.UTF_8)), dropped[name].orEmpty())
        }
        val dbBytes = entries["db/virapay-chat-phone.db"]
        val dbFile = ctx.getDatabasePath("virapay-chat-phone.db")
        ctx.deleteDatabase("virapay-chat-phone.db")
        if (dbBytes != null) {
            dbFile.parentFile?.mkdirs()
            dbFile.writeBytes(dbBytes)
        }
        File(ctx.filesDir, "chat-parts").deleteRecursively()
        File(ctx.filesDir, "support-downloads").deleteRecursively()
        for ((name, bytes) in entries) {
            if (!name.startsWith("chat-parts/") && !name.startsWith("support-downloads/")) continue
            val dest = File(ctx.filesDir, name)
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
        }
    }

    private fun checkpoint(ctx: Context) {
        try {
            val db = ChatDb(ctx)
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).close()
            db.close()
        } catch (_: Exception) {
        }
    }

    private fun addTree(zip: ZipOutputStream, root: File, prefix: String) {
        if (!root.exists()) return
        val files = root.walkTopDown().filter { it.isFile }
        for (file in files) {
            val rel = prefix + "/" + file.relativeTo(root).invariantSeparatorsPath
            put(zip, rel, file.readBytes())
        }
    }

    private fun put(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun encodePrefs(prefs: SharedPreferences, skip: Set<String>): ByteArray {
        val root = JSONObject()
        for ((key, value) in prefs.all) {
            if (key in skip || value == null) continue
            val cell = JSONObject()
            when (value) {
                is String -> cell.put("t", "s").put("v", value)
                is Int -> cell.put("t", "i").put("v", value)
                is Long -> cell.put("t", "l").put("v", value)
                is Float -> cell.put("t", "f").put("v", value.toDouble())
                is Boolean -> cell.put("t", "b").put("v", value)
                is Set<*> -> {
                    val arr = JSONArray()
                    value.forEach { arr.put(it?.toString() ?: "") }
                    cell.put("t", "set").put("v", arr)
                }
                else -> continue
            }
            root.put(key, cell)
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun writePrefs(prefs: SharedPreferences, root: JSONObject, skip: Set<String>) {
        val edit = prefs.edit().clear()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in skip) continue
            val cell = root.optJSONObject(key) ?: continue
            when (cell.optString("t")) {
                "s" -> edit.putString(key, cell.optString("v"))
                "i" -> edit.putInt(key, cell.optInt("v"))
                "l" -> edit.putLong(key, cell.optLong("v"))
                "f" -> edit.putFloat(key, cell.optDouble("v").toFloat())
                "b" -> edit.putBoolean(key, cell.optBoolean("v"))
                "set" -> {
                    val arr = cell.optJSONArray("v") ?: JSONArray()
                    val set = HashSet<String>()
                    for (i in 0 until arr.length()) set.add(arr.optString(i))
                    edit.putStringSet(key, set)
                }
            }
        }
        edit.commit()
    }

    private fun aes(mode: Int, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(input)
    }

    private fun pbkdf2(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val block = 1
        val u = mac.doFinal(salt + byteArrayOf(0, 0, 0, block.toByte()))
        val out = u.copyOf()
        var prev = u
        for (i in 1 until iterations) {
            prev = mac.doFinal(prev)
            for (b in out.indices) out[b] = (out[b].toInt() xor prev[b].toInt()).toByte()
        }
        return out
    }

    private fun intBytes(n: Int) = byteArrayOf(
        (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()
    )

    private fun intAt(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xff) shl 24) or
            ((bytes[at + 1].toInt() and 0xff) shl 16) or
            ((bytes[at + 2].toInt() and 0xff) shl 8) or
            (bytes[at + 3].toInt() and 0xff)
}
