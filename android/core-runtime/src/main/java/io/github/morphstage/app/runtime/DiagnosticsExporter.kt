package io.github.morphstage.app.runtime

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds a local diagnostics zip. It never reads home/user (OAuth/CLI credential stores)
 * and never reads the auth token. Callers may pass extra allowlisted files only from diagnosticsDir.
 */
class DiagnosticsExporter(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    fun export(destinationZip: File, extraDiagnosticsFiles: List<File> = emptyList()): File {
        val excludedRoots = listOf(partitions.homeUser, partitions.data, partitions.workspace)
        destinationZip.parentFile?.let { if (!it.exists()) it.mkdirs() }

        val files = linkedSetOf<File>()
        if (logger.logFile().exists()) files.add(logger.logFile())
        partitions.diagnostics.listFiles()?.filter { it.isFile && it.name.startsWith("app.log.") }?.forEach { files.add(it) }
        for (extra in extraDiagnosticsFiles) {
            val canonical = extra.absoluteFile
            if (excludedRoots.any { StoragePartitionManager.isWithinOrEqual(canonical, it) }) continue
            if (!StoragePartitionManager.isWithinOrEqual(canonical, partitions.diagnostics)) continue
            if (canonical.exists() && canonical.isFile) files.add(canonical)
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock()))
        val manifest = buildString {
            append("{\"format\":\"morphstage-diagnostics-v1\",")
            append("\"exportedAt\":").append(clock()).append(',')
            append("\"zeroTelemetry\":true,")
            append("\"excluded\":[\"home/user\",\"data\",\"workspace\"],")
            append("\"files\":[").append(files.joinToString(",") { "\"${it.name}\"" }).append("]}")
        }

        ZipOutputStream(destinationZip.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("app-snapshot.json"))
            zip.write(logger.snapshotJson().toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            for (file in files) {
                val name = "logs/${file.name}"
                zip.putNextEntry(ZipEntry(name))
                zip.write(logger.sanitizer.sanitize(file.readText()).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (files.isEmpty()) {
                zip.putNextEntry(ZipEntry("logs/empty.txt"))
                zip.write("no log files present\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return destinationZip
    }

    fun suggestedFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock()))
        return "morphstage-diagnostics-$stamp.zip"
    }
}
