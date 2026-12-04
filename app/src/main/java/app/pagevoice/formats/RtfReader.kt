package app.pagevoice.formats

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset

/** Rich Text Format (.rtf). Streams the file, so large files with pictures stay cheap. */
class RtfReader : FormatReader {

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val p = Parser(file.length().coerceAtLeast(1), progress)
        BufferedInputStream(file.inputStream(), 64 * 1024).use { p.run(it) }
        Blocks.emit(p.blocks, SectionBuilder(sink), progress, from = 0.8f)
        return DocMeta(squash(p.title.toString()), squash(p.author.toString()))
    }

    private class Group(var skip: Boolean, var uc: Int, var info: Boolean, var capture: StringBuilder?) {
        fun copy() = Group(skip, uc, info, capture)
    }

    private class Parser(val total: Long, val progress: (Float) -> Unit) {
        val blocks = ArrayList<Block>()
        val title = StringBuilder()
        val author = StringBuilder()
        private val stack = ArrayList<Group>()
        private var g = Group(false, 1, false, null)
        private val para = StringBuilder()
        private val pending = ByteArrayOutputStream()
        private var charset: Charset = Charset.forName("windows-1252")
        private var skipChars = 0
        private var outline = -1
        private var groupStart = false
        private var read = 0L
        private var back = -1
        private lateinit var input: InputStream

        private fun next(): Int {
            if (back >= 0) { val b = back; back = -1; return b }
            val b = input.read()
            if (b >= 0 && (++read and 0xFFFF) == 0L) progress(0.8f * read / total)
            return b
        }

        fun run(i: InputStream) {
            input = i
            while (true) {
                val c = next()
                if (c < 0) break
                when (c) {
                    '{'.code -> { flushBytes(); stack.add(g.copy()); groupStart = true }
                    '}'.code -> { flushBytes(); if (stack.isNotEmpty()) g = stack.removeAt(stack.lastIndex); groupStart = false }
                    '\\'.code -> control()
                    '\r'.code, '\n'.code -> {}
                    else -> { groupStart = false; if (skipChars > 0) skipChars-- else pending.write(c) }
                }
            }
            endPara()
        }

        private fun control() {
            val c = next()
            if (c < 0) return
            val ch = c.toChar()
            if (ch.isLetter()) {
                val word = StringBuilder().append(ch)
                var d = next()
                while (d >= 0 && d.toChar().isLetter() && word.length < 32) { word.append(d.toChar()); d = next() }
                var param: Int? = null
                if (d == '-'.code || (d >= 0 && d.toChar().isDigit())) {
                    val num = StringBuilder().append(d.toChar())
                    d = next()
                    while (d >= 0 && d.toChar().isDigit() && num.length < 11) { num.append(d.toChar()); d = next() }
                    param = num.toString().toIntOrNull()
                }
                if (d != ' '.code) back = d
                val first = groupStart
                groupStart = false
                word(word.toString(), param, first)
                return
            }
            groupStart = false
            when (ch) {
                '\'' -> {
                    val hex = "${next().toChar()}${next().toChar()}".toIntOrNull(16) ?: return
                    if (skipChars > 0) skipChars-- else pending.write(hex)
                }
                '*' -> g.skip = true
                '{', '}', '\\' -> add(ch.toString())
                '~' -> add(" ")
                '_' -> add("-")
                '\r', '\n' -> endPara()
                else -> {} // \- optional hyphen, \| etc.
            }
        }

        private fun word(w: String, param: Int?, first: Boolean) {
            if (first) {
                when {
                    w == "info" -> { g.skip = true; g.info = true; return }
                    g.info && w == "title" -> { g.capture = title; return }
                    g.info && w == "author" -> { g.capture = author; return }
                    w in SKIP -> { g.skip = true; return }
                }
            }
            when (w) {
                "par", "sect", "page", "cell", "row", "column" -> endPara()
                "line", "tab", "emspace", "enspace", "qmspace" -> add(" ")
                "pard" -> outline = -1
                "outlinelevel" -> outline = param ?: -1
                "u" -> {
                    val cp = param ?: return
                    add((if (cp < 0) cp + 65536 else cp).toChar().toString())
                    skipChars = g.uc
                }
                "uc" -> g.uc = param ?: 1
                "ansicpg" -> charset = codepage(param) ?: charset
                "emdash" -> add("—")
                "endash" -> add("–")
                "lquote", "rquote" -> add("'")
                "ldblquote", "rdblquote" -> add("\"")
                "bullet" -> add(" ")
                "bin" -> repeat(param ?: 0) { next() }
            }
        }

        private fun add(s: String) {
            flushBytes()
            if (skipChars > 0) { skipChars--; return }
            target()?.append(s)
        }

        private fun target(): StringBuilder? = g.capture ?: if (g.skip) null else para

        private fun flushBytes() {
            if (pending.size() == 0) return
            val s = String(pending.toByteArray(), charset)
            pending.reset()
            target()?.append(s)
        }

        private fun endPara() {
            flushBytes()
            if (g.skip || g.capture != null) return
            val t = squash(para.toString())
            para.setLength(0)
            if (t.isNotEmpty()) blocks.add(Block(t, if (outline in 0..8) outline + 1 else 0))
        }

        private fun codepage(n: Int?): Charset? = runCatching {
            when (n) {
                null -> null
                932 -> Charset.forName("Shift_JIS")
                936 -> Charset.forName("GBK")
                949 -> Charset.forName("EUC-KR")
                950 -> Charset.forName("Big5")
                65001 -> Charsets.UTF_8
                else -> Charset.forName("windows-$n")
            }
        }.getOrNull()
    }

    companion object {
        private val SKIP = setOf(
            "fonttbl", "colortbl", "stylesheet", "pict", "object", "header", "headerl", "headerr", "headerf",
            "footer", "footerl", "footerr", "footerf", "footnote", "annotation", "xmlnstbl", "listtable",
            "listoverridetable", "rsidtbl", "generator", "themedata", "colorschememapping", "latentstyles",
            "datastore", "pgdsctbl", "revtbl", "filetbl", "fldinst", "shppict", "nonshppict", "bkmkstart",
            "bkmkend", "comment", "atnid", "atnauthor", "template", "docvar", "picprop", "sp", "sn", "sv",
            "listtext", "pntext", "pntxtb", "pntxta", "mmathPr", "operator", "userprops", "xe", "tc",
        )
    }
}
