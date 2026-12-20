-keep class is.xyz.mpv.** { *; }
-keep class org.videolan.libvlc.** { *; }
-keepattributes *Annotation*
-keepclassmembers class com.strembox.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.strembox.app.PlayerActivity$DeckBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# App classes: JS bridges + player glue stay untouched under R8
-keep class com.strembox.app.** { *; }
-keep class androidx.media3.** { *; }
-dontwarn is.xyz.mpv.**
-dontwarn org.videolan.libvlc.**
-keep class io.github.anilbeesetti.nextlib.** { *; }
