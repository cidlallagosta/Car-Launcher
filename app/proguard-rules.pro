# Keep AndroidBridge JS interface methods
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
