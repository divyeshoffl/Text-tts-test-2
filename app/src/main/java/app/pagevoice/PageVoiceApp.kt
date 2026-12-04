package app.pagevoice

import android.app.Application
import app.pagevoice.player.ReaderController

class PageVoiceApp : Application() {
    val controller: ReaderController by lazy { ReaderController(this) }

    override fun onCreate() {
        super.onCreate()
        // PDF library reads its font data from the APK's assets.
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(applicationContext)
    }
}
