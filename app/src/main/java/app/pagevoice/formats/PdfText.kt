package app.pagevoice.formats

/**
 * Cleans text pulled out of PDF pages: drops running headers/footers and page numbers,
 * re-joins lines that were wrapped (and hyphenated) by the page layout, and carries
 * paragraphs across page breaks.
 */
object PdfText {
    /** Marks a paragraph end found by the PDF library's layout analysis. */
    const val PARA = ' '

    private val PAGE_NUM = Regex(
        """^(page\s*)?[-–—\s]*(\d{1,4}|[ivxlcdm]{1,6})[-–—\s]*((of|/)\s*\d{1,4})?$""",
        RegexOption.IGNORE_CASE
    )
    private val DIGITS = Regex("\\d+")
    private val FOOTNOTE_END = Regex("""[.!?]["'\u201D\u2019)]?\d{1,3}$""")

    /** Sentence end, also when a footnote number follows it ("...the end.12"). */
    fun ends(s: CharSequence): Boolean = TextReader.endsSentence(s.toString()) || FOOTNOTE_END.containsMatchIn(s)

    fun key(line: String) = DIGITS.replace(line.trim().lowercase(), "#")

    private fun lines(page: String) =
        page.replace(PARA.toString(), "\n$PARA\n").split('\n').map { it.trim() }

    /** First pass: remembers the lines at the top and bottom of every page. */
    class Stats {
        private val counts = HashMap<String, Int>()
        var pages = 0
            private set
        var headingLines = 0
            private set

        fun note(page: String) {
            val ls = lines(page).filter { it.isNotEmpty() && it != PARA.toString() }
            pages++
            for (l in (ls.take(2) + ls.takeLast(2)).toSet()) {
                val k = key(l)
                counts[k] = (counts[k] ?: 0) + 1
            }
            headingLines += ls.count { it.length < 60 && Chapters.looksLikeHeading(it, allowBare = false) }
        }

        /** Lines repeated at the edge of many pages: running headers and footers. */
        fun repeated(): Set<String> {
            val min = maxOf(3, (pages * 0.3).toInt())
            return counts.filterValues { it >= min }.keys
        }
    }

    /** Second pass: turns pages into paragraphs. [out] gets (text, looksLikeHeading). */
    class Paragraphs(private val repeated: Set<String>, private val out: (String, Boolean) -> Unit) {
        private val cur = StringBuilder()

        fun addPage(page: String) {
            val all = lines(page)
            val content = all.withIndex().filter { it.value.isNotEmpty() && it.value != PARA.toString() }.map { it.index }
            val edge = (content.take(2) + content.takeLast(2)).toSet()
            val lens = content.map { all[it].length }.sorted()
            val typical = if (lens.isEmpty()) 60 else lens[(lens.size * 3) / 4]

            for ((i, t) in all.withIndex()) {
                if (t.isEmpty() || t == PARA.toString()) {
                    // A gap ends the paragraph, unless the sentence clearly carries on in lower case.
                    val next = (i + 1 until all.size).map { all[it] }.firstOrNull { it.isNotEmpty() && it != PARA.toString() }
                    if (t == PARA.toString() || ends(cur) || next == null || !next[0].isLowerCase()) flush()
                    continue
                }
                if (i in edge && (key(t) in repeated || PAGE_NUM.matches(t))) continue
                if (t.length < 60 && Chapters.looksLikeHeading(t, allowBare = false)) {
                    flush()
                    out(t, true)
                    continue
                }
                TextReader.join(cur, t)
                val short = typical >= 30 && t.length < typical * 0.65
                if ((short && ends(t)) || (cur.length > 3000 && ends(t))) flush()
            }
            // A paragraph that ends mid-sentence carries on onto the next page.
            if (ends(cur)) flush()
        }

        fun flush() {
            val t = squash(cur.toString())
            if (t.isNotEmpty()) out(t, false)
            cur.setLength(0)
        }
    }
}
