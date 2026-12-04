package app.pagevoice.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import app.pagevoice.formats.GrayImage
import app.pagevoice.formats.ImportException
import app.pagevoice.formats.OcrPrep
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.Closeable
import java.io.File

/**
 * Offline text recognition with Tesseract (Apache 2.0). The English model (~4 MB) ships in the APK;
 * more languages can be added later as tessdata files (e.g. tam.traineddata for Tamil).
 */
class OcrEngine(private val ctx: Context, private val lang: String = "eng") : Closeable {
    private var api: TessBaseAPI? = null
    private val root = File(ctx.filesDir, "ocr")

    private fun ensureData() {
        val dest = File(root, "tessdata/$lang.traineddata")
        if (dest.exists() && dest.length() > 0) return
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        try {
            ctx.assets.open("tessdata/$lang.traineddata").use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        } catch (e: Exception) {
            tmp.delete()
            throw ImportException("Text recognition data for this language isn't installed.")
        }
        tmp.renameTo(dest)
    }

    private fun start(): TessBaseAPI {
        ensureData()
        val a = TessBaseAPI()
        if (!a.init(root.absolutePath, lang, TessBaseAPI.OEM_LSTM_ONLY)) {
            a.recycle()
            throw ImportException("Text recognition couldn't start on this phone.")
        }
        a.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        api = a
        return a
    }

    /** Reads the text in [bitmap]. [dpi] is how finely the page was scanned or rendered. */
    fun recognize(bitmap: Bitmap, dpi: Int): String {
        val (img, scale) = OcrPrep.prepare(toGray(bitmap))
        val a = api ?: start()
        a.setVariable("user_defined_dpi", (dpi * scale).toInt().coerceIn(70, 600).toString())
        a.setImage(img.pixels, img.width, img.height, 1, img.width)
        return try {
            a.getUTF8Text().orEmpty()
        } finally {
            a.clear()
        }
    }

    override fun close() {
        api?.recycle()
        api = null
    }

    companion object {
        /** Converts row by row, so a big photo never needs a second full-size colour copy. */
        fun toGray(b: Bitmap): GrayImage {
            val w = b.width
            val h = b.height
            val out = ByteArray(w * h)
            val row = IntArray(w)
            for (y in 0 until h) {
                b.getPixels(row, 0, w, 0, y, w, 1)
                val o = y * w
                for (x in 0 until w) {
                    val c = row[x]
                    out[o + x] = ((((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8).toByte()
                }
            }
            return GrayImage(w, h, out)
        }

        /** Decodes a photo at a size that's good for OCR but safe for low-memory phones, upright. */
        fun loadPhoto(file: File, maxSide: Int = 3000): Bitmap {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ImportException("This picture couldn't be opened.")
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565 // half the memory; colour doesn't matter for OCR
            }
            val bmp = BitmapFactory.decodeFile(file.path, opts) ?: throw ImportException("This picture couldn't be opened.")
            val rotation = runCatching {
                when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }.getOrDefault(0f)
            if (rotation == 0f) return bmp
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation) }, true)
            if (rotated !== bmp) bmp.recycle()
            return rotated
        }
    }
}
