-keep class is.xyz.mpv.** { *; }
-keepattributes *Annotation*
-keepclassmembers class com.strembox.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.strembox.app.PlayerActivity$DeckBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# App classes: JS bridges + player glue stay untouched under R8
-keep class com.strembox.app.** { *; }
-dontwarn is.xyz.mpv.**

# DefaultRenderersFactory loads Jellyfin FFmpeg renderers by class name.
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn androidx.media3.decoder.ffmpeg.**

# EXN (NextLib) FFmpeg renderers + native methods.
-keep class io.github.anilbeesetti.nextlib.** { *; }
-dontwarn io.github.anilbeesetti.nextlib.**

# MPV2 (Stremio libmpv fork): JNI names look Java names up
# verbatim.
-keep class dev.jdtech.mpv.** { *; }
-dontwarn dev.jdtech.mpv.**

# CS3: plugin dex host classes ko naam se dhoondhta hai.
-keep class com.lagradost.** { *; }
-dontwarn com.lagradost.**
-dontwarn org.mozilla.**
-dontwarn com.github.Blatzar.**
