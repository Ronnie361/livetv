# Keep app classes invoked via XML or reflection minimal
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class is.live.tv.data.model.** { *; }
-keep class is.live.tv.player.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
