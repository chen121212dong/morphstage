package io.github.morphstage.app.runtime

import com.google.gson.Gson
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

data class DiagnosticEntry(
    val timestamp: String,
    val level: LogLevel,
    val category: String,
    val message: String,
    val meta: Map<String, Any?> = emptyMap(),
)

/**
 * Zero-telemetry local rolling logger. Nothing in this class opens a network connection.
 */
class DiagnosticsLogger(
    private val diagnosticsDir: File,
    private val maxFileBytes: Long = 512 * 1024,
    private val maxRotatedFiles: Int = 5,
    private val maxMemoryEntries: Int = 300,
    val sanitizer: LogSanitizer = LogSanitizer(),
) {
    private val lock = Any()
    private val entries = ArrayDeque<DiagnosticEntry>()
    private val baseName = "app.log"
    private val gson = Gson()

    init {
        if (!diagnosticsDir.exists()) diagnosticsDir.mkdirs()
    }

    fun logFile(): File = File(diagnosticsDir, baseName)

    fun debug(category: String, message: String, meta: Map<String, Any?> = emptyMap()) =
        log(LogLevel.DEBUG, category, message, meta)

    fun info(category: String, message: String, meta: Map<String, Any?> = emptyMap()) =
        log(LogLevel.INFO, category, message, meta)

    fun warn(category: String, message: String, meta: Map<String, Any?> = emptyMap()) =
        log(LogLevel.WARN, category, message, meta)

    fun error(category: String, message: String, meta: Map<String, Any?> = emptyMap()) =
        log(LogLevel.ERROR, category, message, meta)

    fun log(level: LogLevel, category: String, message: String, meta: Map<String, Any?> = emptyMap()) {
        val entry = DiagnosticEntry(
            timestamp = isoNow(),
            level = level,
            category = sanitizer.sanitize(category),
            message = sanitizer.sanitize(message),
            meta = sanitizer.sanitizeMap(meta),
        )
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > maxMemoryEntries) entries.removeFirst()
            appendToDisk(entry)
        }
    }

    fun recent(limit: Int = 100): List<DiagnosticEntry> = synchronized(lock) {
        entries.toList().takeLast(limit.coerceAtLeast(1))
    }

    fun readDiskLines(limit: Int = 500): List<String> {
        val file = logFile()
        if (!file.exists()) return emptyList()
        return runCatching { file.readLines().takeLast(limit) }.getOrDefault(emptyList())
    }

    fun snapshotJson(limit: Int = 100): String {
        val sb = StringBuilder()
        sb.append("{\"zeroTelemetry\":true,\"recentLogs\":[")
        recent(limit).forEachIndexed { index, e ->
            if (index > 0) sb.append(',')
            sb.append("{\"timestamp\":\"").append(escape(e.timestamp))
                .append("\",\"level\":\"").append(e.level.name.lowercase(Locale.ROOT))
                .append("\",\"category\":\"").append(escape(e.category))
                .append("\",\"message\":\"").append(escape(e.message)).append("\"")
                .append(",\"meta\":").append(gson.toJson(e.meta)).append("}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendToDisk(entry: DiagnosticEntry) {
        runCatching {
            val file = logFile()
            if (file.exists() && file.length() + 200 > maxFileBytes) rotate()
            val line = buildString {
                append("{\"timestamp\":\"").append(escape(entry.timestamp))
                append("\",\"level\":\"").append(entry.level.name.lowercase(Locale.ROOT))
                append("\",\"category\":\"").append(escape(entry.category))
                append("\",\"message\":\"").append(escape(entry.message)).append("\"")
                append(",\"meta\":").append(gson.toJson(entry.meta)).append("}\n")
            }
            file.appendText(line)
        }
    }

    private fun rotate() {
        val file = logFile()
        for (i in maxRotatedFiles - 1 downTo 1) {
            val src = File(diagnosticsDir, "$baseName.$i")
            val dst = File(diagnosticsDir, "$baseName.${i + 1}")
            if (src.exists()) {
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            }
        }
        val first = File(diagnosticsDir, "$baseName.1")
        if (first.exists()) first.delete()
        if (file.exists()) file.renameTo(first)
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
}
