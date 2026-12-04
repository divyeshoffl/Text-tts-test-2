package app.pagevoice.formats

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * Old Microsoft Word 97-2003 .doc files. Reads the text through the document's piece table.
 * Headings aren't styled in a way we read, so chapters are found by their wording ("Chapter 4").
 */
class WordDocReader : FormatReader {

    override fun read(file: File, sink: SectionSink, progress: (Float) -> Unit): DocMeta {
        val text = RandomAccessFile(file, "r").use { raf ->
            val cfb = try {
                Cfb(raf)
            } catch (e: ImportException) {
                throw e
            } catch (e: Exception) {
                throw ImportException("This .doc file is damaged or isn't a Word document.")
            }
            progress(0.2f)
            extract(cfb)
        }
        progress(0.6f)
        Blocks.emit(paragraphs(text), SectionBuilder(sink), progress, from = 0.6f)
        return DocMeta()
    }

    private fun extract(cfb: Cfb): String {
        val wd = cfb.stream("WordDocument") ?: throw ImportException("This file isn't a Word document.")
        if (wd.size < 0x200 || u16(wd, 0) != 0xA5EC) throw ImportException("This file isn't a Word document.")
        val nFib = u16(wd, 2)
        if (nFib in 101..105) throw ImportException("Word 6/95 files aren't supported. Re-save it as .docx.")
        val flags = u16(wd, 0x0A)
        if (flags and 0x0100 != 0) throw ImportException("This Word document is password-protected.")
        val table = cfb.stream(if (flags and 0x0200 != 0) "1Table" else "0Table")
            ?: throw ImportException("This Word document is damaged (no table stream).")

        // The FIB has variable-length parts; walk them instead of trusting fixed offsets.
        var pos = 32
        val csw = u16(wd, pos); pos += 2 + csw * 2
        val cslw = u16(wd, pos); pos += 2
        val ccpText = i32(wd, pos + 3 * 4)
        pos += cslw * 4
        val cbRgFcLcb = u16(wd, pos); pos += 2
        if (cbRgFcLcb < 34) throw ImportException("This Word document is in an unsupported format.")
        val fcClx = i32(wd, pos + 33 * 8)
        val lcbClx = i32(wd, pos + 33 * 8 + 4)
        if (fcClx < 0 || lcbClx <= 0 || fcClx + lcbClx > table.size) throw ImportException("This Word document is damaged.")

        // Find the piece table inside the Clx.
        var p = fcClx
        val end = fcClx + lcbClx
        var plc = -1
        var lcb = 0
        while (p < end) {
            when (table[p].toInt() and 0xFF) {
                1 -> p += 3 + i16(table, p + 1)
                2 -> { lcb = i32(table, p + 1); plc = p + 5; break }
                else -> break
            }
        }
        if (plc < 0 || lcb < 16 || plc + lcb > table.size) throw ImportException("This Word document is damaged.")
        val n = (lcb - 4) / 12
        val cp1252 = Charset.forName("windows-1252")
        val sb = StringBuilder(minOf(ccpText.coerceAtLeast(0), 8_000_000))
        val pcdBase = plc + 4 * (n + 1)
        for (i in 0 until n) {
            if (sb.length >= ccpText) break
            val cpStart = i32(table, plc + 4 * i)
            val cpEnd = i32(table, plc + 4 * (i + 1))
            val count = minOf(cpEnd - cpStart, ccpText - sb.length)
            if (count <= 0) continue
            val fcRaw = i32(table, pcdBase + i * 8 + 2)
            val compressed = fcRaw and 0x40000000 != 0
            val fc = fcRaw and 0x3FFFFFFF
            if (compressed) {
                val start = fc / 2
                val len = minOf(count, wd.size - start)
                if (start in 0 until wd.size && len > 0) sb.append(String(wd, start, len, cp1252))
            } else {
                val len = minOf(count * 2, (wd.size - fc) and 1.inv())
                if (fc in 0 until wd.size && len > 0) sb.append(String(wd, fc, len, Charsets.UTF_16LE))
            }
        }
        return sb.toString()
    }

    /** Word's special characters: paragraph marks, table cells, fields (keep the result, drop the code). */
    private fun paragraphs(text: String): List<Block> {
        val out = ArrayList<Block>()
        val cur = StringBuilder()
        val fields = ArrayList<Boolean>() // true while inside a field's instruction part
        var inInstr = 0
        fun endPara() {
            val t = squash(cur.toString())
            if (t.isNotEmpty()) out.add(Block(t))
            cur.setLength(0)
        }
        for (ch in text) {
            when (ch) {
                '\u0013' -> { fields.add(true); inInstr++ }
                '\u0014' -> if (fields.isNotEmpty() && fields.last()) { fields[fields.lastIndex] = false; inInstr-- }
                '\u0015' -> if (fields.isNotEmpty()) { if (fields.removeAt(fields.lastIndex)) inInstr-- }
                else -> if (inInstr == 0) when (ch) {
                    '\r', '\u0007', '\u000C', '\u000E' -> endPara()
                    '\u000B', '\t', ' ' -> cur.append(' ')
                    '\u001E' -> cur.append('-')
                    else -> if (ch >= ' ') cur.append(ch)
                }
            }
        }
        endPara()
        return out
    }

    /** Minimal reader for Microsoft's "compound file" container that .doc files live in. */
    private class Cfb(private val raf: RandomAccessFile) {
        private val sectorSize: Int
        private val miniSize: Int
        private val miniCutoff: Int
        private val fat: IntArray
        private val miniFat: IntArray
        private val entries = ArrayList<Entry>()
        private val miniStream: ByteArray

        class Entry(val name: String, val type: Int, val start: Int, val size: Long)

        init {
            val h = ByteArray(512)
            raf.seek(0)
            raf.readFully(h)
            if (i32(h, 0) != 0xE011CFD0.toInt() || i32(h, 4) != 0xE11AB1A1.toInt()) {
                throw ImportException("This file isn't a Word document.")
            }
            sectorSize = 1 shl u16(h, 0x1E)
            miniSize = 1 shl u16(h, 0x20)
            if (sectorSize !in setOf(512, 4096)) throw ImportException("This .doc file is damaged.")
            val numFat = i32(h, 0x2C)
            val dirStart = i32(h, 0x30)
            miniCutoff = i32(h, 0x38)
            val miniFatStart = i32(h, 0x3C)
            var dif = i32(h, 0x44)
            val fatSectors = ArrayList<Int>()
            for (i in 0 until 109) {
                val s = i32(h, 0x4C + i * 4)
                if (s >= 0 && fatSectors.size < numFat) fatSectors.add(s)
            }
            var guard = 0
            val per = sectorSize / 4
            while (dif >= 0 && fatSectors.size < numFat && guard++ < 50_000) {
                val b = sector(dif)
                for (k in 0 until per - 1) {
                    val s = i32(b, k * 4)
                    if (s >= 0 && fatSectors.size < numFat) fatSectors.add(s)
                }
                dif = i32(b, (per - 1) * 4)
            }
            fat = IntArray(fatSectors.size * per)
            fatSectors.forEachIndexed { i, s ->
                val b = sector(s)
                for (k in 0 until per) fat[i * per + k] = i32(b, k * 4)
            }
            val dir = chain(dirStart, Long.MAX_VALUE)
            var off = 0
            while (off + 128 <= dir.size) {
                val nameLen = u16(dir, off + 0x40)
                val name = if (nameLen in 2..64) String(dir, off, nameLen - 2, Charsets.UTF_16LE) else ""
                entries.add(Entry(name, dir[off + 0x42].toInt(), i32(dir, off + 0x74), i32(dir, off + 0x78).toLong() and 0xFFFFFFFFL))
                off += 128
            }
            val root = entries.firstOrNull { it.type == 5 } ?: throw ImportException("This .doc file is damaged.")
            miniStream = if (root.start >= 0) chain(root.start, root.size) else ByteArray(0)
            val mf = if (miniFatStart >= 0) chain(miniFatStart, Long.MAX_VALUE) else ByteArray(0)
            miniFat = IntArray(mf.size / 4) { i32(mf, it * 4) }
        }

        private fun sector(n: Int): ByteArray {
            val b = ByteArray(sectorSize)
            val pos = (n.toLong() + 1) * sectorSize
            if (pos < raf.length()) {
                raf.seek(pos)
                raf.read(b, 0, minOf(sectorSize.toLong(), raf.length() - pos).toInt())
            }
            return b
        }

        private fun chain(start: Int, size: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var s = start
            var guard = 0
            while (s >= 0 && s < fat.size && guard++ <= fat.size && out.size() < size) {
                out.write(sector(s))
                s = fat[s]
            }
            val all = out.toByteArray()
            return if (size < all.size) all.copyOf(size.toInt()) else all
        }

        fun stream(name: String): ByteArray? {
            val e = entries.firstOrNull { it.type == 2 && it.name == name } ?: return null
            if (e.size >= miniCutoff) return chain(e.start, e.size)
            val out = java.io.ByteArrayOutputStream()
            var s = e.start
            var guard = 0
            while (s >= 0 && s < miniFat.size && guard++ <= miniFat.size && out.size() < e.size) {
                val off = s * miniSize
                if (off + miniSize > miniStream.size) break
                out.write(miniStream, off, miniSize)
                s = miniFat[s]
            }
            return out.toByteArray().let { if (it.size > e.size) it.copyOf(e.size.toInt()) else it }
        }
    }

    companion object {
        fun u16(b: ByteArray, o: Int): Int =
            if (o < 0 || o + 2 > b.size) 0 else (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        fun i16(b: ByteArray, o: Int): Int = u16(b, o).toShort().toInt()

        fun i32(b: ByteArray, o: Int): Int =
            if (o < 0 || o + 4 > b.size) -1 else (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    }
}
