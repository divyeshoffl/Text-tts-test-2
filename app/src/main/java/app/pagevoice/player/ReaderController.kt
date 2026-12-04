package app.pagevoice.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.core.content.ContextCompat
import app.pagevoice.epub.Library
import app.pagevoice.formats.FormatDetect
import app.pagevoice.text.TextPrep
import app.pagevoice.text.Utterance
import app.pagevoice.tts.TtsEngine
import app.pagevoice.tts.VoiceStore
import app.pagevoice.tts.Voices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Owns everything about reading aloud: the open book, the voice engine, and the audio pipeline.
 * The UI and the background service both just talk to this one object.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderController(private val app: Context) {

    data class UiState(
        val bookId: String? = null,
        val bookTitle: String = "",
        val chapterTitles: List<String> = emptyList(),
        val chapter: Int = 0,
        val sentence: Int = 0,
        val sentenceCount: Int = 0,
        val prev: String = "",
        val current: String = "",
        val next: String = "",
        val playing: Boolean = false,
        val buffering: Boolean = false,
        val speed: Float = 1f,
        val voiceId: String = Voices.all.first().id,
        val installed: Set<String> = emptySet(),
        val downloads: Map<String, Float> = emptyMap(),
        val importing: String? = null,
        val importProgress: Float = 0f,
        val importNote: String? = null,
        val message: String? = null,
    )

    private class Chunk(
        val chapter: Int,
        val index: Int,
        val list: List<Utterance>,
        val pcm: FloatArray,
        val gap: FloatArray,
    )

    val library = Library(app)
    val store = VoiceStore(app)
    private val engine = TtsEngine(app, store)
    private val prefs = app.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _state = MutableStateFlow(
        UiState(
            speed = prefs.getFloat("speed", 1f),
            voiceId = Voices.byId(prefs.getString("voice", null) ?: "").id,
            installed = store.installedIds(),
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ctlScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    // Reading cursor. Guarded by [lock]; [gen] changes every time the pipeline is replaced.
    private val lock = Any()
    private var gen = 0
    private var chapter = 0
    private var sentence = 0
    private var sentences: List<Utterance> = emptyList()

    private var pipeline: Job? = null
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null

    // ---------------------------------------------------------------- library

    private val importLock = Mutex()
    @Volatile private var cancelImport = false

    /** Thrown from inside a reader's progress callback to stop an import part-way. */
    private class ImportCancelled : RuntimeException()

    fun cancelImport() { cancelImport = true }

    private fun isImage(uri: Uri): Boolean =
        app.contentResolver.getType(uri)?.startsWith("image/") == true || FormatDetect.isImageName(library.displayName(uri))

    /**
     * Imports files one after another (several can be picked or shared at once).
     * Two or more photos picked together become one book, ordered by file name (camera names are by time).
     */
    fun importBooks(uris: List<Uri>) {
        if (uris.isEmpty()) return
        ioScope.launch {
            importLock.withLock {
                cancelImport = false
                val (images, others) = uris.partition { isImage(it) }
                val tasks = ArrayList<Pair<String, List<Uri>>>()
                others.forEach { tasks.add(library.displayName(it) to listOf(it)) }
                if (images.size == 1) tasks.add(library.displayName(images[0]) to images)
                if (images.size > 1) {
                    val sorted = images.sortedWith(compareBy(NaturalOrder) { library.displayName(it) })
                    tasks.add("${images.size} photos" to sorted)
                }

                var added = 0
                var lastTitle = ""
                val errors = ArrayList<String>()
                var cancelled = false
                val onProgress: (Float) -> Unit = { p ->
                    if (cancelImport) throw ImportCancelled()
                    _state.update { s -> s.copy(importProgress = p.coerceIn(0f, 1f)) }
                }
                val onNote: (String) -> Unit = { n ->
                    if (cancelImport) throw ImportCancelled()
                    _state.update { s -> s.copy(importNote = n) }
                }
                for ((name, group) in tasks) {
                    _state.update { it.copy(importing = name, importProgress = 0f, importNote = null) }
                    ImportService.start(app) // after "importing" is set, so the service doesn't stop at once
                    try {
                        val entry = if (group.size > 1) {
                            library.importImages(group, onProgress, onNote)
                        } else {
                            library.import(group[0], onProgress, onNote)
                        }
                        lastTitle = entry.title
                        added++
                    } catch (e: ImportCancelled) {
                        cancelled = true
                        break
                    } catch (e: Exception) {
                        errors.add("$name: ${e.message ?: "could not be imported."}")
                    }
                }
                val msg = when {
                    cancelled -> if (added > 0) "Import cancelled (added $added)" else "Import cancelled"
                    errors.isEmpty() && added == 1 -> "Added \"$lastTitle\""
                    errors.isEmpty() -> "Added $added books"
                    added == 0 && errors.size == 1 -> errors[0]
                    else -> "Added $added, failed ${errors.size}. ${errors[0]}"
                }
                _state.update { it.copy(importing = null, importProgress = 0f, importNote = null, message = msg) }
            }
        }
    }

    /** Text shared from another app. A bare web link can't be read yet (offline-only for now). */
    fun importText(text: String, subject: String?) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (Regex("""^https?://\S+$""").matches(t)) {
            _state.update { it.copy(message = "Reading web pages from a link is planned for a later update.") }
            return
        }
        ioScope.launch {
            importLock.withLock {
                val title = subject?.trim()?.ifBlank { null } ?: t.lineSequence().first().take(40).trim()
                _state.update { it.copy(importing = title, importProgress = 0f) }
                ImportService.start(app)
                val msg = try {
                    "Added \"${library.importText(title, t).title}\""
                } catch (e: Exception) {
                    e.message ?: "Could not add that text."
                }
                _state.update { it.copy(importing = null, message = msg) }
            }
        }
    }

    fun deleteBook(id: String) {
        ctlScope.launch {
            if (_state.value.bookId == id) closeBook()
            library.remove(id)
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    // ---------------------------------------------------------------- opening

    fun openBook(id: String) {
        ctlScope.launch {
            if (_state.value.bookId == id) return@launch
            val b = library.get(id) ?: return@launch
            hardStop()
            val (c, s) = library.position(id)
            val ch = c.coerceIn(0, b.chapters.lastIndex)
            val list = loadUtterances(id, ch)
            synchronized(lock) {
                chapter = ch
                sentence = s.coerceIn(0, maxOf(0, list.lastIndex))
                sentences = list
            }
            _state.update {
                it.copy(
                    bookId = id, bookTitle = b.title, chapterTitles = b.chapters.map { c -> c.title },
                    playing = false, buffering = false,
                )
            }
            publish()
        }
    }

    private fun closeBook() {
        hardStop()
        synchronized(lock) { sentences = emptyList(); chapter = 0; sentence = 0 }
        _state.update { it.copy(bookId = null, bookTitle = "", chapterTitles = emptyList(), playing = false, current = "", prev = "", next = "") }
    }

    private suspend fun loadUtterances(bookId: String, ch: Int): List<Utterance> = withContext(Dispatchers.IO) {
        TextPrep.utterances(library.chapterParagraphs(bookId, ch))
    }

    // ---------------------------------------------------------------- controls

    fun play() {
        ctlScope.launch {
            if (_state.value.bookId == null) return@launch
            ReaderService.ensureRunning(app)
            val t = track
            if (pipeline?.isActive == true && t != null) {
                requestFocus()
                t.play()
                _state.update { it.copy(playing = true) }
            } else {
                _state.update { it.copy(playing = true, buffering = true) }
                startPipeline()
            }
        }
    }

    fun pause() {
        ctlScope.launch {
            track?.let { try { it.pause() } catch (_: Exception) {} }
            _state.update { it.copy(playing = false) }
        }
    }

    fun toggle() = if (_state.value.playing) pause() else play()

    fun nextSentence() = seek { c, s -> c to s + 1 }
    fun prevSentence() = seek { c, s -> c to s - 1 }
    fun nextChapter() = seek { c, _ -> c + 1 to 0 }
    fun prevChapter() = seek { c, s -> if (s > 2 || c == 0) c to 0 else c - 1 to 0 }
    fun gotoChapter(i: Int) = seek { _, _ -> i to 0 }

    private fun seek(target: (Int, Int) -> Pair<Int, Int>) {
        ctlScope.launch {
            val id = _state.value.bookId ?: return@launch
            val b = library.get(id) ?: return@launch
            val wasPlaying = _state.value.playing
            hardStopAudio()
            var (c, s) = target(chapter, sentence)
            var list = sentences
            if (s < 0) {
                if (c == 0) s = 0 else { c--; s = Int.MAX_VALUE }
            }
            if (c > b.chapters.lastIndex) { c = b.chapters.lastIndex; s = Int.MAX_VALUE }
            if (c < 0) c = 0
            if (c != chapter) list = loadUtterances(id, c)
            s = s.coerceIn(0, maxOf(0, list.lastIndex))
            synchronized(lock) { chapter = c; sentence = s; sentences = list }
            library.savePosition(id, c, s)
            publish()
            if (wasPlaying) startPipeline()
        }
    }

    fun setSpeed(v: Float) {
        ctlScope.launch {
            prefs.edit().putFloat("speed", v).apply()
            _state.update { it.copy(speed = v) }
            restartIfActive()
        }
    }

    fun setVoice(id: String) {
        ctlScope.launch {
            val v = Voices.byId(id)
            if (!store.isInstalled(v)) return@launch
            prefs.edit().putString("voice", v.id).apply()
            _state.update { it.copy(voiceId = v.id) }
            restartIfActive()
        }
    }

    private fun restartIfActive() {
        if (_state.value.bookId == null) return
        val wasPlaying = _state.value.playing
        hardStopAudio()
        if (wasPlaying) startPipeline()
    }

    // ---------------------------------------------------------------- voices

    fun downloadVoice(id: String) {
        val v = Voices.byId(id)
        if (_state.value.downloads.containsKey(id)) return
        ioScope.launch {
            _state.update { it.copy(downloads = it.downloads + (id to 0f)) }
            try {
                store.download(v) { p -> _state.update { s -> s.copy(downloads = s.downloads + (id to p)) } }
                _state.update { it.copy(installed = store.installedIds(), message = "${v.name} is ready") }
            } catch (e: Exception) {
                _state.update { it.copy(message = "Voice download failed: ${e.message}") }
            } finally {
                _state.update { it.copy(downloads = it.downloads - id) }
            }
        }
    }

    fun deleteVoice(id: String) {
        ctlScope.launch {
            val v = Voices.byId(id)
            if (v.bundled || _state.value.voiceId == id) return@launch
            store.delete(v)
            _state.update { it.copy(installed = store.installedIds()) }
        }
    }

    // ---------------------------------------------------------------- pipeline

    /** Starts synthesising from the current cursor and feeding the speaker. */
    private fun startPipeline() {
        hardStopAudio()
        val bookId = _state.value.bookId ?: return
        val b = library.get(bookId) ?: return
        val myGen: Int
        val startCh: Int
        val startS: Int
        val firstList: List<Utterance>
        synchronized(lock) { myGen = ++gen; startCh = chapter; startS = sentence; firstList = sentences }
        val speed = _state.value.speed
        val voice = Voices.byId(_state.value.voiceId)

        pipeline = ioScope.launch {
            try {
                engine.load(voice)
                ensureActive()
                val sr = engine.sampleRate()
                val at = newTrack(sr)
                synchronized(lock) { if (myGen != gen) { at.release(); return@launch }; track = at }
                requestFocus()
                at.play()
                _state.update { it.copy(playing = true, buffering = false) }

                val chunks = Channel<Chunk>(2)
                val producer = launch {
                    var c = startCh
                    var s = startS
                    var list = firstList
                    while (isActive) {
                        if (s >= list.size) {
                            c++
                            if (c > b.chapters.lastIndex) break
                            list = loadUtterances(bookId, c)
                            s = 0
                            continue
                        }
                        val u = list[s]
                        val pcm = engine.synth(u.text, speed)
                        val gapSec = (if (u.paraEnd) 0.5f else 0.18f) / speed
                        chunks.send(Chunk(c, s, list, pcm, FloatArray((gapSec * sr).toInt())))
                        s++
                    }
                    chunks.close()
                }

                for (chunk in chunks) {
                    val current = synchronized(lock) {
                        if (myGen != gen) false else {
                            chapter = chunk.chapter; sentence = chunk.index; sentences = chunk.list; true
                        }
                    }
                    if (!current) break
                    library.savePosition(bookId, chunk.chapter, chunk.index)
                    publish()
                    writeAll(at, chunk.pcm)
                    writeAll(at, chunk.gap)
                }
                producer.join()
                if (synchronized(lock) { myGen == gen }) {
                    writeAll(at, FloatArray(sr / 2)) // let the last words finish
                    _state.update { it.copy(playing = false) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (synchronized(lock) { myGen == gen }) {
                    _state.update { it.copy(playing = false, buffering = false, message = "Playback error: ${e.message}") }
                }
            }
        }
    }

    private suspend fun writeAll(t: AudioTrack, a: FloatArray) {
        var off = 0
        while (off < a.size) {
            coroutineContext.ensureActive()
            val n = t.write(a, off, minOf(4096, a.size - off), AudioTrack.WRITE_BLOCKING)
            if (n < 0) throw kotlinx.coroutines.CancellationException("audio closed")
            off += n
        }
    }

    private fun newTrack(sampleRate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val want = (sampleRate * 4 * 0.4).toInt() // about 0.4 s keeps the highlighted sentence close to what you hear
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, want))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /** Stops the pipeline and silences the speaker, without touching the playing flag. */
    private fun hardStopAudio() {
        synchronized(lock) { gen++ }
        pipeline?.cancel()
        pipeline = null
        track?.let {
            try { it.pause(); it.flush(); it.release() } catch (_: Exception) {}
        }
        track = null
        abandonFocus()
    }

    private fun hardStop() {
        hardStopAudio()
        _state.update { it.copy(playing = false, buffering = false) }
    }

    private fun publish() {
        val (l, s, c) = synchronized(lock) { Triple(sentences, sentence, chapter) }
        _state.update {
            it.copy(
                chapter = c, sentence = s, sentenceCount = l.size,
                prev = l.getOrNull(s - 1)?.text.orEmpty(),
                current = l.getOrNull(s)?.text.orEmpty(),
                next = l.getOrNull(s + 1)?.text.orEmpty(),
            )
        }
    }

    // ---------------------------------------------------------------- audio focus

    private fun requestFocus() {
        if (focusRequest != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause()
            }
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }
}

/** Sorts "page 2" before "page 10". */
object NaturalOrder : Comparator<String> {
    private val CHUNK = Regex("\\d+|\\D+")
    override fun compare(a: String, b: String): Int {
        val x = CHUNK.findAll(a.lowercase()).map { it.value }.toList()
        val y = CHUNK.findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val p = x[i]
            val q = y[i]
            val c = if (p[0].isDigit() && q[0].isDigit()) {
                val n = p.trimStart('0').length.compareTo(q.trimStart('0').length)
                if (n != 0) n else p.trimStart('0').compareTo(q.trimStart('0'))
            } else p.compareTo(q)
            if (c != 0) return c
        }
        return x.size.compareTo(y.size)
    }
}
