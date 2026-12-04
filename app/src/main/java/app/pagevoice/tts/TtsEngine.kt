package app.pagevoice.tts

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/** Thin, thread-safe wrapper around sherpa-onnx. One voice loaded at a time (keeps RAM low). */
class TtsEngine(private val ctx: Context, private val store: VoiceStore) {
    private var tts: OfflineTts? = null
    private var loadedId: String? = null

    @Synchronized
    fun load(v: VoiceInfo) {
        if (loadedId == v.id && tts != null) return
        tts?.free()
        tts = null
        loadedId = null
        store.ensureEspeak()

        val model: String
        val tokens: String
        if (v.bundled) {
            model = "voices/${v.id}/model.onnx"
            tokens = "voices/${v.id}/tokens.txt"
        } else {
            val d = store.dir(v)
            model = File(d, "model.onnx").absolutePath
            tokens = File(d, "tokens.txt").absolutePath
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val cfg = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = model,
                    tokens = tokens,
                    dataDir = store.espeakDir.absolutePath,
                ),
                numThreads = if (cores >= 6) 3 else if (cores >= 4) 2 else 1,
                provider = "cpu",
            ),
            maxNumSentences = 1,
        )
        tts = OfflineTts(if (v.bundled) ctx.assets else null, cfg)
        loadedId = v.id
    }

    @Synchronized
    fun sampleRate(): Int = tts?.sampleRate() ?: 16000

    /** Speaks one sentence. [speed] > 1 is faster. */
    @Synchronized
    fun synth(text: String, speed: Float): FloatArray {
        val t = tts ?: throw IllegalStateException("No voice loaded")
        return t.generate(text, 0, speed).samples
    }

    @Synchronized
    fun release() {
        tts?.free()
        tts = null
        loadedId = null
    }
}
