# Keep AndroidBridge JS interface methods
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
# Keep WorkManager Worker constructors
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
