package app.pagevoice.formats

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.util.zip.ZipFile

private fun ZipFile.meta(path: String, title: String, vararg authors: String): DocMeta {
    val e = getEntry(path) ?: return DocMeta()
    val h = FirstText(setOf(title) + authors)
    runCatching { getInputStream(e).use { Xml.parse(it, h) } }
    return DocMeta(h.found[title].orEmpty(), authors.firstNotNullOfOrNull { h.found[it] }.orEmpty())
}

/** Microsoft Word .docx */
class DocxReader : FormatReader {
    private fun isW(uri: String?) = uri != null &&
        (uri.endsWith("wordprocessingml/2006/main") || uri.endsWith("ooxml/wordprocessingml/main"))

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val blocks = ArrayList<Block>()
        val meta = try {
            ZipFile(file).use { zip ->
                val doc = zip.getEntry("word/document.xml")
                    ?: throw ImportException("This Word file has no document text.")
                val styles = zip.getEntry("word/styles.xml")?.let { e ->
                    runCatching { zip.getInputStream(e).use { headingStyles(it) } }.getOrNull()
                }.orEmpty()
                progress(0.1f)
                zip.getInputStream(doc).use { Xml.parse(it, Handler(styles, blocks)) }
                zip.meta("docProps/core.xml", "title", "creator")
            }
        } catch (e: java.util.zip.ZipException) {
            throw ImportException("This Word file is damaged.")
        }
        Blocks.emit(blocks, SectionBuilder(sink), progress)
        return meta
    }

    /** styleId -> heading level, from the style's name ("heading 1") or its outline level. */
    private fun headingStyles(input: java.io.InputStream): Map<String, Int> {
        class S(var name: String = "", var outline: Int = -1, var basedOn: String? = null)
        val styles = HashMap<String, S>()
        Xml.parse(input, object : DefaultHandler() {
            var cur: S? = null
            override fun startElement(uri: String?, localName: String?, qName: String?, a: Attributes) {
                when (Xml.name(localName, qName)) {
                    "style" -> cur = S().also { s -> Xml.attr(a, "styleId")?.let { styles[it] = s } }
                    "name" -> cur?.name = Xml.attr(a, "val").orEmpty().lowercase()
                    "basedOn" -> cur?.basedOn = Xml.attr(a, "val")
                    "outlineLvl" -> cur?.outline = Xml.attr(a, "val")?.toIntOrNull() ?: -1
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                if (Xml.name(localName, qName) == "style") cur = null
            }
        })
        fun level(id: String, depth: Int): Int {
            val s = styles[id] ?: return 0
            Regex("""^heading (\d)$""").find(s.name)?.let { return it.groupValues[1].toInt() }
            if (s.name == "title") return 1
            if (s.outline in 0..8) return s.outline + 1
            return if (depth < 8) s.basedOn?.let { level(it, depth + 1) } ?: 0 else 0
        }
        return styles.keys.associateWith { level(it, 0) }.filterValues { it > 0 }
    }

    private inner class Handler(private val styles: Map<String, Int>, out: MutableList<Block>) : DefaultHandler() {
        private val p = ParaStack(out)
        private var inText = false
        private var inPPr = 0

        override fun startElement(uri: String?, localName: String?, qName: String?, a: Attributes) {
            val n = Xml.name(localName, qName)
            if (n == "Fallback") { p.skip++; return } // mc:Fallback repeats text boxes already read
            if (!isW(uri)) return
            when (n) {
                "p" -> p.push()
                "pPr" -> inPPr++
                "pStyle" -> if (inPPr > 0) p.setLevel(styles[Xml.attr(a, "val")] ?: 0)
                "outlineLvl" -> if (inPPr > 0) Xml.attr(a, "val")?.toIntOrNull()?.let { if (it in 0..8) p.setLevel(it + 1) }
                "t" -> inText = true
                "tab", "br", "cr" -> if (inPPr == 0) p.text(" ")
                "noBreakHyphen" -> p.text("-")
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inText) p.text(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val n = Xml.name(localName, qName)
            if (n == "Fallback") { p.skip--; return }
            if (!isW(uri)) return
            when (n) {
                "p" -> p.pop()
                "pPr" -> inPPr--
                "t" -> inText = false
            }
        }
    }
}

/** OpenDocument text .odt (LibreOffice, Google Docs export). */
class OdtReader : FormatReader {
    private val TEXT = "urn:oasis:names:tc:opendocument:xmlns:text:1.0"

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val blocks = ArrayList<Block>()
        val meta = try {
            ZipFile(file).use { zip ->
                val content = zip.getEntry("content.xml") ?: throw ImportException("This document has no text.")
                progress(0.1f)
                zip.getInputStream(content).use { Xml.parse(it, Handler(blocks)) }
                zip.meta("meta.xml", "title", "creator", "initial-creator")
            }
        } catch (e: java.util.zip.ZipException) {
            throw ImportException("This document is damaged.")
        }
        Blocks.emit(blocks, SectionBuilder(sink), progress)
        return meta
    }

    private inner class Handler(out: MutableList<Block>) : DefaultHandler() {
        private val p = ParaStack(out)

        override fun startElement(uri: String?, localName: String?, qName: String?, a: Attributes) {
            val n = Xml.name(localName, qName)
            if (n == "annotation") { p.skip++; return }
            if (uri != TEXT) return
            when (n) {
                "p" -> p.push()
                "h" -> p.push(Xml.attr(a, "outline-level")?.toIntOrNull() ?: 1)
                "s", "tab", "line-break" -> p.text(" ")
                "note", "tracked-changes" -> p.skip++
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) = p.text(ch, start, length)

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val n = Xml.name(localName, qName)
            if (n == "annotation") { p.skip--; return }
            if (uri != TEXT) return
            when (n) {
                "p", "h" -> p.pop()
                "note", "tracked-changes" -> p.skip--
            }
        }
    }
}

/** FictionBook .fb2 (and .fb2.zip), popular for e-books in many countries. */
class Fb2Reader : FormatReader {
    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val blocks = ArrayList<Block>()
        val h = Handler(blocks)
        val zipped = file.inputStream().use { it.read() == 0x50 && it.read() == 0x4B }
        if (zipped) {
            ZipFile(file).use { z ->
                val e = z.entries().asSequence().firstOrNull { it.name.lowercase().endsWith(".fb2") }
                    ?: throw ImportException("No book found inside this zip.")
                parse(z.getInputStream(e), h)
            }
        } else {
            parse(file.inputStream(), h)
        }
        progress(0.5f)
        Blocks.emit(blocks, SectionBuilder(sink), progress)
        return DocMeta(h.title, h.author)
    }

    /** FB2 often uses windows-1251 etc., which Android's XML parser can't decode itself. */
    private fun parse(raw: java.io.InputStream, h: Handler) {
        java.io.BufferedInputStream(raw).use { input ->
            input.mark(512)
            val head = ByteArray(300)
            val n = input.read(head).coerceAtLeast(0)
            input.reset()
            val decl = String(head, 0, n, Charsets.ISO_8859_1)
            val name = Regex("""encoding\s*=\s*["']([A-Za-z0-9_\-]+)["']""").find(decl)?.groupValues?.get(1)
            val cs = name?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
            if (cs == Charsets.UTF_8 && n >= 3 && head[0] == 0xEF.toByte()) input.skip(3)
            Xml.parse(java.io.InputStreamReader(input, cs), h)
        }
    }

    private class Handler(out: MutableList<Block>) : DefaultHandler() {
        private val p = ParaStack(out)
        var title = ""
        var author = ""
        private val path = ArrayList<String>()
        private var section = 0
        private var bodies = 0
        private var skipBody = false
        private var titleParts: MutableList<String>? = null
        private var titleSb: StringBuilder? = null
        private var meta: StringBuilder? = null
        private val authorParts = ArrayList<String>()
        private val links = ArrayList<Boolean>() // true = footnote reference link, not read aloud

        override fun startElement(uri: String?, localName: String?, qName: String?, a: Attributes) {
            val n = Xml.name(localName, qName)
            path.add(n)
            when (n) {
                "body" -> {
                    bodies++
                    val name = Xml.attr(a, "name").orEmpty().lowercase()
                    skipBody = bodies > 1 && name in setOf("notes", "comments", "footnotes")
                }
                "binary" -> p.skip++
                "section" -> section++
                "book-title", "first-name", "middle-name", "last-name" ->
                    if ("title-info" in path) meta = StringBuilder()
                "a" -> {
                    val note = Xml.attr(a, "type") == "note"
                    links.add(note)
                    if (note) p.skip++
                }
            }
            if (skipBody || "body" !in path) return
            when (n) {
                "title" -> titleParts = ArrayList()
                "p", "v", "subtitle", "text-author" ->
                    if (titleParts != null) titleSb = StringBuilder() else p.push()
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            meta?.append(ch, start, length)
            if (skipBody) return
            val t = titleSb
            if (t != null) t.append(ch, start, length) else p.text(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val n = Xml.name(localName, qName)
            when (n) {
                "binary" -> p.skip--
                "a" -> if (links.isNotEmpty() && links.removeAt(links.lastIndex)) p.skip--
                "book-title" -> meta?.let { if (title.isEmpty()) title = squash(it.toString()); meta = null }
                "first-name", "middle-name", "last-name" -> meta?.let { authorParts.add(squash(it.toString())); meta = null }
                "author" -> if ("title-info" in path && author.isEmpty()) author = authorParts.filter { it.isNotEmpty() }.joinToString(" ")
                "section" -> section--
            }
            if (!skipBody && "body" in path) {
                when (n) {
                    "p", "v", "subtitle", "text-author" -> {
                        val tsb = titleSb
                        if (tsb != null) { titleParts?.add(squash(tsb.toString())); titleSb = null } else p.pop()
                    }
                    "title" -> {
                        val t = titleParts?.filter { it.isNotEmpty() }?.joinToString(". ").orEmpty()
                        titleParts = null
                        if (t.isNotEmpty()) {
                            val level = maxOf(1, section)
                            p.push(if (level <= 2) level else 0); p.text(t); p.pop()
                        }
                    }
                }
            }
            if (n == "body") skipBody = false
            if (path.isNotEmpty()) path.removeAt(path.lastIndex)
        }
    }
}
