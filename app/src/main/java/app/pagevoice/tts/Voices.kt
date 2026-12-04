package app.pagevoice.tts

data class VoiceInfo(
    val id: String,
    val name: String,
    val gender: String,
    val accent: String,
    val bundled: Boolean,
    val approxMb: Int,
)

/** Voices the app knows about. Packs are built by scripts/fetch_assets.py. */
object Voices {
    val all = listOf(
        VoiceInfo("amy", "Amy", "Female", "US English", bundled = true, approxMb = 19),
        VoiceInfo("ryan", "Ryan", "Male", "US English", bundled = true, approxMb = 19),
        VoiceInfo("lessac", "Lessac", "Female", "US English", bundled = false, approxMb = 19),
        VoiceInfo("alan", "Alan", "Male", "British English", bundled = false, approxMb = 19),
    )

    fun byId(id: String): VoiceInfo = all.firstOrNull { it.id == id } ?: all.first()
}
