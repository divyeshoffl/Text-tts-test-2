package app.pagevoice.text

/** One thing the voice says in a single go, plus whether a paragraph ends after it. */
data class Utterance(val text: String, val paraEnd: Boolean)

/** Turns raw book paragraphs into clean, speakable sentences. */
object TextPrep {
    private val ABBR = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "no", "mt", "gen", "col",
        "lt", "capt", "sgt", "rev", "hon", "inc", "ltd", "co", "jan", "feb", "mar", "apr", "jun",
        "jul", "aug", "sep", "sept", "oct", "nov", "dec", "fig", "approx", "dept"
    )
    private const val MAX_LEN = 260
    private val WS = Regex("\\s+")

    fun normalize(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) when (ch) {
            '­', '​', '‌', '‍', '﻿' -> {}
            ' ', ' ', ' ', ' ', ' ' -> sb.append(' ')
            '‘', '’', '‛', '′' -> sb.append('\'')
            '“', '”', '„', '″', '«', '»' -> sb.append('"')
            '—', '―' -> sb.append(", ")
            '–' -> sb.append(" - ")
            '…' -> sb.append("...")
            '\u2022', '\u25E6', '\u25AA', '\u25CF', '\u2023', '\u2043', '\u00B7' -> sb.append(' ')
            '*', '_', '#', '~', '^', '|', '\\' -> sb.append(' ')
            '&' -> sb.append(" and ")
            else -> sb.append(ch)
        }
        return sb.toString()
            .replace(WS, " ")
            .replace(" ,", ",")
            .replace(Regex(",(\\s*,)+"), ",")
            .trim()
            .trimStart(',', ' ')
    }

    fun utterances(paragraphs: List<String>): List<Utterance> {
        val out = ArrayList<Utterance>()
        for (p in paragraphs) {
            var t = normalize(p)
            if (t.none { it.isLetterOrDigit() }) continue
            if (t.last().isLetterOrDigit()) t += "."
            val parts = mergeShort(sentences(t).flatMap { splitLong(it) })
                .filter { s -> s.any { it.isLetterOrDigit() } }
            parts.forEachIndexed { i, s -> out.add(Utterance(s, i == parts.lastIndex)) }
        }
        return out
    }

    internal fun sentences(par: String): List<String> {
        val res = ArrayList<String>()
        var start = 0
        var i = 0
        val n = par.length
        while (i < n) {
            val c = par[i]
            if (c == '.' || c == '!' || c == '?') {
                var j = i + 1
                while (j < n && (par[j] == '.' || par[j] == '!' || par[j] == '?')) j++
                while (j < n && (par[j] == '"' || par[j] == '\'' || par[j] == ')' || par[j] == ']')) j++
                if (j >= n || par[j] == ' ') {
                    val word = lastWord(par, i)
                    val isAbbr = c == '.' && j == i + 1 && (
                        word.contains('.') ||
                            word.lowercase() in ABBR ||
                            (word.length == 1 && word[0].isUpperCase())
                        )
                    val nextLower = j + 1 < n && par[j + 1].isLowerCase()
                    if (!isAbbr && !nextLower) {
                        val s = par.substring(start, j).trim()
                        if (s.isNotEmpty()) res.add(s)
                        start = j
                    }
                }
                i = j
            } else i++
        }
        val tail = par.substring(start).trim()
        if (tail.isNotEmpty()) res.add(tail)
        return res
    }

    private fun lastWord(s: String, end: Int): String {
        var k = end
        while (k > 0 && (s[k - 1].isLetter() || s[k - 1] == '.')) k--
        return s.substring(k, end)
    }

    private fun splitLong(s: String): List<String> {
        if (s.length <= MAX_LEN) return listOf(s)
        val mid = s.length / 2
        var best = -1
        var bestDist = Int.MAX_VALUE
        for (sep in listOf(", ", "; ", ": ", " - ")) {
            var idx = s.indexOf(sep)
            while (idx >= 0) {
                val d = kotlin.math.abs(idx - mid)
                if (idx > 40 && idx < s.length - 40 && d < bestDist) {
                    best = idx + sep.trim().length
                    bestDist = d
                }
                idx = s.indexOf(sep, idx + 1)
            }
        }
        if (best < 0) {
            val sp = s.indexOf(' ', mid)
            best = if (sp > 0) sp else mid
        }
        val left = s.substring(0, best).trim()
        val right = s.substring(best).trim()
        return splitLong(left) + splitLong(right)
    }

    private fun mergeShort(list: List<String>): List<String> {
        val out = ArrayList<String>()
        for (s in list) {
            if (out.isNotEmpty() && out.last().length < 24 && out.last().length + s.length < 200) {
                out[out.lastIndex] = out.last() + " " + s
            } else out.add(s)
        }
        return out
    }
}
