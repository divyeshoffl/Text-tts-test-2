package app.pagevoice.formats

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.io.Reader
import javax.xml.parsers.SAXParserFactory

/** Streaming XML helpers (SAX keeps memory low even for big documents). */
object Xml {
    fun parse(input: InputStream, handler: DefaultHandler) = parse(InputSource(input), handler)
    fun parse(reader: Reader, handler: DefaultHandler) = parse(InputSource(reader), handler)

    private fun parse(src: InputSource, handler: DefaultHandler) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = true
        for (feature in listOf(
            "http://xml.org/sax/features/external-general-entities",
            "http://xml.org/sax/features/external-parameter-entities",
            "http://apache.org/xml/features/nonvalidating/load-external-dtd",
        )) runCatching { f.setFeature(feature, false) }
        try {
            f.newSAXParser().parse(src, handler)
        } catch (e: org.xml.sax.SAXException) {
            throw ImportException("The file's text is damaged and couldn't be read.")
        }
    }

    fun name(localName: String?, qName: String?): String =
        localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')

    fun attr(a: Attributes, local: String): String? {
        for (i in 0 until a.length) {
            val ln = a.getLocalName(i)?.takeIf { it.isNotEmpty() } ?: a.getQName(i).substringAfter(':')
            if (ln == local) return a.getValue(i)
        }
        return null
    }
}

/**
 * Collects paragraph text where paragraphs can nest (text boxes inside paragraphs, etc.).
 * Each finished paragraph becomes its own [Block].
 */
class ParaStack(private val out: MutableList<Block>) {
    private val texts = ArrayList<StringBuilder>()
    private val levels = ArrayList<Int>()
    var skip = 0

    val open get() = texts.isNotEmpty()

    fun push(level: Int = 0) { texts.add(StringBuilder()); levels.add(level) }
    fun setLevel(level: Int) { if (levels.isNotEmpty()) levels[levels.lastIndex] = level }
    fun text(s: String) { if (skip == 0 && texts.isNotEmpty()) texts.last().append(s) }
    fun text(ch: CharArray, start: Int, len: Int) { if (skip == 0 && texts.isNotEmpty()) texts.last().append(ch, start, len) }

    fun pop() {
        if (texts.isEmpty()) return
        val t = squash(texts.removeAt(texts.lastIndex).toString())
        val level = levels.removeAt(levels.lastIndex)
        if (t.isNotEmpty()) out.add(Block(t, level))
    }
}

/** Reads the first value of each wanted element, e.g. dc:title in metadata files. */
class FirstText(private val wanted: Set<String>) : DefaultHandler() {
    val found = HashMap<String, String>()
    private var current: String? = null
    private val sb = StringBuilder()

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        val n = Xml.name(localName, qName)
        if (n in wanted && n !in found) { current = n; sb.setLength(0) }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (current != null) sb.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        val c = current ?: return
        if (Xml.name(localName, qName) == c) {
            squash(sb.toString()).takeIf { it.isNotEmpty() }?.let { found[c] = it }
            current = null
        }
    }
}
