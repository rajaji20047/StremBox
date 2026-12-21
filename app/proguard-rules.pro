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

# FS (FSPlayer): native RegisterNatives/callbacks look Java names
# up verbatim. The AAR also ships consumer rules; keep ours too.
-keep class com.debugly.fsplayer.** { *; }
-dontwarn com.debugly.fsplayer.**
