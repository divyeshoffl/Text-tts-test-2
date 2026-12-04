package app.pagevoice.formats

import android.content.Context
import app.pagevoice.epub.Epub
import app.pagevoice.epub.HtmlText
import org.jsoup.Jsoup
import java.io.File
import java.util.zip.ZipFile

class EpubReader : FormatReader {
    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val info = Epub.parse(file)
        if (info.chapters.isEmpty()) throw ImportException("No readable text found. The book may be image-only.")
        ZipFile(file).use { zip ->
            info.chapters.forEachIndexed { i, c ->
                sink.section(c.title, Epub.paragraphs(zip, c.path))
                progress((i + 1f) / info.chapters.size)
            }
        }
        return DocMeta(info.title, info.author)
    }
}

/** Saved web pages and other HTML files. Headings (h1/h2) become sections. */
class HtmlReader : FormatReader {
    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val doc = file.inputStream().use { Jsoup.parse(it, null, "") }
        val title = doc.title().trim()
        val author = doc.selectFirst("meta[name=author]")?.attr("content")?.trim().orEmpty()
        val parsed = HtmlText.parse(doc)
        progress(0.5f)
        Blocks.emit(parsed.blocks.map { if (it.level > 2) Block(it.text) else it }, SectionBuilder(sink), progress)
        return DocMeta(title, author)
    }
}

object Importer {
    fun reader(format: Format, ctx: Context, note: (String) -> Unit): FormatReader = when (format) {
        Format.EPUB -> EpubReader()
        Format.PDF -> PdfReader(ctx, note)
        Format.IMAGE -> ImageReader(ctx, note)
        Format.DOCX -> DocxReader()
        Format.DOC -> WordDocReader()
        Format.ODT -> OdtReader()
        Format.RTF -> RtfReader()
        Format.TXT -> TextReader(markdown = false)
        Format.MARKDOWN -> TextReader(markdown = true)
        Format.HTML -> HtmlReader()
        Format.FB2 -> Fb2Reader()
    }
}
