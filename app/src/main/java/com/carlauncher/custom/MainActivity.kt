package com.carlauncher.custom

// Sistema Auto-Fix verificado en Car-Launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity(), LocationListener {

    private lateinit var webView: WebView
    private var currentSpeedKmh: Float = 0f
    private val mainHandler = Handler(Looper.getMainLooper())
    private val healthyLaunchRunnable = Runnable {
        CrashReportManager.markHealthyLaunch(this)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // If repeated startup crashes were detected, open recovery Safe Mode instead of looping
        if (CrashReportManager.shouldEnterSafeMode(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            })
            finish()
            return
        }

        // Keep car head-unit display awake & immersive fullscreen
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        // Prevent hardware Back key from exiting the Home Launcher
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                }
            }
        })

        webView = WebView(this)
        setContentView(webView)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        initGpsSpeedListener()

        // Mark startup as healthy once running stably for 10 seconds
        mainHandler.postDelayed(healthyLaunchRunnable, 10_000L)

        // Check GitHub Releases for a newer APK in the background
        checkForUpdates(interactive = false)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(healthyLaunchRunnable)
        super.onDestroy()
    }

    private fun checkForUpdates(interactive: Boolean) {
        GitHubUpdateManager.checkLatestRelease { result ->
            if (isFinishing || isDestroyed) return@checkLatestRelease
            if (result.available) {
                if (interactive) {
                    showUpdateDialog(result)
                }
            } else if (interactive) {
                val msg = result.error?.let { "No se pudo comprobar: $it" }
                    ?: "Ya tienes la última versión (${BuildConfig.VERSION_NAME})."
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showUpdateDialog(result: UpdateCheckResult) {
        val message = buildString {
            append("Versión actual: ${BuildConfig.VERSION_NAME}\n")
            append("Nueva versión: ${result.latestTag}")
            if (result.releaseNotes.isNotBlank()) {
                append("\n\n${result.releaseNotes}")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Actualización disponible")
            .setMessage(message)
            .setPositiveButton("Descargar e instalar") { _, _ ->
                GitHubUpdateManager.downloadAndInstallApk(
                    this,
                    result.apkUrl,
                    onStatus = { s -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show() },
                    onError = { err -> Toast.makeText(this, "Error: $err", Toast.LENGTH_LONG).show() }
                )
            }
            .setNegativeButton("Más tarde", null)
            .show()
    }

    private fun initGpsSpeedListener() {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                101
            )
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 600L, 1f, this)
        }
    }

    override fun onLocationChanged(location: Location) {
        if (location.hasSpeed()) {
            currentSpeedKmh = location.speed * 3.6f
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun launchApp(packageName: String) {
            runOnUiThread {
                val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                } else {
                    val marketIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=$packageName")
                    )
                    marketIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(marketIntent) }
                }
            }
        }

        @JavascriptInterface
        fun getInstalledAppsJson(): String {
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = packageManager.queryIntentActivities(mainIntent, 0)
            val arr = JSONArray()
            for (resolve in apps) {
                val pkgName = resolve.activityInfo.packageName
                if (pkgName == packageName) continue
                val label = resolve.loadLabel(packageManager).toString()
                val obj = JSONObject()
                obj.put("name", label)
                obj.put("packageName", pkgName)
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun adjustVolume(delta: Int) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dir = if (delta >= 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        }

        @JavascriptInterface
        fun openSystemSettings() {
            startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        @JavascriptInterface
        fun getSpeedKmh(): Float = currentSpeedKmh

        @JavascriptInterface
        fun getBatteryLevel(): Int {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }

        @JavascriptInterface
        fun getDeviceModel(): String = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE})"

        @JavascriptInterface
        fun getPendingUpdateJson(): String = GitHubUpdateManager.getCachedResultJson()

        @JavascriptInterface
        fun checkForUpdate() {
            runOnUiThread { checkForUpdates(interactive = true) }
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate() {
            val cached = GitHubUpdateManager.getCachedResult()
            if (cached.available && cached.apkUrl.isNotBlank()) {
                GitHubUpdateManager.downloadAndInstallApk(
                    this@MainActivity,
                    cached.apkUrl,
                    onStatus = { s -> runOnUiThread { Toast.makeText(this@MainActivity, s, Toast.LENGTH_SHORT).show() } },
                    onError = { err -> runOnUiThread { Toast.makeText(this@MainActivity, "Error: $err", Toast.LENGTH_LONG).show() } }
                )
            } else {
                runOnUiThread { checkForUpdates(interactive = true) }
            }
        }

        @JavascriptInterface
        fun openSafeMode() {
            runOnUiThread {
                startActivity(Intent(this@MainActivity, SafeModeActivity::class.java))
            }
        }

        @JavascriptInterface
        fun triggerCrashReportSync(): Boolean =
            CrashReportManager.enqueueLastReportNow(this@MainActivity, force = false)

        @JavascriptInterface
        fun getNavigationAlertJson(): String {
            // Connect a NotificationListenerService to populate real Google Maps / Waze alerts
            return "{\"type\":\"none\",\"distanceM\":0,\"sourceApp\":\"\"}"
        }
    }
}
