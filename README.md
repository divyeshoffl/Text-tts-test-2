# PageVoice

Offline reader that reads books and documents aloud with on-device voices (sherpa-onnx + Piper).
Reading never uses the network. The only network use is downloading the two optional voices.

## Supported files
| Format | Notes |
|---|---|
| EPUB (2 and 3) | Chapters from the book's table of contents. DRM-protected books can't be read. |
| PDF | Uses the PDF's bookmarks as chapters, otherwise "Chapter N" headings, otherwise 10-page parts. Removes running headers, footers and page numbers. Scanned pages are read with offline OCR, page by page (mixed PDFs work). Password-protected PDFs aren't supported. |
| Photos of pages (JPG, PNG, WebP, HEIC) | Offline OCR. Pick several photos at once to make one book, ordered by file name (camera photos are named by time). Works best flat, well lit and in focus. TIFF isn't supported. |
| Word .docx | Heading styles become chapters. Footnotes, comments and deleted tracked changes are skipped. |
| Word .doc (97-2003) | Chapters found from "Chapter N" style lines. Word 6/95 and password-protected files aren't supported. |
| OpenDocument .odt | Headings become chapters. Footnotes and comments skipped. |
| RTF | Any code page; headers, footers and footnotes skipped. |
| TXT | Any common encoding. Re-joins hard-wrapped lines; strips Project Gutenberg licence text. |
| Markdown .md | Headings become chapters; links, images, code blocks and formatting marks aren't read. |
| HTML | Saved web pages; h1/h2 become chapters. |
| FB2 / .fb2.zip | FictionBook, including Cyrillic encodings. |

Files can be added with the + button (several at once), with "Open with" from a file manager, or
shared to PageVoice from another app (shared text works too). Each file is converted once into plain
text when imported; the original isn't kept by the app, which saves storage.
Not supported: Kindle MOBI/AZW3, DRM or password-protected files, comics.

## Text recognition (OCR)
Tesseract 5 via Tesseract4Android (Apache 2.0) with the "fast" English model (4 MB). Each page image is
first cleaned (lighting evened out, small photos enlarged), which lifted accuracy on a badly lit, blurry
test photo from 67% to 88% of words; clean scans read at about 99.5%. On a budget phone expect roughly
3-10 seconds per page. Long imports keep running with the screen off and show progress in a notification
with a Cancel button. More OCR languages are added by shipping more `tessdata/<lang>.traineddata` files
(Tamil: `tam`).

## Test build 2
This build installs as a separate app called "PageVoice 2" (app ID `app.pagevoice.test2`), so it can sit
next to test build 1 on the same phone. Books and settings are not shared between the two.

## Get the APK (no Android Studio needed)
1. Create a free GitHub account and a **public** repository (public so the app can download optional voices).
2. Upload this whole folder, including the hidden `.github` folder. Easiest is git:
   ```
   git init && git add -A && git commit -m "PageVoice"
   git branch -M main
   git remote add origin https://github.com/<you>/<repo>.git
   git push -u origin main
   ```
3. Open the repo's **Actions** tab. The "Build APK" workflow starts by itself (about 10 minutes).
4. When it finishes, open the run and download the **PageVoice-apk** artifact (a zip).
5. Install on your phone: `app-arm64-v8a-release.apk` for almost every modern phone,
   `app-armeabi-v7a-release.apk` for older 32-bit phones. Allow "install unknown apps" when asked.

If the build fails, copy the red error lines from the Actions log and send them back.

## Android Studio instead
Run `pip install onnxruntime onnx numpy` then `python scripts/fetch_assets.py` once, open the folder in
Android Studio (Gradle 8.9, JDK 17) and build. Set the environment variable `VOICE_BASE_URL` to where the
voice zips in `dist/voices/` are hosted if you want the in-app download to work.

## Voices
Bundled: Amy (female), Ryan (male). Optional downloads: Lessac (female), Alan (male, British).
Models are int8-quantised Piper voices (about 19 MB each).

## Licences (check before sharing the APK publicly)
* sherpa-onnx, PdfBox-Android and Tesseract4Android/Tesseract: Apache 2.0. Piper voice files: each voice has its own dataset licence (see its model card).
* espeak-ng (used to turn text into phonemes) is GPL-3.0. Fine for personal use; publishing the app
  publicly would require complying with the GPL.

## Layout
* `formats/` one reader per file type plus format detection, `ocr/` text recognition, `epub/` EPUB 2/3 parser and library, `text/` sentence splitting, `tts/` engine and voice store,
  `player/` playback pipeline and background service, `ui/` Compose screens.
