package app.pagevoice.epub

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.pagevoice.formats.DocMeta
import app.pagevoice.formats.Format
import app.pagevoice.formats.FormatDetect
import app.pagevoice.formats.ImageReader
import app.pagevoice.formats.ImportException
import app.pagevoice.formats.Importer
import app.pagevoice.formats.SectionInfo
import app.pagevoice.formats.SectionSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

data class BookEntry(
    val id: String,
    val title: String,
    val author: String,
    val format: String,
    val chapters: List<SectionInfo>,
)

/**
 * The imported books. On import, any supported file is converted once into plain-text sections
 * (books/<id>/0000.txt, one paragraph per line). The original file isn't kept, which saves
 * storage and makes opening a chapter instant, even for big PDFs.
 */
class Library(private val ctx: Context) {
    private val booksDir = File(ctx.filesDir, "books").apply { mkdirs() }
    private val indexFile = File(ctx.filesDir, "library.json")
    private val prefs = ctx.getSharedPreferences("positions", Context.MODE_PRIVATE)
    private val _books = MutableStateFlow(load())
    val books: StateFlow<List<BookEntry>> = _books.asStateFlow()

    fun get(id: String) = _books.value.firstOrNull { it.id == id }
    private fun dir(id: String) = File(booksDir, id)
    private fun sectionFile(id: String, i: Int) = File(dir(id), i.toString().padStart(4, '0') + ".txt")

    fun position(id: String): Pair<Int, Int> = prefs.getInt("c_$id", 0) to prefs.getInt("s_$id", 0)
    fun savePosition(id: String, chapter: Int, sentence: Int) {
        prefs.edit().putInt("c_$id", chapter).putInt("s_$id", sentence).apply()
    }

    /** Paragraphs of one section, in reading order. */
    fun chapterParagraphs(id: String, index: Int): List<String> {
        val f = sectionFile(id, index)
        return if (f.exists()) f.readLines().filter { it.isNotBlank() } else emptyList()
    }

    suspend fun import(uri: Uri, onProgress: (Float) -> Unit, onNote: (String) -> Unit): BookEntry = withContext(Dispatchers.IO) {
        val name = displayName(uri)
        val tmp = copyIn(uri)
        try {
            importFile(tmp, name, onProgress, onNote)
        } finally {
            tmp.delete()
        }
    }

    /** Several photos of pages become one book, in the order given. */
    suspend fun importImages(uris: List<Uri>, onProgress: (Float) -> Unit, onNote: (String) -> Unit): BookEntry =
        withContext(Dispatchers.IO) {
            val files = ArrayList<File>()
            try {
                uris.forEachIndexed { i, u ->
                    onNote("Copying photo ${i + 1} of ${uris.size}")
                    files.add(copyIn(u))
                }
                files.forEachIndexed { i, f ->
                    if (FormatDetect.detect(f, displayName(uris[i])) != Format.IMAGE) {
                        throw ImportException("\"${displayName(uris[i])}\" isn't a picture.")
                    }
                }
                val first = baseName(displayName(uris.first()))
                store(Format.IMAGE.label, "$first (${uris.size} photos)") { sink ->
                    ImageReader(ctx, onNote).readAll(files, sink, onProgress)
                }
            } finally {
                files.forEach { it.delete() }
            }
        }

    private fun copyIn(uri: Uri): File {
        val tmp = File(ctx.cacheDir, "import-${UUID.randomUUID()}.tmp")
        val input = ctx.contentResolver.openInputStream(uri) ?: throw ImportException("Could not open that file.")
        try {
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
        } catch (e: IOException) {
            tmp.delete()
            if (e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true) {
                throw ImportException("Not enough free storage to import this file.")
            }
            throw ImportException("Could not read that file.")
        }
        return tmp
    }

    /** Text shared from another app (e.g. a selection in a browser or notes app). */
    suspend fun importText(title: String, text: String): BookEntry = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "import-${UUID.randomUUID()}.txt")
        try {
            tmp.writeText(text)
            importFile(tmp, "$title.txt", {}, {})
        } finally {
            tmp.delete()
        }
    }

    private fun importFile(src: File, name: String, onProgress: (Float) -> Unit, onNote: (String) -> Unit): BookEntry {
        if (src.length() == 0L) throw ImportException("That file is empty.")
        val format = FormatDetect.detect(src, name) ?: throw ImportException(FormatDetect.unsupportedMessage(name))
        return store(format.label, baseName(name)) { sink ->
            Importer.reader(format, ctx, onNote).read(src, sink, onProgress)
        }
    }

    /** Runs a reader, writing each section to disk as it arrives, and adds the result to the library. */
    private fun store(formatLabel: String, fallbackTitle: String, run: (SectionSink) -> DocMeta): BookEntry {
        val id = UUID.randomUUID().toString()
        val dir = dir(id)
        dir.mkdirs()
        try {
            val sections = ArrayList<SectionInfo>()
            val sink = SectionSink { title, paragraphs ->
                val clean = paragraphs.map { it.replace('\n', ' ').replace('\r', ' ').trim() }.filter { it.isNotEmpty() }
                if (clean.isEmpty()) return@SectionSink
                sectionFile(id, sections.size).bufferedWriter().use { w ->
                    for (p in clean) { w.write(p); w.write("\n") }
                }
                sections.add(SectionInfo(title.ifBlank { "Section ${sections.size + 1}" }, clean.sumOf { it.length }))
            }
            val meta = run(sink)
            if (sections.isEmpty()) throw ImportException("No readable text was found in this file.")
            val entry = BookEntry(
                id = id,
                title = meta.title.ifBlank { fallbackTitle },
                author = meta.author,
                format = formatLabel,
                chapters = sections,
            )
            _books.value = _books.value + entry
            save()
            return entry
        } catch (e: Throwable) {
            dir.deleteRecursively()
            when {
                e is OutOfMemoryError -> throw ImportException("This file is too big for this phone's memory.")
                e is IOException && (e.message?.contains("ENOSPC") == true || e.message?.contains("No space") == true) ->
                    throw ImportException("Not enough free storage to import this file.")
                else -> throw e
            }
        }
    }

    fun remove(id: String) {
        dir(id).deleteRecursively()
        prefs.edit().remove("c_$id").remove("s_$id").apply()
        _books.value = _books.value.filterNot { it.id == id }
        save()
    }

    fun displayName(uri: Uri): String {
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "Untitled"
    }

    private fun baseName(name: String): String {
        var n = name
        if (n.lowercase().endsWith(".zip")) n = n.dropLast(4)
        val dot = n.lastIndexOf('.')
        if (dot > 0 && n.length - dot <= 9) n = n.substring(0, dot)
        return n.replace('_', ' ').trim().ifBlank { "Untitled" }
    }

    private fun save() {
        val arr = JSONArray()
        for (b in _books.value) {
            arr.put(JSONObject().apply {
                put("id", b.id); put("title", b.title); put("author", b.author); put("format", b.format)
                put("chapters", JSONArray().apply {
                    b.chapters.forEach { c -> put(JSONObject().put("t", c.title).put("c", c.chars)) }
                })
            })
        }
        val tmp = File(indexFile.path + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(indexFile)
    }

    private fun load(): List<BookEntry> = try {
        if (!indexFile.exists()) emptyList() else {
            val arr = JSONArray(indexFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ch = o.getJSONArray("chapters")
                BookEntry(
                    o.getString("id"), o.getString("title"), o.optString("author"), o.optString("format", "EPUB"),
                    (0 until ch.length()).map { k ->
                        val c = ch.getJSONObject(k)
                        SectionInfo(c.getString("t"), c.optInt("c"))
                    }
                )
            }.filter { dir(it.id).isDirectory }
        }
    } catch (e: Exception) {
        emptyList()
    }
}
