package app.pagevoice.formats

import java.io.File

/**
 * Page-by-page text (from a PDF's text layer or from OCR) collected in a temp file, then cleaned
 * and split into sections. Keeping pages on disk means a 500-page book never sits in memory.
 */
class PagedText(private val tmp: File) {
    val stats = PdfText.Stats()
    private val writer = tmp.bufferedWriter()
    var pages = 0
        private set
    var chars = 0L
        private set

    fun add(page: String) {
        stats.note(page)
        chars += page.count { !it.isWhitespace() }
        writer.write(page.replace('\u000C', ' '))
        writer.write(0x0C)
        pages++
    }

    /**
     * [marks]: page index -> chapter title (PDF bookmarks). Without bookmarks or recognisable
     * chapter headings, sections are made of [perPart] pages each, named "<partLabel> 1-10".
     */
    fun emit(sink: SectionSink, marks: Map<Int, String>, partLabel: String, perPart: Int, progress: (Float) -> Unit) {
        writer.close()
        val b = SectionBuilder(sink)
        val useGuess = marks.isEmpty() && stats.headingLines >= 2
        val paras = PdfText.Paragraphs(stats.repeated()) { text, heading ->
            if (heading && useGuess) b.heading(text) else b.para(text)
        }
        var index = 0
        tmp.bufferedReader().use { r ->
            val page = StringBuilder()
            while (true) {
                val c = r.read()
                if (c < 0 && page.isEmpty()) break
                if (c < 0 || c == 0x0C) {
                    val mark = marks[index]
                    if (mark != null) {
                        paras.flush(); b.newSection(mark)
                    } else if (marks.isEmpty() && !useGuess && index % perPart == 0 && pages > 1) {
                        paras.flush(); b.newSection("$partLabel ${index + 1}–${minOf(index + perPart, pages)}")
                    }
                    paras.addPage(page.toString())
                    page.setLength(0)
                    index++
                    if (index % 10 == 0) progress(index.toFloat() / maxOf(1, pages))
                    if (c < 0) break
                } else {
                    page.append(c.toChar())
                }
            }
        }
        paras.flush()
        b.finish()
        progress(1f)
    }

    fun discard() {
        runCatching { writer.close() }
        tmp.delete()
    }
}
