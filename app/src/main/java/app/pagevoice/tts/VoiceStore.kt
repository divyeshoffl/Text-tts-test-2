package app.pagevoice.tts

import android.content.Context
import app.pagevoice.BuildConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Where voices live on disk, and how optional ones are downloaded. */
class VoiceStore(private val ctx: Context) {
    val espeakDir: File get() = File(ctx.filesDir, "espeak-ng-data")

    fun dir(v: VoiceInfo) = File(ctx.filesDir, "voices/${v.id}")

    fun isInstalled(v: VoiceInfo) = v.bundled || File(dir(v), "model.onnx").exists()

    fun installedIds(): Set<String> = Voices.all.filter { isInstalled(it) }.map { it.id }.toSet()

    /** espeak-ng needs real files, so the small shared data folder is copied out of the APK once. */
    @Synchronized
    fun ensureEspeak() {
        val marker = File(espeakDir, ".ready-v1")
        if (marker.exists()) return
        espeakDir.deleteRecursively()
        copyAssetDir("espeak-ng-data", espeakDir)
        marker.writeText("ok")
    }

    private fun copyAssetDir(assetPath: String, dest: File) {
        val children = ctx.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            ctx.assets.open(assetPath).use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
        } else {
            dest.mkdirs()
            for (c in children) copyAssetDir("$assetPath/$c", File(dest, c))
        }
    }

    fun delete(v: VoiceInfo) {
        if (!v.bundled) dir(v).deleteRecursively()
    }

    fun download(v: VoiceInfo, onProgress: (Float) -> Unit) {
        val base = BuildConfig.VOICE_BASE_URL
        if (base.isBlank()) throw IOException("This build has no voice download address configured.")
        val part = File(ctx.cacheDir, "${v.id}.zip.part")
        val conn = URL("$base/${v.id}.zip").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            if (conn.responseCode != 200) throw IOException("Download failed (HTTP ${conn.responseCode}).")
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total * 0.95f)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        val staging = File(ctx.filesDir, "voices/${v.id}.tmp")
        staging.deleteRecursively()
        staging.mkdirs()
        ZipInputStream(part.inputStream()).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val name = e.name.substringAfterLast('/')
                if (name == "model.onnx" || name == "tokens.txt") {
                    File(staging, name).outputStream().use { z.copyTo(it) }
                }
                e = z.nextEntry
            }
        }
        part.delete()
        if (!File(staging, "model.onnx").exists() || !File(staging, "tokens.txt").exists()) {
            staging.deleteRecursively()
            throw IOException("The voice package is incomplete.")
        }
        val dest = dir(v)
        dest.deleteRecursively()
        if (!staging.renameTo(dest)) throw IOException("Could not save the voice.")
        onProgress(1f)
    }
}
