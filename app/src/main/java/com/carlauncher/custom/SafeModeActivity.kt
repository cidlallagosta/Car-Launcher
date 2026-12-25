package com.carlauncher.custom

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class SafeModeActivity : AppCompatActivity() {

    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B101B"))
            setPadding(48, 36, 48, 36)
        }

        val title = TextView(this).apply {
            text = "Modo Seguro — Recuperación de Car Launcher"
            setTextColor(Color.WHITE)
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Se detectaron fallos repetidos al iniciar (v${BuildConfig.VERSION_NAME}). El informe técnico se programó automáticamente con WorkManager para enviarse a GitHub."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setPadding(0, 12, 0, 16)
        }
        root.addView(subtitle)

        statusView = TextView(this).apply {
            text = "Último error: ${CrashReportManager.getLastErrorTitle(this@SafeModeActivity)}"
            setTextColor(Color.parseColor("#7DD3FC"))
            textSize = 12f
            setPadding(0, 0, 0, 12)
        }
        root.addView(statusView)

        val traceBox = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(20, 16, 20, 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val traceText = TextView(this).apply {
            text = CrashReportManager.getLastStackTrace(this@SafeModeActivity)
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        traceBox.addView(traceText)
        root.addView(traceBox)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 20, 0, 0)
        }

        fun makeBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(bgHex))
                setPadding(24, 14, 24, 14)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { setMargins(8, 0, 8, 0) }
                setOnClickListener { onClick() }
            }
        }

        actions.addView(makeBtn("Reintentar inicio", "#2563EB") {
            CrashReportManager.clearSafeModeAndReset(this)
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
            finish()
        })

        actions.addView(makeBtn("Enviar informe", "#0F766E") {
            val queued = CrashReportManager.enqueueLastReportNow(this, force = true)
            statusView.text = if (queued) {
                "Informe encolado en WorkManager (se enviará al haber conexión)."
            } else {
                "No hay ningún error pendiente registrado."
            }
        })

        actions.addView(makeBtn("Buscar actualización", "#4F46E5") {
            statusView.text = "Comprobando GitHub Releases…"
            GitHubUpdateManager.checkLatestRelease { res ->
                if (res.available) {
                    statusView.text = "Nueva versión ${res.latestTag} encontrada. Descargando…"
                    GitHubUpdateManager.downloadAndInstallApk(
                        this,
                        res.apkUrl,
                        onStatus = { msg -> statusView.text = msg },
                        onError = { err -> statusView.text = "Error: $err" }
                    )
                } else {
                    statusView.text = res.error?.let { "Sin actualización ($it)" }
                        ?: "Ya tienes la última versión instalada."
                }
            }
        })

        actions.addView(makeBtn("Copiar traza", "#334155") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(
                ClipData.newPlainText("CarLauncher Error", CrashReportManager.getLastStackTrace(this))
            )
            Toast.makeText(this, "Error copiado", Toast.LENGTH_SHORT).show()
        })

        actions.addView(makeBtn("Ajustes Android", "#1E293B") {
            runCatching {
                startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        })

        root.addView(actions)
        setContentView(root)
    }
}
