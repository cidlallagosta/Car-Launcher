package com.carlauncher.custom

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class UpdateCheckResult(
    val available: Boolean,
    val latestTag: String = "",
    val releaseName: String = "",
    val releaseNotes: String = "",
    val apkUrl: String = "",
    val apkName: String = "app-debug.apk",
    val error: String? = null
)

object GitHubUpdateManager {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    @Volatile
    private var latestResult: UpdateCheckResult = UpdateCheckResult(available = false)

    fun getCachedResultJson(): String {
        val r = latestResult
        return JSONObject().apply {
            put("available", r.available)
            put("latestTag", r.latestTag)
            put("releaseName", r.releaseName)
            put("apkName", r.apkName)
            put("currentVersion", BuildConfig.VERSION_NAME)
            put("error", r.error ?: "")
        }.toString()
    }

    fun getCachedResult(): UpdateCheckResult = latestResult

    fun checkLatestRelease(onResult: (UpdateCheckResult) -> Unit) {
        executor.execute {
            val result = checkLatestReleaseSync()
            latestResult = result
            mainHandler.post { onResult(result) }
        }
    }

    private fun checkLatestReleaseSync(): UpdateCheckResult {
        val repoSlug = BuildConfig.GITHUB_REPO_SLUG.trim()
        if (!CrashReportManager.isValidRepoSlug(repoSlug)) {
            return UpdateCheckResult(available = false, error = "Repositorio GitHub no válido")
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.github.com/repos/$repoSlug/releases/latest")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "CarLauncher-Updater/${BuildConfig.VERSION_NAME}")
                val token = BuildConfig.GITHUB_AUTO_FIX_TOKEN.trim()
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }

            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                return UpdateCheckResult(
                    available = false,
                    error = "HTTP ${conn.responseCode}"
                )
            }

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim()
            val releaseName = json.optString("name", tagName)
            val releaseNotes = json.optString("body", "").take(600)

            val assets = json.optJSONArray("assets")
            var apkUrl = ""
            var apkName = "app-debug.apk"
            if (assets != null) {
                // Prioritize exact app-debug.apk asset, fallback to any .apk asset
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val dlUrl = asset.optString("browser_download_url", "")
                    if (name.equals("app-debug.apk", ignoreCase = true) && isAllowedHttpsUrl(dlUrl)) {
                        apkUrl = dlUrl
                        apkName = name
                        break
                    }
                    if (apkUrl.isEmpty() && name.endsWith(".apk", ignoreCase = true) && isAllowedHttpsUrl(dlUrl)) {
                        apkUrl = dlUrl
                        apkName = name
                    }
                }
            }

            val isNewer = isVersionNewer(tagName, BuildConfig.VERSION_NAME)
            UpdateCheckResult(
                available = isNewer && apkUrl.isNotEmpty(),
                latestTag = tagName,
                releaseName = releaseName,
                releaseNotes = releaseNotes,
                apkUrl = apkUrl,
                apkName = apkName
            )
        } catch (e: Exception) {
            UpdateCheckResult(available = false, error = e.message ?: "Error de red")
        } finally {
            conn?.disconnect()
        }
    }

    fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onStatus: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isAllowedHttpsUrl(apkUrl)) {
            mainHandler.post { onError("URL de descarga no permitida") }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            mainHandler.post {
                onStatus("Habilita 'Instalar apps desconocidas' para Car Launcher y vuelve a pulsar.")
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(permIntent) }
            }
            return
        }

        executor.execute {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "app-debug.apk")
            if (!outFile.canonicalPath.startsWith(updatesDir.canonicalPath + File.separator)) {
                mainHandler.post { onError("Ruta de descarga inválida") }
                return@execute
            }

            var currentUrl = apkUrl
            var redirects = 0
            var conn: HttpURLConnection? = null
            try {
                mainHandler.post { onStatus("Descargando app-debug.apk…") }

                while (redirects < 5) {
                    if (!isAllowedHttpsUrl(currentUrl)) {
                        mainHandler.post { onError("Redirección bloqueada") }
                        return@execute
                    }
                    conn?.disconnect()
                    conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "CarLauncher-Updater/${BuildConfig.VERSION_NAME}")
                    }
                    val code = conn.responseCode
                    if (code in 301..308) {
                        val location = conn.getHeaderField("Location").orEmpty()
                        if (location.isBlank()) throw IllegalStateException("Redirección vacía")
                        currentUrl = location
                        redirects++
                        continue
                    }
                    if (code != HttpURLConnection.HTTP_OK) {
                        throw IllegalStateException("Error HTTP $code")
                    }
                    break
                }

                if (redirects >= 5) {
                    throw IllegalStateException("Demasiadas redirecciones")
                }

                val activeConn = conn ?: throw IllegalStateException("Sin conexión")
                activeConn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                        }
                    }
                }

                if (!outFile.exists() || outFile.length() == 0L) {
                    throw IllegalStateException("El APK descargado está vacío")
                }

                mainHandler.post {
                    onStatus("Abriendo instalador de Android…")
                    val apkUri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        outFile
                    )
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(apkUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(installIntent)
                }
            } catch (e: Exception) {
                mainHandler.post { onError(e.message ?: "Error al descargar APK") }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun isAllowedHttpsUrl(raw: String): Boolean {
        return try {
            val uri = Uri.parse(raw)
            val host = uri.host?.lowercase().orEmpty()
            uri.scheme.equals("https", ignoreCase = true) && ALLOWED_HOSTS.contains(host)
        } catch (_: Exception) {
            false
        }
    }

    fun isVersionNewer(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteTag)
        val currentParts = parseVersionParts(currentVersion)
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        return cleaned.split(".")
            .mapNotNull { it.filter { ch -> ch.isDigit() }.toIntOrNull() }
            .ifEmpty { listOf(0) }
    }
}
