package com.carlauncher.custom

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import kotlin.system.exitProcess

object CrashReportManager {

    private const val PREFS_NAME = "car_launcher_crash_guard"
    private const val KEY_BOOT_CRASH_COUNT = "boot_crash_count"
    private const val KEY_LAST_ERROR_TITLE = "last_error_title"
    private const val KEY_LAST_STACK_TRACE = "last_stack_trace"
    private const val KEY_LAST_ERROR_HASH = "last_error_hash"
    private const val KEY_LAST_ERROR_SOURCE = "last_error_source"
    private const val KEY_REPORTED_HASHES = "reported_hashes"
    private const val KEY_LAST_EXIT_TS = "last_reported_exit_ts"
    private const val KEY_SAFE_MODE_ACTIVE = "safe_mode_active"

    private const val BOOT_CRASH_THRESHOLD = 2
    private const val MAX_STACK_TRACE_LEN = 12000

    private val SAFE_REPO_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        val appContext = context.applicationContext
        installed = true

        val isSafeModeProcess =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                android.app.Application.getProcessName().endsWith(":safemode")

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                handleUncaughtCrash(appContext, thread.name, throwable)
            } catch (_: Throwable) {
                // Avoid recursive crash handling
            } finally {
                if (defaultHandler != null && !shouldEnterSafeMode(appContext)) {
                    defaultHandler.uncaughtException(thread, throwable)
                } else {
                    Process.killProcess(Process.myPid())
                    exitProcess(1)
                }
            }
        }

        if (isSafeModeProcess) return

        // Detect repeated crashes on startup / boot loop
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bootCount = prefs.getInt(KEY_BOOT_CRASH_COUNT, 0) + 1
        prefs.edit().putInt(KEY_BOOT_CRASH_COUNT, bootCount).apply()
        if (bootCount >= BOOT_CRASH_THRESHOLD) {
            prefs.edit().putBoolean(KEY_SAFE_MODE_ACTIVE, true).apply()
        }

        // Inspect abrupt process exits (Android 11+)
        inspectHistoricalProcessExits(appContext)
    }

    fun markHealthyLaunch(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_BOOT_CRASH_COUNT, 0)
            .putBoolean(KEY_SAFE_MODE_ACTIVE, false)
            .apply()
    }

    fun shouldEnterSafeMode(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_SAFE_MODE_ACTIVE, false) ||
            prefs.getInt(KEY_BOOT_CRASH_COUNT, 0) >= BOOT_CRASH_THRESHOLD
    }

    fun clearSafeModeAndReset(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_BOOT_CRASH_COUNT, 0)
            .putBoolean(KEY_SAFE_MODE_ACTIVE, false)
            .apply()
    }

    fun getLastErrorTitle(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_ERROR_TITLE, "Error sin detalles").orEmpty()
    }

    fun getLastStackTrace(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_STACK_TRACE, "No hay traza de error guardada.").orEmpty()
    }

    fun getLastErrorHash(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_ERROR_HASH, "").orEmpty()
    }

    fun isHashAlreadyReported(context: Context, hash: String): Boolean {
        if (hash.isBlank()) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val reported = prefs.getStringSet(KEY_REPORTED_HASHES, emptySet()) ?: emptySet()
        return reported.contains(hash)
    }

    fun markHashReported(context: Context, hash: String) {
        if (hash.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = (prefs.getStringSet(KEY_REPORTED_HASHES, emptySet()) ?: emptySet()).toMutableSet()
        next.add(hash)
        // Keep set bounded
        val bounded = if (next.size > 40) next.toList().takeLast(40).toSet() else next
        prefs.edit().putStringSet(KEY_REPORTED_HASHES, bounded).apply()
    }

    fun isValidRepoSlug(slug: String): Boolean = SAFE_REPO_REGEX.matches(slug.trim())

    fun enqueueLastReportNow(context: Context, force: Boolean = false): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hash = prefs.getString(KEY_LAST_ERROR_HASH, "").orEmpty()
        val title = prefs.getString(KEY_LAST_ERROR_TITLE, "").orEmpty()
        val trace = prefs.getString(KEY_LAST_STACK_TRACE, "").orEmpty()
        val source = prefs.getString(KEY_LAST_ERROR_SOURCE, "UncaughtException").orEmpty()
        if (hash.isBlank() || trace.isBlank()) return false
        if (!force && isHashAlreadyReported(appContext, hash)) return false

        scheduleUploadWorker(appContext, hash, title, trace, source)
        return true
    }

    private fun handleUncaughtCrash(context: Context, threadName: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rawTrace = redactSecrets(sw.toString()).take(MAX_STACK_TRACE_LEN)
        val title = "${throwable.javaClass.simpleName}: ${throwable.message ?: "crash"}"
            .replace(Regex("[\\r\\n]+"), " ")
            .take(110)
        val signature = "${throwable.javaClass.name}|${throwable.stackTrace.firstOrNull()?.toString().orEmpty()}"
        val hash = sha256(signature)

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nextCount = prefs.getInt(KEY_BOOT_CRASH_COUNT, 0) + 1
        prefs.edit()
            .putString(KEY_LAST_ERROR_TITLE, title)
            .putString(KEY_LAST_STACK_TRACE, "Thread: $threadName\n$rawTrace")
            .putString(KEY_LAST_ERROR_HASH, hash)
            .putString(KEY_LAST_ERROR_SOURCE, "UncaughtException")
            .putInt(KEY_BOOT_CRASH_COUNT, nextCount)
            .putBoolean(KEY_SAFE_MODE_ACTIVE, nextCount >= BOOT_CRASH_THRESHOLD)
            .commit()

        if (!isHashAlreadyReported(context, hash)) {
            scheduleUploadWorker(context, hash, title, "Thread: $threadName\n$rawTrace", "UncaughtException")
        }

        if (nextCount >= BOOT_CRASH_THRESHOLD) {
            val safeIntent = Intent(context, SafeModeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            runCatching { context.startActivity(safeIntent) }
        }
    }

    private fun inspectHistoricalProcessExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastHandledTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)

            val abruptExit = exits.firstOrNull { info ->
                info.timestamp > lastHandledTs && (
                    info.reason == ApplicationExitInfo.REASON_CRASH ||
                        info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        info.reason == ApplicationExitInfo.REASON_ANR ||
                        info.reason == ApplicationExitInfo.REASON_UNKNOWN
                    )
            } ?: return

            val reasonLabel = when (abruptExit.reason) {
                ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "REASON_ANR"
                else -> "ABRUPT_PROCESS_EXIT (${abruptExit.reason})"
            }

            val traceStream = runCatching {
                abruptExit.traceInputStream?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()

            val detail = buildString {
                append("Process: ${abruptExit.processName}\n")
                append("Reason: $reasonLabel\n")
                append("Description: ${abruptExit.description ?: "N/A"}\n")
                append("Status: ${abruptExit.status}\n")
                append("Timestamp: ${abruptExit.timestamp}\n")
                if (traceStream.isNotBlank()) {
                    append("\n--- Trace ---\n")
                    append(redactSecrets(traceStream).take(MAX_STACK_TRACE_LEN - 500))
                }
            }

            val title = "AbruptProcessExit: $reasonLabel (${abruptExit.description ?: abruptExit.processName})"
                .replace(Regex("[\\r\\n]+"), " ")
                .take(110)
            val hash = sha256("$reasonLabel|${abruptExit.description.orEmpty()}|exit")

            prefs.edit()
                .putLong(KEY_LAST_EXIT_TS, abruptExit.timestamp)
                .putString(KEY_LAST_ERROR_TITLE, title)
                .putString(KEY_LAST_STACK_TRACE, detail)
                .putString(KEY_LAST_ERROR_HASH, hash)
                .putString(KEY_LAST_ERROR_SOURCE, "AbruptProcessExit")
                .apply()

            if (!isHashAlreadyReported(context, hash)) {
                scheduleUploadWorker(context, hash, title, detail, "AbruptProcessExit")
            }
        } catch (_: Throwable) {
            // Historical exit inspection is best-effort
        }
    }

    private fun scheduleUploadWorker(
        context: Context,
        hash: String,
        title: String,
        stackTrace: String,
        source: String
    ) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        // Keep WorkManager Data safely under 10KB limit
        val clippedTrace = stackTrace.take(7000)
        val inputData = Data.Builder()
            .putString(CrashReportWorker.KEY_ERROR_HASH, hash)
            .putString(CrashReportWorker.KEY_ERROR_TITLE, title)
            .putString(CrashReportWorker.KEY_STACK_TRACE, clippedTrace)
            .putString(CrashReportWorker.KEY_ERROR_SOURCE, source)
            .build()

        val request = OneTimeWorkRequestBuilder<CrashReportWorker>()
            .setConstraints(constraints)
            .setInputData(inputData)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            "github_crash_report_$hash",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun redactSecrets(input: String): String {
        val token = BuildConfig.GITHUB_AUTO_FIX_TOKEN
        return if (token.isNotBlank() && token.length >= 6) {
            input.replace(token, "[REDACTED]")
        } else {
            input
        }
    }

    private fun sha256(value: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
    }
}
