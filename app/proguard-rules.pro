-keepattributes *Annotation*
-keepclassmembers class com.strembox.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.strembox.app.PlayerActivity$DeckBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# App classes: JS bridges + player glue stay untouched under R8
-keep class com.strembox.app.** { *; }

# MPV (Stremio libmpv fork): JNI names look Java names up
# verbatim.
-keep class dev.jdtech.mpv.** { *; }
-dontwarn dev.jdtech.mpv.**

# Built-in P2P/torrent engine (libtorrent4j JNI bindings)
-keep class org.libtorrent4j.** { *; }
-dontwarn org.libtorrent4j.**

# CS3: plugin dex host classes ko naam se dhoondhta hai.
-keep class com.lagradost.** { *; }
-dontwarn com.lagradost.**
-dontwarn org.mozilla.**
-dontwarn com.github.Blatzar.**
-dontwarn com.google.re2j.**

# CS3 plugin dex runtime par host ki kotlin stdlib use karta hai;
# R8 obfuscate/strip kare to Function0 resolution fail hota hai.
-keep class kotlin.** { *; }
-keep interface kotlin.** { *; }
-dontwarn kotlin.**
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

# CS3 plugin dex host ki saari shared libs ko asal naam se
# dhoondhta hai (okhttp, jsoup, gson, ktor...). R8 inhe
# obfuscate/strip kare to install par hi
# NoClassDefFoundError / Failed resolution aata hai.
# Isliye plugin-visible har library keep hai.
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-keep interface okio.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class io.ktor.** { *; }
-keep interface io.ktor.** { *; }
-keep class dev.whyoleg.** { *; }
-keep interface dev.whyoleg.** { *; }
-keep class com.fleeksoft.** { *; }
-keep class org.schabi.newpipe.** { *; }
-keep class retrofit2.** { *; }
-keep interface retrofit2.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class me.xdrop.** { *; }
-keep class com.uwetrottmann.** { *; }
-keep class org.conscrypt.** { *; }
-keep class kotlinx.** { *; }
-keep interface kotlinx.** { *; }
-keep class androidx.** { *; }
-keep interface androidx.** { *; }
# Plugin UI classes extend Material widgets and look them up
# by name at runtime. Keeping only bottomsheet shrank the
# rest of Material (switches, buttons, text fields, dialogs)
# that plugin settings screens build with, so those screens
# failed resolution and never opened (KING 2026-12-26).
# Plugin-visible library: keep all of Material, like the
# other shared libs above.
-keep class com.google.android.material.** { *; }
-keep interface com.google.android.material.** { *; }
-dontwarn com.google.android.material.**
-keep class org.jetbrains.annotations.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.**
-dontwarn com.google.gson.**
-dontwarn com.fasterxml.jackson.**
-dontwarn io.ktor.**
-dontwarn dev.whyoleg.**
-dontwarn com.fleeksoft.**
-dontwarn org.schabi.newpipe.**
-dontwarn retrofit2.**
-dontwarn me.xdrop.**
-dontwarn com.uwetrottmann.**
-dontwarn org.conscrypt.**
-dontwarn kotlinx.**
-dontwarn androidx.**

# NextLib (Exo FFmpeg decoders): JNI names look Java names
# up verbatim, same as MPV above.
-keep class io.github.anilbeesetti.** { *; }
-dontwarn io.github.anilbeesetti.**
