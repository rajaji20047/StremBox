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

# CS3: plugin dex host classes ko naam se dhoondhta hai.
-keep class com.lagradost.** { *; }
-dontwarn com.lagradost.**
-dontwarn org.mozilla.**
-dontwarn com.github.Blatzar.**
-dontwarn com.google.re2j.**
