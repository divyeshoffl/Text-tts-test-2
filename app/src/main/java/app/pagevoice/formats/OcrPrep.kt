package app.pagevoice.formats

import kotlin.math.max
import kotlin.math.min

/** An 8-bit grayscale image, one byte per pixel, row by row. */
class GrayImage(val width: Int, val height: Int, val pixels: ByteArray)

/**
 * Prepares a page image for text recognition. Two steps make a big difference on phone photos:
 *  1. evening out the lighting (shadows, gradients, yellowed paper), and
 *  2. enlarging small images, since Tesseract reads best when letters are ~20-30 px tall.
 */
object OcrPrep {
    private const val MIN_LONG_SIDE = 1800

    /** Returns the prepared image and how much it was enlarged (to correct the DPI hint). */
    fun prepare(img: GrayImage): Pair<GrayImage, Float> {
        var g = normalize(img)
        val longest = max(g.width, g.height)
        var scale = 1f
        if (longest < MIN_LONG_SIDE) {
            scale = min(2f, 2200f / longest)
            g = resize(g, scale)
        }
        return g to scale
    }

    /** Divides each pixel by the local paper brightness, then stretches the contrast. */
    fun normalize(img: GrayImage): GrayImage {
        val w = img.width
        val h = img.height
        val px = img.pixels
        val cell = max(16, max(w, h) / 40)
        val cw = (w + cell - 1) / cell
        val ch = (h + cell - 1) / cell

        // Paper brightness per cell: the 90th percentile, so dark text doesn't pull it down.
        var bg = FloatArray(cw * ch)
        val hist = IntArray(256)
        for (cy in 0 until ch) for (cx in 0 until cw) {
            hist.fill(0)
            val x0 = cx * cell
            val y0 = cy * cell
            val x1 = min(w, x0 + cell)
            val y1 = min(h, y0 + cell)
            for (y in y0 until y1) {
                val row = y * w
                for (x in x0 until x1) hist[px[row + x].toInt() and 0xFF]++
            }
            val target = ((x1 - x0) * (y1 - y0) * 0.1).toInt()
            var acc = 0
            var v = 255
            while (v > 0) {
                acc += hist[v]
                if (acc > target) break
                v--
            }
            bg[cy * cw + cx] = max(48, v).toFloat()
        }
        // Smooth the brightness map so cell edges don't show.
        repeat(2) {
            val s = FloatArray(bg.size)
            for (cy in 0 until ch) for (cx in 0 until cw) {
                var sum = 0f
                var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val yy = cy + dy
                    val xx = cx + dx
                    if (yy in 0 until ch && xx in 0 until cw) { sum += bg[yy * cw + xx]; n++ }
                }
                s[cy * cw + cx] = sum / n
            }
            bg = s
        }

        val out = ByteArray(w * h)
        val lo = 25f
        val hi = 242f
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (ch - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(ch - 1, y0 + 1)
            val ty = fy - y0
            val row = y * w
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (cw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(cw - 1, x0 + 1)
                val tx = fx - x0
                val top = bg[y0 * cw + x0] * (1 - tx) + bg[y0 * cw + x1] * tx
                val bottom = bg[y1 * cw + x0] * (1 - tx) + bg[y1 * cw + x1] * tx
                val b = top * (1 - ty) + bottom * ty
                val v = (px[row + x].toInt() and 0xFF) * 255f / b
                out[row + x] = ((v - lo) * 255f / (hi - lo)).coerceIn(0f, 255f).toInt().toByte()
            }
        }
        return GrayImage(w, h, out)
    }

    /** Bilinear resize. */
    fun resize(img: GrayImage, scale: Float): GrayImage {
        val w = max(1, (img.width * scale).toInt())
        val h = max(1, (img.height * scale).toInt())
        val src = img.pixels
        val sw = img.width
        val sh = img.height
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / scale - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(sh - 1, y0 + 1)
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / scale - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(sw - 1, x0 + 1)
                val tx = fx - x0
                val a = (src[y0 * sw + x0].toInt() and 0xFF) * (1 - tx) + (src[y0 * sw + x1].toInt() and 0xFF) * tx
                val b = (src[y1 * sw + x0].toInt() and 0xFF) * (1 - tx) + (src[y1 * sw + x1].toInt() and 0xFF) * tx
                out[y * w + x] = (a * (1 - ty) + b * ty).toInt().toByte()
            }
        }
        return GrayImage(w, h, out)
    }
}
