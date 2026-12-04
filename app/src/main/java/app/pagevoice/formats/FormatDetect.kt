package app.pagevoice.formats

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

enum class Format(val label: String) {
    EPUB("EPUB"), PDF("PDF"), DOCX("Word"), DOC("Word 97-2003"), ODT("OpenDocument"), RTF("RTF"),
    TXT("Text"), MARKDOWN("Markdown"), HTML("Web page"), FB2("FictionBook"), IMAGE("Photo"),
}

/** Works out a file's real type from its first bytes, falling back to the file name. */
object FormatDetect {
    fun detect(file: File, name: String): Format? {
        val head = ByteArray(4096)
        val n = file.inputStream().use { input ->
            var total = 0
            while (total < head.size) {
                val r = input.read(head, total, head.size - total)
                if (r < 0) break
                total += r
            }
            total
        }
        if (n == 0) return null
        fun starts(vararg b: Int) = n >= b.size && b.indices.all { head[it] == b[it].toByte() }
        val latin = String(head, 0, n, Charsets.ISO_8859_1)
        val ext = name.substringAfterLast('.', "").lowercase()

        return when {
            starts(0x50, 0x4B, 0x03, 0x04) -> detectZip(file)
            starts(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1) -> Format.DOC
            isImage(head, n, ext) -> Format.IMAGE
            starts(0x49, 0x49, 0x2A, 0x00) || starts(0x4D, 0x4D, 0x00, 0x2A) -> null // TIFF
            latin.take(1024).contains("%PDF-") -> Format.PDF
            latin.trimStart('ï', '»', '¿', ' ', '\r', '\n').startsWith("{\\rtf") -> Format.RTF
            TextDecode.looksBinary(head, n) -> null
            else -> {
                val text = TextDecode.decode(head.copyOf(n)).take(2048).lowercase()
                when {
                    ext == "fb2" || text.contains("<fictionbook") -> Format.FB2
                    ext in setOf("md", "markdown", "mdown", "mkd") -> Format.MARKDOWN
                    ext in setOf("html", "htm", "xhtml", "shtml") -> Format.HTML
                    text.contains("<html") || text.contains("<!doctype html") -> Format.HTML
                    else -> Format.TXT
                }
            }
        }
    }

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")

    fun isImageName(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXT

    private fun isImage(b: ByteArray, n: Int, ext: String): Boolean {
        fun at(off: Int, s: String) = n >= off + s.length && s.indices.all { b[off + it] == s[it].code.toByte() }
        return (n >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) ||
            (n >= 4 && b[0] == 0x89.toByte() && at(1, "PNG")) ||
            at(0, "GIF8") ||
            (at(0, "RIFF") && at(8, "WEBP")) ||
            (at(4, "ftyp") && listOf("heic", "heix", "mif1", "msf1", "hevc", "avif").any { at(8, it) }) ||
            (at(0, "BM") && ext == "bmp")
    }

    private fun detectZip(file: File): Format? = try {
        ZipFile(file).use { z ->
            val mime = z.getEntry("mimetype")?.let { e -> z.getInputStream(e).use { String(it.readBytes()).trim() } }.orEmpty()
            when {
                mime == "application/epub+zip" || z.getEntry("META-INF/container.xml") != null -> Format.EPUB
                z.getEntry("word/document.xml") != null -> Format.DOCX
                mime.startsWith("application/vnd.oasis.opendocument.text") -> Format.ODT
                z.getEntry("content.xml") != null && mime.isEmpty() -> Format.ODT
                z.entries().asSequence().any { it.name.lowercase().endsWith(".fb2") } -> Format.FB2
                else -> null
            }
        }
    } catch (e: Exception) {
        null
    }

    fun unsupportedMessage(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mobi", "azw", "azw3", "kf8", "prc", "kfx" -> "Kindle files (MOBI/AZW) aren't supported yet."
        "cbz", "cbr", "cb7" -> "Comic files are pictures, so there is no text to read."
        "djvu", "djv" -> "DjVu files aren't supported."
        "pages" -> "Apple Pages files aren't supported. Export it as Word or PDF first."
        "tif", "tiff" -> "TIFF images aren't supported. Save them as PDF or JPG first."
        "doc" -> "This .doc file couldn't be recognised."
        else -> "This file type isn't supported."
    }
}

object TextDecode {
    private fun bom(b: ByteArray, n: Int, vararg x: Int) = n >= x.size && x.indices.all { b[it] == x[it].toByte() }

    fun decode(bytes: ByteArray): String {
        val n = bytes.size
        if (bom(bytes, n, 0xEF, 0xBB, 0xBF)) return String(bytes, 3, n - 3, Charsets.UTF_8)
        if (bom(bytes, n, 0xFF, 0xFE)) return String(bytes, 2, n - 2, Charsets.UTF_16LE)
        if (bom(bytes, n, 0xFE, 0xFF)) return String(bytes, 2, n - 2, Charsets.UTF_16BE)
        when (utf16Guess(bytes, n)) {
            1 -> return String(bytes, Charsets.UTF_16LE)
            2 -> return String(bytes, Charsets.UTF_16BE)
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            String(bytes, Charset.forName("windows-1252"))
        }
    }

    /** 0 = not UTF-16, 1 = little endian, 2 = big endian. */
    private fun utf16Guess(b: ByteArray, n: Int): Int {
        val sample = minOf(n, 4096)
        if (sample < 8) return 0
        var even = 0
        var odd = 0
        for (i in 0 until sample) if (b[i].toInt() == 0) { if (i % 2 == 0) even++ else odd++ }
        return when {
            odd > sample / 4 && even < sample / 50 -> 1
            even > sample / 4 && odd < sample / 50 -> 2
            else -> 0
        }
    }

    fun looksBinary(b: ByteArray, n: Int): Boolean {
        if (bom(b, n, 0xFF, 0xFE) || bom(b, n, 0xFE, 0xFF) || utf16Guess(b, n) != 0) return false
        var bad = 0
        for (i in 0 until n) {
            val c = b[i].toInt() and 0xFF
            if (c == 0) return true
            if (c < 0x09 || (c in 0x0E..0x1F && c != 0x1B)) bad++
        }
        return bad > n / 20
    }
}
