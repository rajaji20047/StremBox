-keep class is.xyz.mpv.** { *; }
-keep class tv.danmaku.ijk.** { *; }
-dontwarn tv.danmaku.ijk.**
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
