package app.pagevoice.formats

import java.io.File

/** A problem the user should see, worded for them. */
class ImportException(message: String) : Exception(message)

data class DocMeta(val title: String = "", val author: String = "")

/** One stored section (chapter) of an imported book. */
data class SectionInfo(val title: String, val chars: Int)

/** A paragraph of text. level 0 = body text, 1..6 = heading level. */
data class Block(val text: String, val level: Int = 0)

/** Receives a document one section at a time, so big files never have to sit in memory whole. */
fun interface SectionSink {
    fun section(title: String, paragraphs: List<String>)
}

/** Every file format implements this. Must not touch the network. */
interface FormatReader {
    fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta
}

private val WS = Regex("[\\s\\u00A0\\u2000-\\u200A\\u202F\\u205F\\u3000]+")

/** Collapses whitespace and drops control characters. */
fun squash(s: String): String {
    val sb = StringBuilder(s.length)
    for (ch in s) if (ch >= ' ' || ch == '\t' || ch == '\n') sb.append(ch)
    return WS.replace(sb, " ").trim()
}

/**
 * Turns a stream of headings and paragraphs into sections.
 * A heading starts a new section (and is read aloud). Text without headings is cut into
 * "Part N" chunks of about 15 minutes of listening, so skipping and memory stay manageable.
 */
class SectionBuilder(private val sink: SectionSink) {
    private var title: String? = null
    private var titleContinued = false
    private val paras = ArrayList<String>()
    private var chars = 0
    private var body = 0
    private var parts = 0
    var sectionCount = 0
        private set

    fun heading(text: String) {
        val t = squash(text)
        if (t.isEmpty()) return
        if (body > 0) flush()
        val cur = title
        title = if (cur == null || titleContinued) t else "$cur: $t".take(120)
        titleContinued = false
        paras.add(t)
        chars += t.length
    }

    /** Starts a new section without reading its name aloud (used for PDF bookmarks and page ranges). */
    fun newSection(name: String) {
        if (paras.isNotEmpty()) flush()
        title = squash(name).ifEmpty { null }
        titleContinued = false
    }

    fun para(text: String) {
        val t = squash(text)
        if (t.isEmpty()) return
        paras.add(t)
        chars += t.length
        body++
        val keep = title
        if (chars >= (if (keep == null) SOFT_LIMIT else HARD_LIMIT)) {
            flush()
            if (keep != null) {
                title = keep.removeSuffix(CONT) + CONT
                titleContinued = true
            }
        }
    }

    fun finish() {
        if (paras.isNotEmpty()) flush()
    }

    private fun flush() {
        if (paras.isEmpty()) return
        val name = title ?: "Part ${++parts}"
        sink.section(name, ArrayList(paras))
        sectionCount++
        paras.clear()
        chars = 0
        body = 0
        title = null
        titleContinued = false
    }

    companion object {
        const val SOFT_LIMIT = 15_000
        const val HARD_LIMIT = 120_000
        private const val CONT = " (continued)"
    }
}

object Blocks {
    /**
     * Sends [blocks] to [b]. Real headings (level 1-2) split sections. If a document has no real
     * headings, lines that look like "Chapter 3" are used instead, but only if there are at least two.
     */
    fun emit(blocks: List<Block>, b: SectionBuilder, progress: (Float) -> Unit, from: Float = 0.5f) {
        val heads = if (blocks.any { it.level in 1..2 }) {
            BooleanArray(blocks.size) { blocks[it].level in 1..2 }
        } else {
            guessHeadings(blocks)
        }
        blocks.forEachIndexed { i, blk ->
            if (heads[i]) b.heading(blk.text) else b.para(blk.text)
            if (i % 500 == 0) progress(from + (1f - from) * i / blocks.size)
        }
        b.finish()
        progress(1f)
    }

    private fun guessHeadings(blocks: List<Block>): BooleanArray {
        val h = BooleanArray(blocks.size)
        var lastNumber = 0
        var count = 0
        for (i in blocks.indices) {
            val t = blocks[i].text
            if (!Chapters.looksLikeHeading(t)) continue
            // A bare "7" only counts if it follows "6": stray numbers (table cells, lists) are ignored.
            val n = Chapters.bareNumber(t)
            if (n != null) {
                if (n != lastNumber + 1) continue
                lastNumber = n
            }
            h[i] = true
            count++
        }
        if (count < 2) return BooleanArray(blocks.size)
        // "1" followed by a short title line ("GAIL") becomes one heading: "1: GAIL".
        val out = h.copyOf()
        for (i in 0 until blocks.size - 1) {
            if (h[i] && !h[i + 1] && Chapters.isSubtitle(blocks[i + 1].text)) out[i + 1] = true
        }
        return out
    }
}

/** Recognises chapter headings in documents that have no real heading styles. */
object Chapters {
    private const val NUM =
        "(\\d{1,3}|[ivxlcdm]{1,7}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|" +
            "fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|" +
            "eighty|ninety|hundred)([\\s-]+(one|two|three|four|five|six|seven|eight|nine))?"
    private val STRONG = Regex("^(chapter|book|part|volume|act)\\s+$NUM\\b.{0,70}$", RegexOption.IGNORE_CASE)
    private val NAMED = Regex(
        "^(prologue|epilogue|introduction|preface|foreword|afterword|interlude|conclusion|" +
            "acknowledge?ments|appendix(\\s+[a-z0-9]{1,3})?)\\b.{0,50}$",
        RegexOption.IGNORE_CASE
    )
    private val BARE = Regex("^(\\d{1,3}|[IVXLC]{1,7})\\.?$")

    private val ROMAN = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100)

    /** Value of a heading that is only a number ("12", "XII"), else null. */
    fun bareNumber(s: String): Int? {
        val t = s.trim().removeSuffix(".")
        if (!BARE.matches(t)) return null
        t.toIntOrNull()?.let { return it }
        var total = 0
        for (i in t.indices) {
            val v = ROMAN[t[i]] ?: return null
            val next = if (i + 1 < t.length) ROMAN[t[i + 1]] ?: 0 else 0
            total += if (v < next) -v else v
        }
        return total
    }

    /** A short title line that follows a chapter number. */
    fun isSubtitle(s: String): Boolean {
        val t = s.trim()
        return t.length in 2..50 && t.any { it.isLetter() } && t.last() !in ".!?,;:\"\u201D\u2019" &&
            t.first() !in "\"'\u201C\u2018"
    }

    fun looksLikeHeading(s: String, allowBare: Boolean = true): Boolean {
        val t = s.trim()
        if (t.isEmpty() || t.length > 90) return false
        val sentence = t.length > 24 && t.last() in ".!?,;"
        if (STRONG.matches(t) || NAMED.matches(t)) return !sentence
        return allowBare && BARE.matches(t)
    }
}
