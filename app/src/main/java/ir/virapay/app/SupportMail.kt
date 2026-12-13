package ir.virapay.app

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * Ordinary → Pro messages, with no ViraPay server.
 * Both editions share one topic token. The text is sealed to the Pro key,
 * so the carrier cannot read it. A reply is sealed back to that phone only.
 */
object SupportMail {

    data class Item(
        val id: String,
        val device: String,
        val pub: String,
        val text: String,
        var reply: String,
    )

    private const val PREFS = "virapay_support"
    private val random = SecureRandom()

    fun ready(): Boolean {
        if (BuildConfig.SUPPORT_TOPIC.isBlank() || BuildConfig.SUPPORT_PUBLIC_KEY.isBlank()) return false
        return !BuildConfig.IS_PRO || BuildConfig.SUPPORT_PRIVATE_KEY.isNotBlank()
    }

    fun send(ctx: Context, text: String, limit: Int = 800): Boolean {
        if (!ready()) return false
        val clean = text.trim().take(limit)
        if (clean.isEmpty()) return false
        val (pub, _) = deviceKeys(ctx)
        val dev = deviceId(ctx)
        val box = seal(BuildConfig.SUPPORT_PUBLIC_KEY, clean) ?: return false
        val body = JSONObject()
            .put("k", "p")
            .put("dev", dev)
            .put("pub", pub)
            .put("iv", box.iv)
            .put("ct", box.ct)
            .put("wk", box.wk)
        return post(body) != null
    }

    fun reply(ctx: Context, id: String, device: String, theirPub: String, text: String): Boolean {
        if (!ready() || !BuildConfig.IS_PRO) return false
        val clean = text.trim().take(800)
        if (clean.isEmpty() || theirPub.isBlank()) return false
        val box = seal(theirPub, clean) ?: return false
        val body = JSONObject()
            .put("k", "d")
            .put("dev", device)
            .put("iv", box.iv)
            .put("ct", box.ct)
            .put("wk", box.wk)
        if (post(body) == null) return false
        save(ctx, load(ctx).map { if (it.id == id) it.copy(reply = clean) else it })
        return true
    }

    fun broadcast(text: String): Boolean {
        if (!ready()) return false
        val clean = text.trim().take(800)
        if (clean.isEmpty()) return false
        val box = sealAes(topicKey(), clean) ?: return false
        val body = JSONObject()
            .put("k", "b")
            .put("iv", box.iv)
            .put("ct", box.ct)
        return post(body) != null
    }

    /** Messages buyers sent, after a refresh. Pro only. */
    fun inbox(ctx: Context): List<Item>? {
        if (!ready() || !BuildConfig.IS_PRO) return null
        val priv = BuildConfig.SUPPORT_PRIVATE_KEY
        val current = load(ctx).toMutableList()
        val seen = current.map { it.id }.toMutableSet()
        for (row in pull()) {
            val id = row.optString("id")
            if (id.isBlank() || id in seen) continue
            val msg = row.optJSONObject("body") ?: continue
            if (msg.optString("k") != "p") continue
            val text = open(priv, msg.optString("wk"), msg.optString("iv"), msg.optString("ct")) ?: continue
            seen.add(id)
            current.add(0, Item(id, msg.optString("dev"), msg.optString("pub"), text, ""))
        }
        save(ctx, current.take(40))
        return load(ctx)
    }

    /** New messages since the last look. The first look only remembers what is already there. */
    fun arrivals(ctx: Context): List<Pair<String, String>> {
        if (!ready()) return emptyList()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = HashSet(prefs.getStringSet("seen", emptySet()) ?: emptySet())
        val found = ArrayList<Pair<String, String>>()
        if (BuildConfig.IS_PRO) {
            val box = inbox(ctx) ?: return emptyList()
            for (item in box) {
                if (item.id.isBlank()) continue
                found.add(item.id to item.text)
            }
        } else {
            val dev = deviceId(ctx)
            val (_, priv) = deviceKeys(ctx)
            for (row in pull()) {
                val id = row.optString("id")
                val msg = row.optJSONObject("body") ?: continue
                val text = when (msg.optString("k")) {
                    "d" -> if (msg.optString("dev") == dev) {
                        open(priv, msg.optString("wk"), msg.optString("iv"), msg.optString("ct"))
                    } else null
                    "b" -> openAes(topicKey(), msg.optString("iv"), msg.optString("ct"))
                    else -> null
                }
                if (id.isNotBlank() && !text.isNullOrBlank()) found.add(id to text)
            }
        }
        if (!prefs.getBoolean("primed", false)) {
            prefs.edit().putStringSet("seen", found.map { it.first }.toHashSet()).putBoolean("primed", true).apply()
            return emptyList()
        }
        val fresh = found.filter { it.first !in seen }
        if (fresh.isNotEmpty()) {
            seen.addAll(fresh.map { it.first })
            prefs.edit().putStringSet("seen", HashSet(seen)).apply()
        }
        return fresh
    }

    /** Replies and broadcasts for this phone. */
    fun mine(ctx: Context): List<String>? {
        if (!ready()) return null
        val dev = deviceId(ctx)
        val (_, priv) = deviceKeys(ctx)
        val out = ArrayList<String>()
        for (row in pull()) {
            val msg = row.optJSONObject("body") ?: continue
            val text = when (msg.optString("k")) {
                "d" -> if (msg.optString("dev") == dev) {
                    open(priv, msg.optString("wk"), msg.optString("iv"), msg.optString("ct"))
                } else null
                "b" -> openAes(topicKey(), msg.optString("iv"), msg.optString("ct"))
                else -> null
            }
            if (!text.isNullOrBlank()) out.add(text)
        }
        return out
    }

    internal data class Box(val iv: String, val ct: String, val wk: String)

    internal fun seal(pubB64: String, plain: String): Box? {
        return try {
            val aes = ByteArray(32).also { random.nextBytes(it) }
            val sealed = sealAes(aes, plain) ?: return null
            val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            rsa.init(
                Cipher.ENCRYPT_MODE,
                publicKey(pubB64),
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
            Box(sealed.iv, sealed.ct, b64(rsa.doFinal(aes)))
        } catch (e: Exception) {
            null
        }
    }

    internal fun open(privB64: String, wk: String, iv: String, ct: String): String? {
        return try {
            val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            rsa.init(
                Cipher.DECRYPT_MODE,
                privateKey(privB64),
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
            val aes = rsa.doFinal(b64d(wk))
            openAes(aes, iv, ct)
        } catch (e: Exception) {
            null
        }
    }

    internal fun sealAes(key: ByteArray, plain: String): Box? {
        return try {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey(key), GCMParameterSpec(128, iv))
            Box(b64(iv), b64(cipher.doFinal(plain.toByteArray(Charsets.UTF_8))), "")
        } catch (e: Exception) {
            null
        }
    }

    internal fun openAes(key: ByteArray, iv: String, ct: String): String? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey(key), GCMParameterSpec(128, b64d(iv)))
            String(cipher.doFinal(b64d(ct)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun aesKey(raw: ByteArray): Key = object : javax.crypto.SecretKey {
        override fun getAlgorithm() = "AES"
        override fun getFormat() = "RAW"
        override fun getEncoded() = raw
    }

    internal fun topicKey(): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(BuildConfig.SUPPORT_TOPIC.toByteArray(Charsets.UTF_8))

    private fun publicKey(b64: String) =
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(b64d(b64)))

    private fun privateKey(b64: String) =
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(b64d(b64)))

    internal fun deviceId(ctx: Context): String = LicenseManager.deviceHash(ctx).take(16)

    internal fun deviceKeys(ctx: Context): Pair<String, String> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pub = p.getString("pub", null)
        val priv = p.getString("priv", null)
        if (!pub.isNullOrBlank() && !priv.isNullOrBlank()) return pub to priv
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, random)
        val pair = gen.generateKeyPair()
        val pubB64 = b64(pair.public.encoded)
        val privB64 = b64(pair.private.encoded)
        p.edit().putString("pub", pubB64).putString("priv", privB64).apply()
        return pubB64 to privB64
    }

    internal fun post(body: JSONObject): String? {
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        if (topic.isEmpty()) return null
        return try {
            val c = URL("https://ntfy.sh/$topic").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Title", "vp")
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) return null
            JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("id").ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }

    private var pulledAt = 0L
    private var pulledRows: List<JSONObject> = emptyList()

    internal fun pull(): List<JSONObject> {
        val now = System.currentTimeMillis()
        if (now - pulledAt < 5000) return pulledRows
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        if (topic.isEmpty()) return emptyList()
        return try {
            val c = URL("https://ntfy.sh/$topic/json?poll=1").openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Since", "all")
            if (c.responseCode !in 200..299) return emptyList()
            val out = ArrayList<JSONObject>()
            c.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    val row = JSONObject(line)
                    if (row.optString("event") != "message" || row.optString("title") != "vp") return@forEach
                    val body = runCatching { JSONObject(row.optString("message")) }.getOrNull() ?: return@forEach
                    out.add(JSONObject().put("id", row.optString("id")).put("body", body))
                }
            }
            pulledRows = out
            pulledAt = System.currentTimeMillis()
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Stays on the live stream until the connection drops.
     * [since] is the last message id, or empty to start from now.
     * Returns the newest id seen.
     */
    fun stream(since: String, onMessage: (id: String, body: JSONObject) -> Unit): String {
        val topic = BuildConfig.SUPPORT_TOPIC.trim()
        if (topic.isEmpty()) return since
        val c = URL("https://ntfy.sh/$topic/json").openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 80000
        c.setRequestProperty("Since", if (since.isBlank()) "latest" else since)
        val code = c.responseCode
        if (code == 400) return ""
        if (code !in 200..299) return since
        var last = since
        c.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.isBlank()) return@forEach
                val row = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                if (row.optString("event") != "message" || row.optString("title") != "vp") return@forEach
                val id = row.optString("id")
                val body = runCatching { JSONObject(row.optString("message")) }.getOrNull() ?: return@forEach
                if (id.isNotBlank()) last = id
                onMessage(id, body)
            }
        }
        return last
    }

    /** Text of a message this phone should be told about, or null. */
    fun textFor(ctx: Context, body: JSONObject): String? {
        if (!ready()) return null
        return when (body.optString("k")) {
            "p" -> if (!BuildConfig.IS_PRO) null else open(
                BuildConfig.SUPPORT_PRIVATE_KEY, body.optString("wk"), body.optString("iv"), body.optString("ct")
            )
            "d" -> {
                if (BuildConfig.IS_PRO || body.optString("dev") != deviceId(ctx)) null
                else {
                    val (_, priv) = deviceKeys(ctx)
                    open(priv, body.optString("wk"), body.optString("iv"), body.optString("ct"))
                }
            }
            "b" -> if (BuildConfig.IS_PRO) null else openAes(topicKey(), body.optString("iv"), body.optString("ct"))
            else -> null
        }
    }

    private fun load(ctx: Context): List<Item> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("inbox", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Item(o.optString("id"), o.optString("dev"), o.optString("pub"), o.optString("text"), o.optString("reply")))
        }
        return out
    }

    private fun save(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        for (item in items.take(40)) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("dev", item.device)
                    .put("pub", item.pub)
                    .put("text", item.text)
                    .put("reply", item.reply),
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("inbox", arr.toString()).apply()
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun b64d(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
