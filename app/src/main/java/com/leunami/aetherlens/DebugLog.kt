package com.leunami.aetherlens

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log debug/crash untuk dikirim user ke pengembang.
 * Hanya kejadian kamera/LOG dan stack trace crash
 * terakhir. Tanpa nama perangkat, serial, atau data pribadi.
 */
object DebugLog {
    private const val MAX_LINES = 600
    @Volatile private var appContext: Context? = null
    private val lines = ArrayDeque<String>()
    private var installed = false

    @Synchronized
    fun install(context: Context) {
        appContext = context.applicationContext
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val text = "CRASH ${stamp()} thread=${thread.name}\n$sw"
                log(text)
                crashFile()?.writeText(text)
            } catch (e: Exception) {
            }
            previous?.uncaughtException(thread, error)
        }
        log("App opened, debug log active")
    }

    @Synchronized
    fun log(message: String) {
        for (part in message.lines()) {
            if (part.isBlank()) continue
            lines.addLast("${stamp()} $part")
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        try {
            logFile()?.writeText(lines.joinToString("\n") + "\n")
        } catch (e: Exception) {
        }
    }

    @Synchronized
    fun exportText(versionName: String): String {
        val crash = try {
            crashFile()?.takeIf { it.exists() }?.readText()
        } catch (e: Exception) {
            null
        }
        return buildString {
            appendLine("Aether Lens crash/debug log")
            appendLine("App version: $versionName")
            appendLine("Android SDK: ${Build.VERSION.SDK_INT}")
            appendLine("Device name and serial are not recorded")
            appendLine()
            appendLine("=== Last crash ===")
            appendLine(crash ?: "(no crash recorded)")
            appendLine()
            appendLine("=== Camera/LOG events ===")
            append(lines.joinToString("\n"))
            appendLine()
        }
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun logFile(): File? =
        appContext?.let { File(it.filesDir, "aether-lens-debug-log.txt") }

    private fun crashFile(): File? =
        appContext?.let { File(it.filesDir, "aether-lens-last-crash.txt") }
}
