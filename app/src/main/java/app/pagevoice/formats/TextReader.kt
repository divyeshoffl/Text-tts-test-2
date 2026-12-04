package app.pagevoice.formats

import java.io.File

/** Plain text (.txt) and Markdown (.md). Handles hard-wrapped text and Project Gutenberg files. */
class TextReader(private val markdown: Boolean) : FormatReader {

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        var text = TextDecode.decode(file.readBytes()).replace("\r\n", "\n").replace('\r', '\n')
        progress(0.2f)
        var meta = DocMeta()
        gutenberg(text)?.let { (body, m) -> text = body; meta = m }
        if (markdown) frontMatter(text)?.let { (body, m) -> text = body; meta = m }
        val blocks = if (markdown) markdownBlocks(text) else textBlocks(text)
        progress(0.5f)
        Blocks.emit(blocks, SectionBuilder(sink), progress)
        return meta
    }

    /** Strips the Project Gutenberg licence header/footer and reads the title and author from it. */
    private fun gutenberg(text: String): Pair<String, DocMeta>? {
        val start = Regex("""^\*{3}\s*START OF (THE|THIS) PROJECT GUTENBERG.*$""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)).find(text)
            ?: return null
        val end = Regex("""^\*{3}\s*END OF (THE|THIS) PROJECT GUTENBERG.*$""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
            .find(text, start.range.last)
        val header = text.substring(0, start.range.first)
        val title = Regex("""^Title:\s*(.+)$""", RegexOption.MULTILINE).find(header)?.groupValues?.get(1)?.trim().orEmpty()
        val author = Regex("""^Author:\s*(.+)$""", RegexOption.MULTILINE).find(header)?.groupValues?.get(1)?.trim().orEmpty()
        val body = text.substring(start.range.last + 1, end?.range?.first ?: text.length)
        return body to DocMeta(title, author)
    }

    /** YAML front matter at the top of a Markdown file (--- title: ... ---). */
    private fun frontMatter(text: String): Pair<String, DocMeta>? {
        val m = Regex("""^\uFEFF?---\n(.*?)\n(---|\.\.\.)\n""", RegexOption.DOT_MATCHES_ALL).find(text) ?: return null
        fun field(k: String) = Regex("""^$k:\s*["']?(.*?)["']?\s*$""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
            .find(m.groupValues[1])?.groupValues?.get(1).orEmpty()
        return text.substring(m.range.last + 1) to DocMeta(field("title"), field("author"))
    }

    internal fun textBlocks(text: String): List<Block> {
        val lines = text.split('\n')
        val lens = lines.map { it.trimEnd().length }.filter { it > 0 }.sorted()
        if (lens.isEmpty()) return emptyList()
        val typical = lens[(lens.size * 3) / 4]
        // Hard-wrapped text (e.g. Gutenberg, ~70 columns): lines belong together until a blank line.
        val wrapped = typical in 40..100 && lens.count { it >= typical - 12 } > lens.size / 3
        if (!wrapped) return lines.map { it.trim() }.filter { it.isNotEmpty() }.map { Block(it) }

        val out = ArrayList<Block>()
        val cur = StringBuilder()
        var linesInPara = 0
        fun flush() {
            if (cur.isNotBlank()) out.add(Block(cur.toString().trim()))
            cur.setLength(0)
            linesInPara = 0
        }
        for (raw in lines) {
            val line = raw.trimEnd()
            val t = line.trim()
            if (t.isEmpty()) { flush(); continue }
            if (Chapters.looksLikeHeading(t) && t.length < 60 && linesInPara == 0) {
                out.add(Block(t)); continue
            }
            val indented = raw.startsWith("    ") || raw.startsWith("\t")
            if (indented && linesInPara > 0) flush()
            join(cur, t)
            linesInPara++
            if (line.length < typical * 0.6 && endsSentence(t)) flush()
        }
        flush()
        return out
    }

    internal fun markdownBlocks(text: String): List<Block> {
        val out = ArrayList<Block>()
        val cur = StringBuilder()
        var fence = false
        fun flush() {
            val t = inline(cur.toString())
            if (t.isNotBlank()) out.add(Block(t))
            cur.setLength(0)
        }
        val atx = Regex("""^(#{1,6})\s+(.*?)\s*#*\s*$""")
        val listItem = Regex("""^\s*([-*+]|\d{1,3}[.)])\s+""")
        val tableRule = Regex("""^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)*\|?\s*$""")
        val refDef = Regex("""^\s{0,3}\[[^\]]+]:\s*\S+.*$""")
        for (raw in text.split('\n')) {
            val t = raw.trim()
            if (t.startsWith("```") || t.startsWith("~~~")) { flush(); fence = !fence; continue }
            if (fence) continue
            val h = atx.find(t)
            when {
                h != null -> {
                    flush()
                    val level = h.groupValues[1].length
                    val ht = inline(h.groupValues[2])
                    if (ht.isNotBlank()) out.add(Block(ht, if (level <= 2) level else 0))
                }
                t.isEmpty() -> flush()
                (t.all { it == '=' } || t.all { it == '-' }) && t.length >= 3 && cur.isNotBlank() && !cur.contains('\n') -> {
                    // Setext heading: previous line underlined with === or ---.
                    val ht = inline(cur.toString())
                    cur.setLength(0)
                    if (ht.isNotBlank()) out.add(Block(ht, if (t[0] == '=') 1 else 2))
                }
                t.all { it == '-' || it == '*' || it == '_' || it == ' ' } && t.count { it != ' ' } >= 3 -> flush()
                tableRule.matches(t) || refDef.matches(t) -> {}
                t.startsWith("|") -> {
                    flush()
                    val cells = t.trim('|').split('|').map { inline(it) }.filter { it.isNotBlank() }
                    if (cells.isNotEmpty()) out.add(Block(cells.joinToString(", ")))
                }
                else -> {
                    var line = t
                    while (line.startsWith(">")) line = line.removePrefix(">").trimStart()
                    if (listItem.containsMatchIn(line)) { flush(); line = listItem.replaceFirst(line, "") }
                    if (cur.isNotEmpty()) cur.append(' ')
                    cur.append(line)
                }
            }
        }
        flush()
        return out
    }

    private fun inline(s: String): String = s
        .replace(Regex("""!\[[^\]]*]\([^)]*\)"""), "")
        .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
        .replace(Regex("""\[([^\]]+)]\[[^\]]*]"""), "$1")
        .replace(Regex("""\[\^[^\]]+]"""), "")
        .replace(Regex("""<https?://[^>]+>"""), "")
        .replace(Regex("""(\*\*\*|\*\*|\*|___|__)(?=\S)(.+?)(?<=\S)\1"""), "$2")
        .replace(Regex("""<[^>]+>"""), " ")
        .replace(Regex("""\\([\\`*_{}\[\]()#+\-.!|])"""), "$1")
        .replace("`", "")
        .trim()

    companion object {
        fun endsSentence(t: String): Boolean {
            val c = t.trimEnd().lastOrNull() ?: return false
            return c in ".!?:\"'”’)]"
        }

        /** Joins a wrapped line onto a paragraph, undoing end-of-line hyphenation. */
        fun join(sb: StringBuilder, line: String) {
            if (sb.isEmpty()) { sb.append(line); return }
            val n = sb.length
            if (n >= 2 && sb[n - 1] == '-' && sb[n - 2].isLetter() && line.firstOrNull()?.isLowerCase() == true) {
                sb.setLength(n - 1)
                sb.append(line)
            } else {
                sb.append(' ').append(line)
            }
        }
    }
}
