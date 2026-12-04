package app.pagevoice.epub

import app.pagevoice.formats.Block
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import java.io.File
import java.net.URLDecoder
import java.util.zip.ZipFile

typealias EpubException = app.pagevoice.formats.ImportException

data class Chapter(val title: String, val path: String, val chars: Int)
data class BookInfo(val title: String, val author: String, val chapters: List<Chapter>)

/** Reads EPUB 2 and EPUB 3 files. No network, no DRM support. */
object Epub {
    private val SKIP_NAME = Regex(
        """(^|/)(cover|toc|contents|nav|navigation|titlepage|title-page|copyright|colophon)[^/]*$""",
        RegexOption.IGNORE_CASE
    )
    private val SKIP_TITLE = Regex(
        """^(contents|table of contents|cover|copyright|title page)$""",
        RegexOption.IGNORE_CASE
    )
    private const val MIN_CHARS = 100

    fun parse(file: File): BookInfo = try {
        ZipFile(file).use { zip -> parseZip(zip) }
    } catch (e: EpubException) {
        throw e
    } catch (e: java.util.zip.ZipException) {
        throw EpubException("This file is not a valid EPUB.")
    }

    private fun parseZip(zip: ZipFile): BookInfo {
        zip.readText("META-INF/encryption.xml")?.let { enc ->
            // Font obfuscation is harmless; anything else means real DRM.
            if (enc.contains("xmlenc#aes", ignoreCase = true) ||
                enc.contains("adobe.com", ignoreCase = true)
            ) throw EpubException("This book is DRM-protected and cannot be read.")
        }
        val container = zip.readText("META-INF/container.xml")
            ?: throw EpubException("This file is not a valid EPUB (no container.xml).")
        val opfPath = Regex("""full-path\s*=\s*["']([^"']+)["']""").find(container)?.groupValues?.get(1)
            ?: throw EpubException("This EPUB has no package file.")
        val opf = Jsoup.parse(
            zip.readText(opfPath) ?: throw EpubException("This EPUB's package file is missing."),
            "", Parser.xmlParser()
        )
        val base = opfPath.substringBeforeLast('/', "")

        val title = opf.getElementsByTag("dc:title").firstOrNull()?.text()?.trim().orEmpty()
        val author = opf.getElementsByTag("dc:creator").firstOrNull()?.text()?.trim().orEmpty()
        val manifest = opf.getElementsByTag("item").associateBy { it.attr("id") }

        val toc = readToc(zip, manifest.values, base)

        val chapters = ArrayList<Chapter>()
        val fallback = ArrayList<Chapter>()
        var n = 0
        for (ref in opf.getElementsByTag("itemref")) {
            val item = manifest[ref.attr("idref")] ?: continue
            if (!item.attr("media-type").contains("html")) continue
            val path = resolve(base, item.attr("href"))
            val html = zip.readText(path) ?: continue
            val parsed = HtmlText.parse(html)
            val chars = parsed.paragraphs.sumOf { it.length }
            n++
            val chTitle = (toc[path] ?: parsed.heading ?: "Section $n").ifBlank { "Section $n" }
            val chapter = Chapter(chTitle, path, chars)
            if (chars > 0) fallback.add(chapter)
            val skip = chars < MIN_CHARS ||
                ref.attr("linear").equals("no", ignoreCase = true) ||
                SKIP_NAME.containsMatchIn(path) ||
                SKIP_TITLE.matches(chTitle.trim())
            if (!skip) chapters.add(chapter)
        }
        return BookInfo(title, author, chapters.ifEmpty { fallback })
    }

    private fun readToc(zip: ZipFile, items: Collection<Element>, base: String): Map<String, String> {
        val toc = LinkedHashMap<String, String>()
        // EPUB 3: navigation document.
        items.firstOrNull { "nav" in it.attr("properties").split(' ') }?.let { navItem ->
            val navPath = resolve(base, navItem.attr("href"))
            zip.readText(navPath)?.let { html ->
                val doc = Jsoup.parse(html)
                val nav = doc.select("nav").firstOrNull { it.attr("epub:type").contains("toc") }
                    ?: doc.select("nav").firstOrNull()
                val dir = navPath.substringBeforeLast('/', "")
                nav?.select("a[href]")?.forEach { a ->
                    val key = resolve(dir, a.attr("href"))
                    val label = a.text().trim()
                    if (label.isNotEmpty()) toc.putIfAbsent(key, label)
                }
            }
        }
        // EPUB 2 (or empty nav): NCX.
        if (toc.isEmpty()) {
            items.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }?.let { ncxItem ->
                val ncxPath = resolve(base, ncxItem.attr("href"))
                zip.readText(ncxPath)?.let { xml ->
                    val dir = ncxPath.substringBeforeLast('/', "")
                    Jsoup.parse(xml, "", Parser.xmlParser()).getElementsByTag("navPoint").forEach { np ->
                        val label = np.getElementsByTag("text").firstOrNull()?.text()?.trim().orEmpty()
                        val src = np.getElementsByTag("content").firstOrNull()?.attr("src").orEmpty()
                        if (label.isNotEmpty() && src.isNotEmpty()) toc.putIfAbsent(resolve(dir, src), label)
                    }
                }
            }
        }
        return toc
    }

    /** Paragraphs of one chapter, in reading order. */
    fun paragraphs(zip: ZipFile, chapterPath: String): List<String> =
        HtmlText.parse(zip.readText(chapterPath) ?: return emptyList()).paragraphs

    internal fun resolve(base: String, href: String): String {
        val raw = href.substringBefore('#')
        val decoded = try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (e: Exception) {
            raw
        }
        val parts = ArrayList<String>()
        val all = (if (base.isEmpty()) emptyList() else base.split('/')) + decoded.split('/')
        for (p in all) when (p) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(p)
        }
        return parts.joinToString("/")
    }

    private fun ZipFile.readText(name: String): String? {
        val entry = getEntry(name) ?: return null
        return getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }.removePrefix("﻿")
    }
}

object HtmlText {
    class Parsed(val blocks: List<Block>, val heading: String?) {
        val paragraphs: List<String> get() = blocks.map { it.text }
    }

    private val BLOCK = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "td", "th", "blockquote",
        "pre", "section", "article", "dd", "dt", "figcaption", "caption", "br", "hr"
    )
    private val WS = Regex("\\s+")

    fun parse(html: String): Parsed = parse(Jsoup.parse(html))

    fun parse(doc: Document): Parsed {
        doc.select("script, style, svg, img, nav, head, rt, noscript, a[epub\\:type=noteref]").remove()
        val body = doc.body()
        val heading = body.select("h1, h2, h3").firstOrNull()?.text()?.trim()?.take(80)?.ifBlank { null }

        val out = ArrayList<Block>()
        val sb = StringBuilder()
        var level = 0
        fun flush() {
            val t = sb.toString().replace(WS, " ").trim()
            if (t.isNotEmpty()) out.add(Block(t, level))
            sb.setLength(0)
        }
        fun headingLevel(e: Element): Int {
            val n = e.normalName()
            return if (n.length == 2 && n[0] == 'h' && n[1] in '1'..'6') n[1] - '0' else 0
        }
        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (node is TextNode) sb.append(node.wholeText)
                else if (node is Element && node.normalName() in BLOCK) {
                    flush()
                    val h = headingLevel(node)
                    if (h > 0) level = h
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node is Element && node.normalName() in BLOCK) {
                    flush()
                    if (headingLevel(node) > 0) level = 0
                }
            }
        }, body)
        flush()
        return Parsed(out, heading)
    }
}
