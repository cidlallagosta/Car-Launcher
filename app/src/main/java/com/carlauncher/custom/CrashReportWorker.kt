package com.carlauncher.custom

import android.content.Context
import android.os.Build
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class CrashReportWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    companion object {
        const val KEY_ERROR_HASH = "error_hash"
        const val KEY_ERROR_TITLE = "error_title"
        const val KEY_STACK_TRACE = "stack_trace"
        const val KEY_ERROR_SOURCE = "error_source"
    }

    override fun doWork(): Result {
        val hash = inputData.getString(KEY_ERROR_HASH).orEmpty()
        val rawTitle = inputData.getString(KEY_ERROR_TITLE).orEmpty().ifBlank { "Error inesperado" }
        val stackTrace = inputData.getString(KEY_STACK_TRACE).orEmpty()
        val source = inputData.getString(KEY_ERROR_SOURCE).orEmpty().ifBlank { "UncaughtException" }

        if (hash.isNotBlank() && CrashReportManager.isHashAlreadyReported(applicationContext, hash)) {
            return Result.success()
        }

        val token = BuildConfig.GITHUB_AUTO_FIX_TOKEN.trim()
        val repoSlug = BuildConfig.GITHUB_REPO_SLUG.trim()
        if (token.isEmpty() || !CrashReportManager.isValidRepoSlug(repoSlug)) {
            // Missing token or invalid repo slug — avoid retrying endlessly
            return Result.failure()
        }

        val isoTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

        val issueBody = buildString {
            append("### Informe automático de fallo ($source)\n\n")
            append("- **Versión de la app:** ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n")
            append("- **Paquete:** ${BuildConfig.APPLICATION_ID}\n")
            append("- **Dispositivo:** ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})\n")
            append("- **Fecha (UTC):** $isoTime\n")
            append("- **Huella (dedup):** `$hash`\n\n")
            append("#### Stack Trace\n")
            append("```text\n")
            append(stackTrace)
            append("\n```\n")
        }

        val payload = JSONObject().apply {
            put("title", "[Auto-Fix] $rawTitle (v${BuildConfig.VERSION_NAME})".take(120))
            put("body", issueBody)
            put("labels", JSONArray().put("auto-fix"))
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.github.com/repos/$repoSlug/issues")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "CarLauncher-AutoFix/${BuildConfig.VERSION_NAME}")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
            }

            val code = conn.responseCode
            when (code) {
                in 200..299 -> {
                    CrashReportManager.markHashReported(applicationContext, hash)
                    Result.success()
                }
                in 500..599, 429 -> Result.retry()
                else -> Result.failure()
            }
        } catch (_: Exception) {
            Result.retry()
        } finally {
            conn?.disconnect()
        }
    }
}
