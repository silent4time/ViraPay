package ir.virapay.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import android.widget.EditText
import java.io.File
import kotlin.concurrent.thread

/** One conversation: this phone with ViraPay, one user on Pro, or the broadcast log. */
class ChatActivity : BaseActivity() {

    private lateinit var mode: String
    private var peer: String = ""
    private var peerLabel: String = ""
    private var pending: File? = null
    private var pendingName: String = ""
    private var pendingMime: String = "application/octet-stream"
    private var busy = false
    private val ui = Handler(Looper.getMainLooper())
    private val fetching = HashMap<String, Int>()
    private val thumbs = HashMap<String, android.graphics.Bitmap>()
    private var drawnCount = -1
    private var watching = false
    private val watch: Runnable = object : Runnable {
        override fun run() {
            val lines = SupportChat.peek(this@ChatActivity, mode, peer)
            draw(lines)
            val pending = lines.any { it.outgoing && it.filename.isNotBlank() && it.sentCount < it.partCount }
            if (pending) ui.postDelayed(this, 400) else watching = false
        }
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        thread {
            val staged = stage(uri)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (staged == null) {
                    toast(R.string.support_file_big)
                    return@runOnUiThread
                }
                pending?.delete()
                pending = staged
                pendingName = fileName(uri)
                pendingMime = contentResolver.getType(uri) ?: "application/octet-stream"
                val label = findViewById<TextView>(R.id.tvPendingFile)
                label.text = pendingName
                label.visibility = View.VISIBLE
                label.setOnClickListener {
                    if (busy) return@setOnClickListener
                    pending?.delete()
                    pending = null
                    label.visibility = View.GONE
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_MINE
        if (!BuildConfig.IS_PRO && mode != MODE_MINE) mode = MODE_MINE
        if ((mode == MODE_PEER || mode == MODE_BROADCAST) && !BuildConfig.IS_PRO) {
            finish()
            return
        }
        peer = intent.getStringExtra(EXTRA_DEVICE).orEmpty()
        peerLabel = intent.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { peer.take(8) }
        if (mode == MODE_PEER && !peer.matches(Regex("[0-9a-f]{64}"))) {
            finish()
            return
        }
        setContentView(R.layout.activity_chat)
        setupTopBar(
            when (mode) {
                MODE_BROADCAST -> R.string.support_broadcasts
                MODE_PEER -> R.string.support_inbox
                else -> if (BuildConfig.IS_PRO) R.string.support_inbox else R.string.support_ticket
            }
        )
        if (mode == MODE_PEER) {
            findViewById<TextView>(R.id.tvTitle).text =
                getString(R.string.support_peer_title, LicenseFormat.ltr(peerLabel))
        }
        findViewById<View>(R.id.btnChatExtra).visibility = View.GONE
        findViewById<View>(R.id.btnCopyDevice).setOnClickListener {
            if (peer.length == 64) copy(peer)
        }
        showUserCode()
        findViewById<View>(R.id.btnAttach).setOnClickListener {
            if (!busy) pickFile.launch("*/*")
        }
        val sendBtn = findViewById<View>(R.id.btnSendChat)
        sendBtn.bringToFront()
        sendBtn.setOnClickListener { send() }
        load(mark = true)
    }

    override fun onResume() {
        super.onResume()
        ui.post(live)
    }

    override fun onPause() {
        ui.removeCallbacks(live)
        super.onPause()
    }

    private val live: Runnable = object : Runnable {
        override fun run() {
            if (isFinishing) return
            draw(SupportChat.peek(this@ChatActivity, mode, peer))
            ui.postDelayed(this, 800)
        }
    }

    override fun onDestroy() {
        pending?.delete()
        super.onDestroy()
    }

    private fun load(mark: Boolean) {
        draw(SupportChat.peek(this, mode, peer))
        thread {
            val lines = SupportChat.thread(this, mode, peer)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                draw(lines)
            }
            if (mark && lines != null) {
                val ids = when (mode) {
                    MODE_MINE -> lines.filter { it.kind != "user" && it.unread }.map { it.id }
                    MODE_PEER -> lines.filter { it.kind == "user" && it.unread }.map { it.id }
                    else -> emptyList()
                }
                if (ids.isNotEmpty()) {
                    SupportChat.markRead(this, mode, ids)
                    SupportChat.refreshUnread(this)
                }
            }
        }
    }

    private fun draw(lines: List<SupportChatJson.Line>?) {
        val relay = findViewById<TextView>(R.id.tvRelay)
        relay.visibility = if (SupportChat.relayDown(this)) View.VISIBLE else View.GONE
        showUserCode()
        val box = findViewById<LinearLayout>(R.id.boxChat)
        box.removeAllViews()
        if (lines == null) {
            box.addView(note(getString(R.string.support_not_ready), true))
            return
        }
        if (lines.isEmpty()) {
            if (!BuildConfig.IS_PRO && !welcomeGone()) box.addView(welcome())
            return
        }
        markWelcomeGone()
        for (line in lines) box.addView(bubble(line))
        Fonts.apply(box)
        if (lines.size != drawnCount) {
            drawnCount = lines.size
            findViewById<ScrollView>(R.id.scrollChat).post {
                val edge = if (mode == MODE_BROADCAST) View.FOCUS_UP else View.FOCUS_DOWN
                findViewById<ScrollView>(R.id.scrollChat).fullScroll(edge)
            }
        }
    }

    private fun watchProgress() {
        if (watching) return
        watching = true
        ui.post(watch)
    }

    private fun welcome(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(ImageView(this@ChatActivity).apply {
                setImageResource(if (BuildConfig.IS_PRO) R.drawable.virapay_logo_pro else R.drawable.virapay_logo)
                layoutParams = LinearLayout.LayoutParams(dp(120), dp(120))
            })
            addView(TextView(this@ChatActivity).apply {
                text = getString(R.string.support_welcome)
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.vp_text))
                textDirection = View.TEXT_DIRECTION_RTL
                setPadding(dp(24), dp(16), dp(24), 0)
            })
        }
    }

    private fun showUserCode() {
        val subtitle = findViewById<TextView>(R.id.tvSubtitle)
        val copyBtn = findViewById<View>(R.id.btnCopyDevice)
        if (mode == MODE_PEER) {
            subtitle.visibility = View.GONE
            val code = if (peer.length == 64) SupportChat.userCode(this, peer) else ""
            if (code.isNotBlank()) {
                findViewById<TextView>(R.id.tvTitle).text =
                    getString(R.string.support_peer_title, LicenseFormat.ltr(code))
            }
            val ready = peer.length == 64
            copyBtn.visibility = if (ready) View.VISIBLE else View.GONE
            copyBtn.isEnabled = ready
            return
        }
        copyBtn.visibility = View.GONE
        val self = if (mode == MODE_MINE) LicenseManager.deviceHash(this) else ""
        val code = if (self.isBlank()) "" else SupportChat.userCode(this, self)
        if (code.isBlank()) {
            subtitle.visibility = View.GONE
        } else {
            subtitle.visibility = View.VISIBLE
            subtitle.text = getString(R.string.user_code_yours, code)
        }
    }

    private fun welcomeKey(): String = "welcome_" + mode + "_" + peer

    private fun welcomeGone(): Boolean =
        getSharedPreferences("virapay_chat", Context.MODE_PRIVATE).getBoolean(welcomeKey(), false)

    private fun markWelcomeGone() {
        getSharedPreferences("virapay_chat", Context.MODE_PRIVATE).edit().putBoolean(welcomeKey(), true).apply()
    }

    private fun send() {
        if (busy) return
        val field = findViewById<EditText>(R.id.etChat)
        val text = field.text?.toString().orEmpty().trim()
        val file = pending
        if (text.isEmpty() && file == null) {
            toast(R.string.message_empty)
            return
        }
        busy = true
        findViewById<View>(R.id.btnSendChat).isEnabled = false
        val name = pendingName
        val mime = pendingMime
        thread {
            val err = try {
                if (file == null) {
                    SupportChat.send(this, mode, peer, text, null, null, null, 0L)
                } else {
                    file.inputStream().use { input ->
                        SupportChat.send(this, mode, peer, text, name, mime, input, file.length())
                    }
                }
            } catch (e: Exception) {
                "network"
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                busy = false
                findViewById<View>(R.id.btnSendChat).isEnabled = true
                if (err.isEmpty()) {
                    field.setText("")
                    pending?.delete()
                    pending = null
                    findViewById<View>(R.id.tvPendingFile).visibility = View.GONE
                    toast(if (mode == MODE_BROADCAST) R.string.support_broadcast_ok else R.string.support_sent_plain)
                    load(mark = false)
                    watchProgress()
                } else {
                    toast(when (err) {
                        "limited" -> R.string.support_limit
                        "file_too_big" -> R.string.support_file_big
                        "not_ready" -> R.string.support_not_ready
                        "empty" -> R.string.message_empty
                        else -> R.string.support_fail
                    })
                }
            }
        }
    }

    private fun fileChip(line: SupportChatJson.Line, mine: Boolean): View {
        val localFile = SupportChat.download(this, line.id, line.filename, false, "")
        val local = localFile != null
        val uploading = line.outgoing && line.filename.isNotBlank() && line.sentCount < line.partCount
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (localFile != null && isImage(line)) {
            val bmp = thumbs[line.id] ?: decodeThumb(localFile)?.also { thumbs[line.id] = it }
            if (bmp != null) {
                wrap.addView(ImageView(this).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                    layoutParams = LinearLayout.LayoutParams(dp(180), ViewGroup.LayoutParams.WRAP_CONTENT)
                })
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val mark = FileMark(this)
        when {
            uploading -> {
                mark.mode = FileMark.UPLOAD
                mark.percent = if (line.partCount == 0) 0 else line.sentCount * 100 / line.partCount
                mark.light = mine
                mark.setOnClickListener {
                    SupportChat.cancel(this, line.id)
                    draw(SupportChat.peek(this, mode, peer))
                }
            }
            fetching.containsKey(line.id) -> {
                mark.mode = FileMark.DOWN
                mark.percent = fetching[line.id] ?: 0
                mark.light = mine
            }
            !local -> {
                mark.mode = FileMark.ARROW
                mark.light = mine
                mark.setOnClickListener { beginDownload(line) }
            }
            else -> {
                mark.mode = FileMark.FILE
                mark.light = mine
                mark.setOnClickListener { download(line) }
            }
        }
        row.addView(mark)
        row.addView(TextView(this).apply {
            text = fileLabel(line)
            textSize = 13f
            setTextColor(if (mine) Color.WHITE else getColor(R.color.vp_primary))
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(dp(6), 0, 0, 0)
        })
        wrap.addView(row)
        return wrap
    }

    private fun fileLabel(line: SupportChatJson.Line): String {
        val name = line.filename.ifBlank { getString(R.string.support_attachment) }
        if (line.size <= 0L) return name
        val text = if (line.size < 1024 * 1024) {
            "${line.size / 1024} KB"
        } else {
            String.format("%.1f MB", line.size / (1024.0 * 1024.0))
        }
        return name + " · " + Jalali.persianDigits(text)
    }

    private fun isImage(line: SupportChatJson.Line): Boolean {
        if (line.mime.startsWith("image/")) return true
        val name = line.filename.lowercase()
        return name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp")
    }

    private fun decodeThumb(file: File): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 540) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun beginDownload(line: SupportChatJson.Line) {
        if (fetching.containsKey(line.id)) return
        fetching[line.id] = 8
        draw(SupportChat.peek(this, mode, peer))
        thread {
            val file = SupportChat.fetch(this, line.id) { pct ->
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    fetching[line.id] = pct
                    draw(SupportChat.peek(this, mode, peer))
                }
            }
            val ready = file
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                fetching.remove(line.id)
                draw(SupportChat.peek(this, mode, peer))
                if (ready != null) openFile(ready, pendingMimeOf(line.filename))
                else toast(R.string.support_download_fail)
            }
        }
    }

    private fun bubble(line: SupportChatJson.Line): View {
        val mine = when (mode) {
            MODE_BROADCAST -> true
            MODE_PEER -> line.kind == "reply"
            else -> line.kind == "user"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.gravity = if (mine) Gravity.START else Gravity.END
            lp.bottomMargin = dp(8)
            if (mine) lp.marginEnd = dp(48) else lp.marginStart = dp(48)
            layoutParams = lp
            val pad = dp(12)
            setPadding(pad, dp(8), pad, dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(getColor(if (mine) R.color.vp_primary else R.color.vp_card))
            }
        }
        if (line.kind == "broadcast" && mode == MODE_MINE) {
            box.addView(small(getString(R.string.support_broadcasts), mine))
        }
        if (!mine && line.unread) box.addView(small(getString(R.string.support_new), mine))
        if (line.text.isNotBlank()) box.addView(body(line.text, mine))
        if (line.filename.isNotBlank()) box.addView(fileChip(line, mine))
        val whenAt = if (line.at > 0) Jalali.format(line.at * 1000L) else ""
        val failed = line.outgoing && line.tried > 0L && line.sentCount < line.partCount
        val ticks = when {
            !line.outgoing -> ""
            line.acked -> " ✓✓"
            line.sentCount >= line.partCount -> " ✓"
            failed -> ""
            else -> " ⏱"
        }
        if (whenAt.isNotBlank() || ticks.isNotBlank()) box.addView(small(whenAt + ticks, mine))
        if (failed) {
            box.addView(link(getString(R.string.support_send_failed), mine) {
                SupportChat.retry(this, line.id)
                watchProgress()
            }.apply { setTextColor(getColor(R.color.vp_error)) })
        }
        val license = licenseIn(line.text)
        if (license != null) {
            box.addView(link(getString(R.string.copy_license), mine) { copy(license) })
        }
        return box
    }

    private fun body(text: String, mine: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(if (mine) Color.WHITE else getColor(R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_RTL
            setTextIsSelectable(true)
        }
    }

    private fun small(text: String, mine: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(if (mine) Color.WHITE else getColor(R.color.vp_text_secondary))
            textDirection = View.TEXT_DIRECTION_RTL
            alpha = if (mine) 0.85f else 1f
        }
    }

    private fun note(text: String, muted: Boolean): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(if (muted) R.color.vp_text_secondary else R.color.vp_text))
            textDirection = View.TEXT_DIRECTION_RTL
            setPadding(0, dp(12), 0, dp(12))
        }
    }

    private fun link(label: String, mine: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(if (mine) Color.WHITE else getColor(R.color.vp_gold))
            setPadding(0, dp(6), 0, 0)
            setOnClickListener { onClick() }
        }
    }

    private fun download(line: SupportChatJson.Line) {
        if (busy) return
        toast(R.string.support_downloading)
        thread {
            val file = SupportChat.download(
                this, line.id, line.filename,
                asAdmin = mode != MODE_MINE,
                deviceId = LicenseManager.deviceHash(this),
            )
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (file == null) toast(R.string.support_download_fail) else openFile(file, pendingMimeOf(line.filename))
            }
        }
    }

    private fun openFile(file: File, mime: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.updates", file)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            val send = Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(Intent.createChooser(send, file.name))
            } catch (e2: ActivityNotFoundException) {
                toast(R.string.support_saved)
            }
        }
    }

    private fun stage(uri: Uri): File? {
        val known = fileSize(uri)
        val limit = fileLimit()
        if (known > limit) return null
        val out = File.createTempFile("vp-up", ".bin", cacheDir)
        var total = 0L
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > limit) {
                            out.delete()
                            return null
                        }
                        output.write(buf, 0, n)
                    }
                }
            } ?: run {
                out.delete()
                return null
            }
        } catch (e: Exception) {
            out.delete()
            return null
        }
        if (total <= 0L) {
            out.delete()
            return null
        }
        return out
    }

    private fun fileLimit(): Long = if (mode == MODE_BROADCAST) {
        SupportChatJson.BROADCAST_FILE_MAX.toLong()
    } else {
        SupportChatJson.USER_FILE_MAX.toLong()
    }

    private fun fileSize(uri: Uri): Long {
        val cursor = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null) ?: return -1L
        cursor.use {
            if (!it.moveToFirst() || it.isNull(0)) return -1L
            return it.getLong(0)
        }
    }

    private fun fileName(uri: Uri): String {
        val cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val name = it.getString(0)
                if (!name.isNullOrBlank()) return name.take(80)
            }
        }
        return "file"
    }

    private fun pendingMimeOf(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun licenseIn(text: String): String? {
        return text.lineSequence().map { it.trim() }.firstOrNull { line ->
            val parts = line.split('.')
            parts.size == 2 && parts[0].length > 20 && parts[1].length > 20
        }
    }

    private fun copy(value: String) {
        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("virapay", value))
        toast(R.string.copied)
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private class FileMark(context: Context) : View(context) {
        var mode = FILE
        var percent = 0
        var light = false

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val s = (36 * resources.displayMetrics.density).toInt()
            setMeasuredDimension(s, s)
        }

        override fun onDraw(canvas: Canvas) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val stroke = 2.5f * resources.displayMetrics.density
            val oval = RectF(stroke, stroke, width - stroke, height - stroke)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = if (light) Color.argb(90, 255, 255, 255) else Color.argb(70, 20, 33, 61)
            canvas.drawArc(oval, 0f, 360f, false, paint)
            if (mode == UPLOAD || mode == DOWN) {
                paint.color = if (light) Color.WHITE else Color.parseColor("#3390EC")
                canvas.drawArc(oval, -90f, percent.coerceIn(0, 100) * 3.6f, false, paint)
            }
            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 14f * resources.displayMetrics.density
            paint.color = if (light) Color.WHITE else Color.parseColor("#3390EC")
            val label = when (mode) {
                UPLOAD -> "×"
                ARROW -> "↓"
                DOWN -> percent.toString()
                else -> "📎"
            }
            canvas.drawText(label, width / 2f, height / 2f + paint.textSize / 3f, paint)
        }

        companion object {
            const val FILE = 0
            const val UPLOAD = 1
            const val ARROW = 2
            const val DOWN = 3
        }
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_LABEL = "label"
        const val MODE_MINE = "mine"
        const val MODE_PEER = "peer"
        const val MODE_BROADCAST = "broadcast"
    }
}
