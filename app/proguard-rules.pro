# sherpa-onnx is called from native code by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.google.re2j.**
-dontwarn org.jspecify.annotations.**

# PdfBox-Android loads fonts and encodings by name.
-keep class com.tom_roush.** { *; }
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**

# Tesseract calls back into these classes from native code.
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
