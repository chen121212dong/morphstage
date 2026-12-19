package io.github.morphstage.app.runtime

import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds a local diagnostics zip. It never reads home/user (OAuth/CLI credential stores)
 * and never reads the auth token. Extra files must be regular files directly inside diagnosticsDir.
 */
class DiagnosticsExporter(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class ExportLog(val name: String, val text: String)

    fun export(destinationZip: File, extraDiagnosticsFiles: List<File> = emptyList()): File {
        destinationZip.parentFile?.let { if (!it.exists()) it.mkdirs() }

        val candidates = linkedSetOf<File>()
        candidates.add(logger.logFile())
        candidates.add(File(partitions.diagnostics, "kernel.jsonl"))
        partitions.diagnostics.listFiles()
            ?.filter { it.name.startsWith("app.log.") || it.name.startsWith("kernel.jsonl.") }
            ?.sortedBy { it.name }
            ?.forEach(candidates::add)
        extraDiagnosticsFiles.take(MAX_EXPORTED_FILES).forEach(candidates::add)
        val logs = candidates.take(MAX_EXPORTED_FILES).mapNotNull(::readAllowedLog).distinctBy { it.name }

        val exportedAt = clock()
        val gson = Gson()
        val manifest = buildString {
            append("{\"format\":\"morphstage-diagnostics-v1\",")
            append("\"exportedAt\":").append(exportedAt).append(',')
            append("\"zeroTelemetry\":true,")
            append("\"excluded\":[\"home/user\",\"data\",\"workspace\"],")
            append("\"files\":[").append(logs.joinToString(",") { gson.toJson(it.name) }).append("]}")
        }

        ZipOutputStream(destinationZip.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("app-snapshot.json"))
            zip.write(logger.sanitizer.sanitize(logger.snapshotJson()).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            for (log in logs) {
                val name = "logs/${log.name}"
                zip.putNextEntry(ZipEntry(name))
                zip.write(log.text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (logs.isEmpty()) {
                zip.putNextEntry(ZipEntry("logs/empty.txt"))
                zip.write("no log files present\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return destinationZip
    }

    /** Rejects links, nested paths and non-diagnostic files, then opens without following the final link. */
    private fun readAllowedLog(candidate: File): ExportLog? = runCatching {
        val diagnostics = partitions.diagnostics.absoluteFile.toPath().normalize()
        if (!Files.isDirectory(diagnostics, LinkOption.NOFOLLOW_LINKS)) return@runCatching null
        // Resolve the trusted root once; every candidate must canonicalize strictly inside it.
        val realDiagnostics = runCatching { diagnostics.toRealPath() }.getOrNull()
            ?: return@runCatching null

        val path = candidate.absoluteFile.toPath().normalize()
        if (path.parent != diagnostics || Files.isSymbolicLink(path) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) return@runCatching null
        val realPath = runCatching { path.toRealPath() }.getOrNull() ?: return@runCatching null
        if (realPath.parent != realDiagnostics) return@runCatching null

        val bytes = ByteArrayOutputStream()
        Files.newInputStream(realPath, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_LOG_BYTES + 1 - total))
                if (count < 0) break
                total += count
                if (total > MAX_LOG_BYTES) return@runCatching null
                bytes.write(buffer, 0, count)
            }
        }
        val name = logger.sanitizer.sanitize(path.fileName.toString())
        val text = logger.sanitizer.sanitize(bytes.toString(Charsets.UTF_8.name()))
        ExportLog(name, text)
    }.getOrNull()

    fun suggestedFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock()))
        return "morphstage-diagnostics-$stamp.zip"
    }

    private companion object {
        const val MAX_EXPORTED_FILES = 16
        const val MAX_LOG_BYTES = 2 * 1024 * 1024
    }
}
