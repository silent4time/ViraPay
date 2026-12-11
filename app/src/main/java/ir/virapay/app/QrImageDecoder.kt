package ir.virapay.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

/**
 * Reads a QR code from a picture (gallery photo or screenshot).
 *
 * [decodePixels] is pure ZXing and unit-tested on a PC. [decodeUri] only adds the safe loading of the picture
 * (bounds first, then a sampled bitmap so a big camera photo cannot run the phone out of memory).
 * The decoded text and the picture are never logged.
 */
object QrImageDecoder {
    /** Longest side the first attempt is scaled down to. */
    const val MAX_SIDE = 1600

    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "UTF-8"
    )

    /**
     * Tries the normal and the inverted picture (dark-mode screenshots), each with the Hybrid binarizer
     * first and the Global-histogram one as a fallback. Returns the QR text or null.
     */
    fun decodePixels(width: Int, height: Int, pixels: IntArray): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val normal: LuminanceSource = RGBLuminanceSource(width, height, pixels)
        val sources = listOf(normal, normal.invert())
        for (source in sources) {
            for (round in 0..1) {
                val bitmap = BinaryBitmap(if (round == 0) HybridBinarizer(source) else GlobalHistogramBinarizer(source))
                val reader = MultiFormatReader()
                try {
                    val text = reader.decode(bitmap, hints).text
                    if (!text.isNullOrEmpty()) return text
                } catch (e: Exception) {
                    // NotFound / Checksum / Format: try the next variant.
                } finally {
                    reader.reset()
                }
            }
        }
        return null
    }

    /** inSampleSize (a power of two) so the longest side is at most [maxSide]. */
    fun sampleSizeFor(width: Int, height: Int, maxSide: Int = MAX_SIDE): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest > maxSide) {
            sample *= 2
            longest = (longest + 1) / 2
        }
        return sample
    }

    /** Loads the picture behind [uri] and returns the QR text, or null when there is none or it cannot be read. */
    fun decodeUri(context: Context, uri: Uri): String? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (e: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val first = sampleSizeFor(bounds.outWidth, bounds.outHeight)
        // A small QR in a large photo may need more detail: if the first pass finds nothing, try one step sharper.
        val samples = if (first > 1) listOf(first, first / 2) else listOf(1)
        for (sample in samples) {
            val text = decodeSampled(context, uri, sample)
            if (text != null) return text
        }
        return null
    }

    private fun decodeSampled(context: Context, uri: Uri, sample: Int): String? {
        var bitmap: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            val b = bitmap ?: return null
            val pixels = IntArray(b.width * b.height)
            b.getPixels(pixels, 0, b.width, 0, 0, b.width, b.height)
            decodePixels(b.width, b.height, pixels)
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        } finally {
            bitmap?.recycle()
        }
    }
}
