package io.github.morphstage.app.runtime

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import java.io.OutputStream

class RootfsDownloadException(message: String, cause: Throwable? = null) : IOException(message, cause)
class MuslRootfsException(message: String) : IOException(message)
class RootfsVerificationException(message: String) : IOException(message)

data class DownloadResult(val archive: File, val sha256: String, val mirror: String, val resumedFromBytes: Long)

data class RootfsActivationResult(
    val archive: File,
    val sha256: String,
    val mirror: String,
    val swap: RootfsSwapResult,
    val resumedFromBytes: Long = 0L,
)

/** Download/verify/activate contract so the bootstrapper can be tested without network. */
fun interface RootfsProvider {
    fun downloadAndActivate(): RootfsActivationResult
}

private const val MAX_METADATA_BYTES = 1024L * 1024L
private const val MAX_EXTRACTED_BYTES = 1536L * 1024L * 1024L // 1.5 GiB extraction safety cap
private const val MIN_FREE_SPACE_BYTES = 32L * 1024L * 1024L // basic free-space sanity check

/**
 * Downloads a glibc arm64 rootfs shell archive with mirror fallback and HTTP Range resume,
 * verifies SHA-256, rejects musl/Alpine archives, and only then atomically activates it.
 * A failed verification or activation leaves the previous rootfs-base untouched.
 */
class RootfsManager(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val mirrorUrls: List<String>,
    private val expectedSha256: String,
    private val archiveFileName: String = "rootfs-arm64-glibc.tar.gz",
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxAttemptsPerMirror: Int = 2,
    private val headerProvider: () -> Map<String, String> = { emptyMap() },
    private val onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    private val rootfsVersion: String? = null,
    private val nodeVersion: String? = null,
) : RootfsProvider {
    private val expected = expectedSha256.trim().lowercase(Locale.ROOT)

    init {
        require(mirrorUrls.isNotEmpty()) { "At least one mirror URL is required" }
        require(Regex("^[0-9a-f]{64}$").matches(expected)) { "expectedSha256 must be 64 hex characters" }
    }

    fun partFile(): File = File(partitions.downloads, "$archiveFileName.part")

    fun archiveFile(): File = File(partitions.downloads, archiveFileName)

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File): Boolean = file.exists() && sha256Of(file) == expected

    /**
     * Downloads, verifies, extracts and activates. Throws on any failure without replacing
     * an existing rootfs-base.
     */
    @Synchronized
    override fun downloadAndActivate(): RootfsActivationResult {
        partitions.ensureAllDirectories()
        val part = partFile()
        var lastError: Throwable? = null
        var lastShaMismatch = false

        for (mirror in mirrorUrls) {
            var attempt = 0
            while (attempt < maxAttemptsPerMirror) {
                attempt++
                try {
                    val result = downloadFromMirror(mirror, part)
                    logger.info("rootfs", "Rootfs archive downloaded", mapOf(
                        "mirror" to mirror,
                        "bytes" to result.archive.length(),
                        "resumedFromBytes" to result.resumedFromBytes,
                    ))
                    if (!verifySha256(result.archive)) {
                        lastShaMismatch = true
                        logger.error("rootfs", "SHA-256 verification failed; refusing activation", mapOf(
                            "mirror" to mirror,
                            "expected" to expected,
                        ))
                        if (result.archive.exists()) result.archive.delete()
                        if (part.exists()) part.delete()
                        lastError = RootfsVerificationException("SHA-256 mismatch for archive from $mirror")
                        break
                    }
                    return activateVerifiedArchive(result)
                } catch (e: RootfsVerificationException) {
                    // Verified archive failed glibc/loader validation: definitive rejection.
                    lastError = e
                    throw e
                } catch (e: MuslRootfsException) {
                    // A musl/Alpine archive is a definitive rejection: do not retry or try other mirrors.
                    lastError = e
                    throw e
                } catch (e: Throwable) {
                    lastError = e
                    logger.warn("rootfs", "Rootfs download attempt failed", mapOf(
                        "mirror" to mirror,
                        "attempt" to attempt,
                        "error" to (e.message ?: e.javaClass.simpleName),
                    ))
                }
            }
        }

        val reason = if (lastShaMismatch) "SHA-256 verification failed for all mirrors" else "all mirrors failed"
        throw RootfsDownloadException("Unable to download verified rootfs: $reason", lastError)
    }

    private fun downloadFromMirror(mirror: String, part: File): DownloadResult {
        val existing = if (part.exists()) part.length() else 0L
        val connection = (URL(mirror).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", "MorphStage-Rootfs/0.1")
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
            headerProvider().forEach { (k, v) -> setRequestProperty(k, v) }
        }

        var resumedFrom = 0L
        try {
            val code = connection.responseCode
            when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val contentRange = connection.getHeaderField("Content-Range") ?: ""
                    val start = Regex("bytes\\s+(\\d+)-").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                    if (start == null || start != existing) {
                        throw IOException("Invalid Content-Range for resume: $contentRange (expected start $existing)")
                    }
                    resumedFrom = existing
                    val total = Regex("/(\\d+)$").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                        ?: connection.contentLengthLong.takeIf { it > 0 }?.let { it + existing }
                        ?: 0L
                    connection.inputStream.use { input ->
                        FileOutputStream(part, true).buffered().use { out ->
                            copyWithProgress(input, out, existing, total)
                        }
                    }
                }
                HttpURLConnection.HTTP_OK -> {
                    // Server ignored Range (or no Range was sent): restart from byte zero.
                    resumedFrom = 0
                    val total = connection.contentLengthLong.takeIf { it > 0 } ?: 0L
                    connection.inputStream.use { input ->
                        FileOutputStream(part, false).buffered().use { out ->
                            copyWithProgress(input, out, 0L, total)
                        }
                    }
                }
                416 -> {
                    // The local partial may already be complete; let SHA-256 decide.
                    if (!part.exists()) throw IOException("HTTP 416 with no local partial file")
                    resumedFrom = existing
                }
                else -> throw IOException("HTTP $code from $mirror")
            }
        } finally {
            connection.disconnect()
        }
        if (!part.exists() || part.length() == 0L) throw IOException("Empty rootfs response from $mirror")
        return DownloadResult(part, expected, mirror, resumedFrom)
    }

    private fun copyWithProgress(input: InputStream, out: OutputStream, already: Long, total: Long) {
        val buffer = ByteArray(64 * 1024)
        var copied = already
        var lastReported = already
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            out.write(buffer, 0, n)
            copied += n
            if (onProgress != null && copied - lastReported >= 256L * 1024L) {
                onProgress?.invoke(copied, total)
                lastReported = copied
            }
        }
        if (copied != lastReported) {
            onProgress?.invoke(copied, total)
        }
    }

    private fun activateVerifiedArchive(result: DownloadResult): RootfsActivationResult {
        val part = result.archive
        val finalArchive = archiveFile()
        if (finalArchive.exists()) finalArchive.delete()
        if (!part.renameTo(finalArchive)) {
            part.copyTo(finalArchive, overwrite = true)
            part.delete()
        }
        val staging = File(partitions.downloads, ".rootfs-staging-${System.nanoTime()}")
        try {
            if (staging.exists()) StoragePartitionManager.deleteRecursively(staging)
            if (!staging.mkdirs()) throw IOException("Unable to create staging dir")
            assertEnoughFreeSpace(staging, finalArchive.length())
            extractArchive(finalArchive, staging)
            validateGlibcArm64(staging)
            writeRootfsMarker(staging, result.sha256)
            val swap = partitions.replaceRootfsBase(staging)
            logger.info("rootfs", "Rootfs verified and activated", mapOf(
                "sha256" to result.sha256,
                "backup" to (swap.backupPath?.name ?: "none"),
                "preservedData" to swap.preservedData,
                "preservedHomeUser" to swap.preservedHomeUser,
            ))
            return RootfsActivationResult(finalArchive, result.sha256, result.mirror, swap, result.resumedFromBytes)
        } catch (e: Throwable) {
            if (staging.exists()) StoragePartitionManager.deleteRecursively(staging)
            logger.error("rootfs", "Rootfs activation rejected", mapOf(
                "error" to (e.message ?: e.javaClass.simpleName),
            ))
            throw e
        }
    }

    /**
     * Basic free-space guard before extraction. Android reports 0 when the size is unknown,
     * in which case we skip the check rather than rejecting an otherwise valid device.
     */
    private fun assertEnoughFreeSpace(dir: File, archiveBytes: Long) {
        val usable = runCatching { dir.usableSpace }.getOrDefault(0L)
        if (usable <= 0L) return
        val required = maxOf(MIN_FREE_SPACE_BYTES, minOf(MAX_EXTRACTED_BYTES, archiveBytes * 2))
        if (usable < required) {
            throw IOException(
                "Insufficient storage for rootfs extraction: ${usable / (1024 * 1024)} MiB available, " +
                    "${required / (1024 * 1024)} MiB required",
            )
        }
    }

    private fun extractArchive(archive: File, dest: File) {
        val magic = ByteArray(4)
        archive.inputStream().use { it.read(magic) }
        val isGzip = magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()
        val isZip = magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
        when {
            isZip -> extractZip(archive, dest)
            isGzip -> extractTar(GZIPInputStream(BufferedInputStream(archive.inputStream())), dest)
            archive.name.endsWith(".tar") -> extractTar(BufferedInputStream(archive.inputStream()), dest)
            else -> throw IOException("Unsupported rootfs archive format: ${archive.name}")
        }
    }

    private fun safeTarget(dest: File, rawName: String): File {
        val normalized = rawName.replace('\\', '/').trimStart('/')
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) throw MuslRootfsException("Unsafe archive entry: $rawName")
        var target = dest
        for (p in parts) target = File(target, p)
        if (!StoragePartitionManager.isWithinOrEqual(target, dest)) {
            throw MuslRootfsException("Archive entry escapes staging dir: $rawName")
        }
        return target
    }

    private fun checkForbiddenPath(path: String) {
        val lower = path.lowercase(Locale.ROOT)
        if (lower.contains("ld-musl-") || lower.contains("alpine-release") || lower.contains("/alpine/")) {
            throw MuslRootfsException("Refusing musl/Alpine rootfs entry: $path")
        }
    }

    private fun writeRootfsMarker(root: File, sha256: String) {
        val obj = com.google.gson.JsonObject().apply {
            addProperty("version", rootfsVersion ?: "unknown")
            addProperty("sha256", sha256)
            addProperty("nodeVersion", nodeVersion ?: "unknown")
            addProperty("activatedAtMs", System.currentTimeMillis())
        }
        RootfsConfigFiles.write(root, ROOTFS_MARKER_FILE, obj.toString())
    }

    /**
     * Guards against archive symlink-parent write escapes (including chained and multi-segment
     * symlinks) while allowing legitimate Debian usrmerge relative symlinks (e.g. `bin -> usr/bin`)
     * that remain strictly within [dest].
     */
    private fun assertNoSymlinkParentEscape(dest: File, target: File, rawName: String) {
        val destPath = dest.canonicalFile.toPath().normalize()
        val rawDestPath = dest.absoluteFile.toPath().normalize()
        val rawTargetPath = target.absoluteFile.toPath().normalize()
        val rel = rawDestPath.relativize(rawTargetPath)
        val parentCount = (rel.nameCount - 1).coerceAtLeast(0)
        if (parentCount == 0) return

        val queue = ArrayDeque<String>()
        for (i in 0 until parentCount) queue.addLast(rel.getName(i).toString())
        var cursor = destPath
        var hops = 0
        while (queue.isNotEmpty()) {
            val seg = queue.removeFirst()
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                cursor = cursor.parent ?: throw MuslRootfsException("Archive entry escapes staging dir: $rawName")
                if (!cursor.startsWith(destPath)) {
                    throw MuslRootfsException("Archive entry writes through escaping symlink: $rawName")
                }
                continue
            }
            cursor = cursor.resolve(seg)
            if (java.nio.file.Files.isSymbolicLink(cursor)) {
                if (++hops > 16) {
                    throw MuslRootfsException("Archive entry exceeds symlink hop limit: $rawName")
                }
                val linkDest = java.nio.file.Files.readSymbolicLink(cursor)
                if (linkDest.isAbsolute) {
                    throw MuslRootfsException("Archive entry writes through absolute symlink: $rawName")
                }
                cursor = cursor.parent ?: destPath
                val parts = linkDest.toString().replace('\\', '/').split('/').filter { it.isNotEmpty() }
                for (idx in parts.indices.reversed()) {
                    queue.addFirst(parts[idx])
                }
            }
        }
        if (!cursor.startsWith(destPath)) {
            throw MuslRootfsException("Archive entry writes through escaping symlink: $rawName")
        }
    }

    private fun extractZip(archive: File, dest: File) {
        var totalExtracted = 0L
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                checkForbiddenPath(entry.name)
                val target = safeTarget(dest, entry.name)
                assertNoSymlinkParentEscape(dest, target, entry.name)
                if (entry.isDirectory) {
                    if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        throw MuslRootfsException("Archive directory collides with symlink: ${entry.name}")
                    }
                    if (!target.exists() && !target.mkdirs()) {
                        throw IOException("Unable to create rootfs directory: ${entry.name}")
                    }
                    if (!java.nio.file.Files.isDirectory(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Rootfs directory entry is not a directory: ${entry.name}")
                    }
                } else {
                    target.parentFile?.mkdirs()
                    java.nio.file.Files.deleteIfExists(target.toPath())
                    target.outputStream().buffered().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            totalExtracted += n
                            if (totalExtracted > MAX_EXTRACTED_BYTES) {
                                throw IOException("Rootfs archive extracted size exceeds limit")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun extractTar(input: InputStream, dest: File) {
        var totalExtracted = 0L
        input.use { stream ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            var pendingLongLink: String? = null
            var pendingPaxPath: String? = null
            var pendingPaxLink: String? = null

            while (true) {
                val read = readFully(stream, header)
                if (read <= 0) break
                if (read < 512) throw IOException("Truncated tar header")
                if (header.all { it == 0.toByte() }) break

                val name = cString(header, 0, 100)
                val prefix = cString(header, 345, 155)
                val rawFullName = if (prefix.isEmpty()) name else "$prefix/$name"
                val mode = parseOctal(header, 100, 8)
                val size = parseOctal(header, 124, 12)
                val typeFlag = header[156].toInt().toChar()

                // GNU long path/link headers ('L'/'K') and PAX extended headers ('x'/'g').
                if (typeFlag == 'L' || typeFlag == 'K' || typeFlag == 'x' || typeFlag == 'g') {
                    val payload = readEntryBytes(stream, size, rawFullName)
                    if (typeFlag == 'L') {
                        pendingLongName = payload.toString(Charsets.UTF_8).trimEnd('\u0000')
                    } else if (typeFlag == 'K') {
                        pendingLongLink = payload.toString(Charsets.UTF_8).trimEnd('\u0000')
                    } else if (typeFlag == 'x') {
                        val pax = parsePaxRecords(payload)
                        pax["path"]?.let { pendingPaxPath = it }
                        pax["linkpath"]?.let { pendingPaxLink = it }
                    } // 'g' is global metadata: ignore for Stage 0 extraction
                    skipFully(stream, paddingFor(size))
                    continue
                }

                val fullName = pendingPaxPath ?: pendingLongName ?: rawFullName
                pendingLongName = null
                pendingPaxPath = null
                checkForbiddenPath(fullName)
                val target = safeTarget(dest, fullName)
                val isDirectory = typeFlag == '5' || fullName.endsWith("/")

                if (isDirectory) {
                    assertNoSymlinkParentEscape(dest, target, fullName)
                    if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        // Allow legitimate Debian usrmerge relative symlinks (e.g. bin -> usr/bin)
                        // that stay strictly inside dest; reject absolute or escaping symlinks.
                        assertNoSymlinkParentEscape(dest, File(target, "__dir__"), fullName)
                    } else {
                        if (!target.exists() && !target.mkdirs() && !target.isDirectory) {
                            throw IOException("Unable to create rootfs directory: $fullName")
                        }
                        if (!java.nio.file.Files.isDirectory(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            throw IOException("Rootfs directory entry is not a directory: $fullName")
                        }
                        applyMode(target, mode, isDirectory = true)
                    }
                    pendingLongLink = null
                    pendingPaxLink = null
                } else if (typeFlag == '2') {
                    val link = pendingPaxLink ?: pendingLongLink ?: cString(header, 157, 100)
                    pendingLongLink = null
                    pendingPaxLink = null
                    assertNoSymlinkParentEscape(dest, target, fullName)
                    target.parentFile?.mkdirs()
                    // Symlinks inside a rootfs commonly point to absolute guest paths (e.g. /usr/lib/...).
                    // Keep the link text literal; writes through escaping links are blocked by assertNoSymlinkParentEscape.
                    java.nio.file.Files.deleteIfExists(target.toPath())
                    try {
                        java.nio.file.Files.createSymbolicLink(target.toPath(), File(link).toPath())
                    } catch (t: Throwable) {
                        throw IOException("Unable to create rootfs symlink: $fullName", t)
                    }
                } else if (typeFlag == '1') {
                    val linkName = pendingPaxLink ?: pendingLongLink ?: cString(header, 157, 100)
                    pendingLongLink = null
                    pendingPaxLink = null
                    assertNoSymlinkParentEscape(dest, target, fullName)
                    val linkTarget = safeTarget(dest, linkName)
                    assertNoSymlinkParentEscape(dest, linkTarget, linkName)
                    target.parentFile?.mkdirs()
                    if (!java.nio.file.Files.isRegularFile(linkTarget.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Hardlink target is missing or unsafe: $linkName")
                    }
                    java.nio.file.Files.deleteIfExists(target.toPath())
                    val linked = runCatching {
                        java.nio.file.Files.createLink(target.toPath(), linkTarget.toPath())
                        true
                    }.getOrDefault(false)
                    if (!linked) {
                        // Fallback copy when Android SELinux/filesystem restricts link(2),
                        // preserving git-core and other hardlinked binaries.
                        val linkSize = linkTarget.length()
                        totalExtracted += linkSize
                        if (totalExtracted > MAX_EXTRACTED_BYTES) {
                            throw IOException("Rootfs archive extracted size exceeds limit")
                        }
                        java.nio.file.Files.copy(
                            linkTarget.toPath(),
                            target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                        if (linkTarget.canExecute()) target.setExecutable(true, false)
                    }
                } else if (typeFlag == '0' || typeFlag == '\u0000') {
                    pendingLongLink = null
                    pendingPaxLink = null
                    assertNoSymlinkParentEscape(dest, target, fullName)
                    if (size < 0 || totalExtracted + size > MAX_EXTRACTED_BYTES) {
                        throw IOException("Rootfs archive extracted size exceeds limit: $fullName")
                    }
                    totalExtracted += size
                    target.parentFile?.mkdirs()
                    java.nio.file.Files.deleteIfExists(target.toPath())
                    writeEntryBytes(stream, size, fullName, target)
                    applyMode(target, mode, isDirectory = false)
                } else {
                    // Unknown entry types are skipped including their data payload so the
                    // following 512-byte header stays aligned.
                    skipFully(stream, size)
                    pendingLongLink = null
                    pendingPaxLink = null
                }
                // Skip padding to 512-byte boundary.
                skipFully(stream, paddingFor(size))
            }
        }
    }

    private fun paddingFor(size: Long): Long = (512 - (size % 512)) % 512

    private fun readEntryBytes(stream: InputStream, size: Long, entryName: String): ByteArray {
        if (size < 0 || size > MAX_METADATA_BYTES) throw IOException("Tar metadata entry too large: $entryName")
        val data = ByteArray(size.toInt())
        var off = 0
        while (off < data.size) {
            val n = stream.read(data, off, data.size - off)
            if (n < 0) throw IOException("Truncated tar entry: $entryName")
            off += n
        }
        return data
    }

    private fun writeEntryBytes(stream: InputStream, size: Long, entryName: String, target: File) {
        target.outputStream().buffered().use { out ->
            var remaining = size
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val n = stream.read(buffer, 0, toRead)
                if (n < 0) throw IOException("Truncated tar entry: $entryName")
                if (n == 0) continue
                out.write(buffer, 0, n)
                remaining -= n
            }
        }
    }

    private fun applyMode(target: File, mode: Long, isDirectory: Boolean) {
        // POSIX mode bits: 0o755 etc. JVM File exposes only the owner-execute bit.
        // On Android, os.Chmod via java.io.File is best-effort; executable bit is what matters.
        if (target.exists()) {
            if ((mode and 0b001_001_001L) != 0L) {
                target.setExecutable(true, false)
            }
            if (isDirectory && (mode and 0b111_111_111L) != 0L) {
                target.setReadable(true, false)
            }
        }
    }

    /** Parses a PAX extended header: "<len> <key>=<value>\n". */
    private fun parsePaxRecords(data: ByteArray): Map<String, String> {
        val result = HashMap<String, String>()
        var pos = 0
        while (pos < data.size) {
            var space = pos
            while (space < data.size && data[space] != ' '.code.toByte()) space++
            if (space >= data.size) break
            val len = String(data, pos, space - pos, Charsets.UTF_8).toIntOrNull() ?: break
            if (len <= (space - pos + 1) || pos + len > data.size) break
            val record = String(data, space + 1, pos + len - (space + 1), Charsets.UTF_8).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) result[record.substring(0, eq)] = record.substring(eq + 1)
            pos += len
        }
        return result
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val byte = stream.read()
            if (byte < 0) throw IOException("Truncated tar entry padding")
            remaining--
        }
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = stream.read(buffer, total, buffer.size - total)
            if (n < 0) break
            if (n == 0) continue
            total += n
        }
        return total
    }

    private fun cString(buffer: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && end < buffer.size && buffer[end] != 0.toByte()) end++
        return String(buffer, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun parseOctal(buffer: ByteArray, offset: Int, length: Int): Long {
        val text = cString(buffer, offset, length).trim().trim('\u0000')
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8) ?: 0
    }

    private fun validateGlibcArm64(root: File) {
        var forbiddenName: String? = null
        var loaderName: String? = null
        // Files.walk does not follow symlinks by default: guest-absolute links such as
        // /lib64/ld-linux-aarch64.so.1 must not escape the staging directory on the host.
        val paths = java.nio.file.Files.walk(root.toPath())
        try {
            paths.forEach { path ->
                val name = path.fileName?.toString() ?: return@forEach
                val lower = name.lowercase(Locale.ROOT)
                if (lower.startsWith("ld-musl-") || lower == "alpine-release") {
                    forbiddenName = name
                }
                val regular = java.nio.file.Files.isRegularFile(
                    path, java.nio.file.LinkOption.NOFOLLOW_LINKS,
                )
                if (regular && (name.startsWith("ld-linux-aarch64") ||
                        Regex("^ld-2\\.\\d+\\.so$").matches(name))) {
                    loaderName = name
                }
            }
        } finally {
            paths.close()
        }
        if (forbiddenName != null) throw MuslRootfsException("Refusing musl/Alpine rootfs: $forbiddenName")
        val loader = loaderName ?: throw RootfsVerificationException(
            "Rootfs is not a glibc arm64 rootfs (no ld-linux-aarch64 loader)"
        )
        // `ld-linux-aarch64.so.1` is commonly a symlink (relative or absolute guest path), so
        // accept an existing entry or the real versioned loader file under multiarch dirs.
        logger.debug("rootfs", "glibc loader located", mapOf("loader" to loader))
    }

    companion object {
        const val ROOTFS_MARKER_FILE = ".morphstage-rootfs.json"
    }
}
