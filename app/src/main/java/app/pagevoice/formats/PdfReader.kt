package app.pagevoice.formats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import app.pagevoice.ocr.OcrEngine
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.Closeable
import java.io.File
import java.util.TreeMap

/**
 * PDF via PdfBox-Android (Apache 2.0, offline). Pages with a text layer are read directly;
 * pages without one (scans) are rendered and read with OCR. Mixed documents work page by page.
 */
class PdfReader(private val ctx: Context, private val note: (String) -> Unit) : FormatReader {

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val doc = try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
        } catch (e: InvalidPasswordException) {
            throw ImportException("This PDF is password-protected.")
        } catch (e: Exception) {
            throw ImportException("This PDF is damaged or can't be opened.")
        }
        doc.use {
            val pages = doc.numberOfPages
            if (pages == 0) throw ImportException("This PDF has no pages.")
            val info = doc.documentInformation
            val meta = DocMeta(info?.title?.trim().orEmpty(), info?.author?.trim().orEmpty())
            val marks = bookmarks(doc)

            val stripper = PDFTextStripper()
            stripper.setLineSeparator("\n")
            stripper.setParagraphStart("")
            stripper.setParagraphEnd(PdfText.PARA.toString())
            stripper.setPageStart("")
            stripper.setPageEnd("")

            val paged = PagedText(File.createTempFile("pdf", ".txt", ctx.cacheDir))
            var scanner: PageScanner? = null
            var scanned = 0
            try {
                for (p in 1..pages) {
                    stripper.setStartPage(p)
                    stripper.setEndPage(p)
                    // One broken page shouldn't stop the whole book.
                    var t = (try { stripper.getText(doc) } catch (e: Exception) { "" })
                    if (t.count { !it.isWhitespace() } < MIN_TEXT) {
                        note("Reading scanned page $p of $pages")
                        val s = scanner ?: PageScanner(ctx, file, doc).also { scanner = it }
                        val ocr = s.read(p - 1)
                        if (ocr.isNotBlank()) { t = ocr; scanned++ }
                    }
                    paged.add(t)
                    progress(0.9f * p / pages)
                }
                if (paged.chars < 20) throw ImportException("No readable text was found in this PDF, even with text recognition.")
                note(if (scanned > 0) "Read $scanned scanned pages" else "Organising chapters")
                paged.emit(sink, marks, "Pages", PAGES_PER_PART) { progress(0.9f + 0.1f * it) }
                return meta
            } finally {
                scanner?.close()
                paged.discard()
            }
        }
    }

    /** Renders PDF pages to images for OCR: Android's fast built-in renderer, PdfBox as a fallback. */
    private class PageScanner(ctx: Context, file: File, private val doc: PDDocument) : Closeable {
        private val ocr = OcrEngine(ctx)
        private val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
        private val renderer = pfd?.let { runCatching { PdfRenderer(it) }.getOrNull() }
        private var pdfbox: PDFRenderer? = null

        fun read(index: Int): String {
            var bmp: Bitmap? = null
            try {
                var dpi = OCR_DPI
                val r = renderer
                if (r != null && index < r.pageCount) {
                    r.openPage(index).use { page ->
                        val longest = maxOf(page.width, page.height).coerceAtLeast(1)
                        val scale = minOf(OCR_DPI / 72f, MAX_SIDE.toFloat() / longest)
                        dpi = (72 * scale).toInt()
                        val b = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE) // pages render onto transparent by default
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp = b
                    }
                } else {
                    val pr = pdfbox ?: PDFRenderer(doc).also { pdfbox = it }
                    bmp = pr.renderImageWithDPI(index, OCR_DPI.toFloat(), ImageType.RGB)
                }
                return bmp?.let { ocr.recognize(it, dpi) }.orEmpty()
            } catch (e: OutOfMemoryError) {
                return ""
            } catch (e: ImportException) {
                throw e
            } catch (e: Exception) {
                return ""
            } finally {
                bmp?.recycle()
            }
        }

        override fun close() {
            ocr.close()
            runCatching { renderer?.close() }
            runCatching { pfd?.close() }
        }
    }

    /** Page index -> bookmark title, from the PDF's outline (table of contents). */
    private fun bookmarks(doc: PDDocument): Map<Int, String> = try {
        val root = doc.documentCatalog?.documentOutline
        if (root == null) emptyMap() else {
            var items = root.children().toList()
            if (items.size == 1) items = items[0].children().toList().ifEmpty { items }
            val out = TreeMap<Int, String>()
            for (item in items.take(2000)) {
                val page = try { item.findDestinationPage(doc) } catch (e: Exception) { null } ?: continue
                val idx = doc.pages.indexOf(page)
                val title = item.title?.trim().orEmpty()
                if (idx >= 0 && title.isNotEmpty()) out.putIfAbsent(idx, title)
            }
            if (out.size >= 2) out else emptyMap()
        }
    } catch (e: Exception) {
        emptyMap()
    }

    companion object {
        private const val PAGES_PER_PART = 10
        private const val MIN_TEXT = 20 // fewer visible characters than this = treat the page as a scan
        private const val OCR_DPI = 200
        private const val MAX_SIDE = 2400
    }
}

/** Photos or scans of pages (JPG, PNG, WebP, HEIC). Several photos import as one book, in name order. */
class ImageReader(private val ctx: Context, private val note: (String) -> Unit) : FormatReader {
    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta = readAll(listOf(file), sink, progress)

    fun readAll(files: List<File>, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val paged = PagedText(File.createTempFile("img", ".txt", ctx.cacheDir))
        try {
            OcrEngine(ctx).use { ocr ->
                files.forEachIndexed { i, f ->
                    note(if (files.size > 1) "Reading photo ${i + 1} of ${files.size}" else "Reading text in the picture")
                    val bmp = try {
                        OcrEngine.loadPhoto(f)
                    } catch (e: OutOfMemoryError) {
                        throw ImportException("This picture is too big for this phone's memory.")
                    }
                    try {
                        paged.add(ocr.recognize(bmp, PHOTO_DPI))
                    } finally {
                        bmp.recycle()
                    }
                    progress(0.95f * (i + 1) / files.size)
                }
            }
            if (paged.chars < 10) throw ImportException("No readable text was found in ${if (files.size > 1) "these pictures" else "this picture"}.")
            paged.emit(sink, emptyMap(), "Photos", 10) { progress(0.95f + 0.05f * it) }
            return DocMeta()
        } finally {
            paged.discard()
        }
    }

    companion object {
        // Phone photos of a page are usually 150-300 dpi equivalent; this is only a hint for Tesseract.
        private const val PHOTO_DPI = 200
    }
}
