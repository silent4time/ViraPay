package ir.virapay.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * On-device OCR for a bank-receipt photo. Persian and English digits both matter,
 * so the engine is Tesseract with fas+eng. The raw text goes back to Python;
 * nothing from the image is written to the log (it can contain an account number).
 *
 * Two readings are returned, separated by a line "---": the polarity that fits
 * the photo, then the opposite. Python keeps the amount only when the readings
 * do not disagree. A missing language file or a photo that will not decode
 * comes back as "ENGINE:…" and is not treated as a receipt.
 */
object ReceiptOcr {
    private val lock = ReentrantLock()
    private var api: TessBaseAPI? = null
    private var unavailableReason: String? = null

    fun recognize(context: Context, data: ByteArray?): String {
        if (data == null || data.size < 4000) {
            return "ENGINE:عکس رسید خیلی کوچک یا خراب است و مبلغ خوانده نشد"
        }
        val locked = try {
            lock.tryLock(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            return "ENGINE:خواندن رسید قطع شد"
        }
        if (!locked) {
            return "ENGINE:خواندن رسید هنوز در جریان است"
        }
        try {
            val engine = engine(context) ?: return "ENGINE:" + (unavailableReason ?: "موتور خواندن رسید روی گوشی آماده نیست")
            val decoded = decode(data) ?: return "ENGINE:عکس رسید باز نشد"
            if (decoded.width < 80 || decoded.height < 80) {
                decoded.recycle()
                return "ENGINE:عکس رسید خیلی کوچک یا خراب است و مبلغ خوانده نشد"
            }
            val scaled = scale(decoded, 1600)
            if (scaled !== decoded) decoded.recycle()
            val dark = meanLuma(scaled) < 115
            val first = render(scaled, invert = dark)
            val second = render(scaled, invert = !dark)
            scaled.recycle()
            return try {
                val a = read(engine, first)
                val b = read(engine, second)
                a + "\n---\n" + b
            } finally {
                first.recycle()
                second.recycle()
            }
        } catch (e: Exception) {
            return "ENGINE:خواندن عکس رسید خطا داد"
        } finally {
            lock.unlock()
        }
    }

    private fun engine(context: Context): TessBaseAPI? {
        api?.let { return it }
        unavailableReason?.let { return null }
        val parent = ensureData(context)
        if (parent == null) {
            unavailableReason = "فایل زبان خواندن رسید روی گوشی نیست"
            return null
        }
        val created = TessBaseAPI()
        val ok = try {
            created.init(parent, "fas+eng", TessBaseAPI.OEM_LSTM_ONLY)
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            try {
                created.recycle()
            } catch (_: Exception) {
            }
            unavailableReason = "موتور خواندن رسید روی گوشی آماده نیست"
            return null
        }
        try {
            created.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            created.setVariable("user_defined_dpi", "300")
            created.setVariable("preserve_interword_spaces", "1")
        } catch (_: Exception) {
        }
        api = created
        return created
    }

    private fun ensureData(context: Context): String? {
        val dir = File(context.filesDir, "tessdata")
        if (!dir.exists() && !dir.mkdirs()) return null
        for (name in arrayOf("eng.traineddata", "fas.traineddata")) {
            val out = File(dir, name)
            if (out.exists() && out.length() > 100_000) continue
            try {
                context.assets.open("tessdata/$name").use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: Exception) {
                out.delete()
                return null
            }
            if (!out.exists() || out.length() < 100_000) return null
        }
        return context.filesDir.absolutePath
    }

    private fun decode(data: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2200 || bounds.outHeight / sample > 2200) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    private fun scale(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth) return src
        val height = (src.height * (maxWidth.toFloat() / src.width)).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, maxWidth, height, true)
    }

    private fun meanLuma(src: Bitmap): Int {
        val stepX = (src.width / 24).coerceAtLeast(1)
        val stepY = (src.height / 24).coerceAtLeast(1)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < src.height) {
            var x = 0
            while (x < src.width) {
                val pixel = src.getPixel(x, y)
                val r = (pixel shr 16) and 0xff
                val g = (pixel shr 8) and 0xff
                val b = pixel and 0xff
                sum += (r * 3 + g * 6 + b) / 10
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return 255
        return (sum / count).toInt()
    }

    private fun render(src: Bitmap, invert: Boolean): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val matrix = ColorMatrix()
        matrix.setSaturation(0f)
        val contrast = 1.55f
        val shift = (1f - contrast) * 128f
        matrix.postConcat(
            ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, shift,
                    0f, contrast, 0f, 0f, shift,
                    0f, 0f, contrast, 0f, shift,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        if (invert) {
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        paint.colorFilter = ColorMatrixColorFilter(matrix)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun read(engine: TessBaseAPI, bitmap: Bitmap): String {
        return try {
            engine.setImage(bitmap)
            engine.getUTF8Text()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        } finally {
            try {
                engine.clear()
            } catch (_: Exception) {
            }
        }
    }
}
