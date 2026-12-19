package io.github.morphstage.app.runtime

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Minimal read-only view of packaged APK assets (`assets/morphstage-runtime/...`).
 * Kept Android-free so the installer can be unit-tested on the JVM.
 */
interface RuntimeAssetSource {
    /** Returns asset paths (relative to the APK assets root) under [prefix]. */
    fun list(prefix: String): List<String>

    /** Opens an asset by its APK asset path. */
    fun open(assetPath: String): InputStream
}

/** Filesystem-backed source used by JVM unit tests. */
class DirectoryRuntimeAssetSource(private val root: File) : RuntimeAssetSource {
    override fun list(prefix: String): List<String> {
        val start = File(root, prefix)
        if (!start.exists()) return emptyList()
        val base = root.absoluteFile
        return start.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(base).invariantSeparatorsPath }
            .toList()
    }

    override fun open(assetPath: String): InputStream = File(root, assetPath).inputStream()
}

data class InstalledRuntimeAssets(
    val kernelDir: File,
    val builtinStageDir: File,
    val manifestJson: String,
    val fileCount: Int,
)

/**
 * Copies the packaged kernel and default stage from APK assets into the host
 * `runtime/` directory (bind-mounted read-only at `/runtime` inside PRoot).
 * These files live outside `/workspace`, so workspace Git rollback never touches them.
 */
private data class RuntimeAssetRecord(val path: String, val sha256: String, val bytes: Long)
private data class RuntimeInstallJournal(val phase: String, val previousTargets: Map<String, Boolean>)

class RuntimeAssetInstaller(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val source: RuntimeAssetSource,
) {
    private data class InstallTarget(val name: String, val staged: File, val installed: File)

    private val kernelPrefix = "$ASSET_ROOT/kernel"
    private val pluginsBuiltinPrefix = "$ASSET_ROOT/plugins-builtin"
    private val stagePrefix = "$ASSET_ROOT/plugins-builtin/default-stage"
    private val manifestAsset = "$ASSET_ROOT/rootfs-manifest.json"
    private val stagingRoot get() = File(partitions.runtime, STAGING_DIR)
    private val backupRoot get() = File(partitions.runtime, BACKUP_DIR)
    private val journalFile get() = File(partitions.runtime, JOURNAL_FILE)

    /** Copies and verifies a complete new bundle before swapping any installed path. */
    @Synchronized
    fun install(): InstalledRuntimeAssets {
        recoverPendingInstall()
        partitions.ensureAllDirectories()
        val kernelFiles = source.list(kernelPrefix)
        val stageFiles = source.list(stagePrefix)
        if (kernelFiles.none {
                it.endsWith("/kernel/index.js") || it.endsWith("/kernel/index.ts") ||
                    it.endsWith("/kernel/src/index.ts") || it.endsWith("/kernel/src/index.js")
            }) {
            throw IOException("APK 运行资产缺失：找不到内核入口（$kernelPrefix/index.js）")
        }
        if (stageFiles.none { it.endsWith("/default-stage/index.html") }) {
            throw IOException("APK 运行资产缺失：找不到出厂主舞台（$stagePrefix/index.html）")
        }
        val extraBuiltinFiles = source.list(pluginsBuiltinPrefix)
            .filter { it.startsWith("$pluginsBuiltinPrefix/") && !it.startsWith("$stagePrefix/") }
        val manifestJson = runCatching { source.open(manifestAsset).bufferedReader().use { it.readText() } }
            .getOrElse { throw IOException("APK 缺少 rootfs 清单（未发布镜像/待配置）：$manifestAsset") }

        deleteNoFollow(stagingRoot)
        if (!stagingRoot.mkdirs() && !Files.isDirectory(stagingRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("无法创建运行资产暂存目录：${stagingRoot.absolutePath}")
        }
        try {
            val stagedKernel = File(stagingRoot, "kernel")
            val stagedStage = File(stagingRoot, "plugins-builtin/default-stage")
            Files.createDirectories(stagedKernel.toPath())
            Files.createDirectories(stagedStage.toPath())

            val records = mutableListOf<RuntimeAssetRecord>()
            val copiedPaths = HashSet<String>()
            var totalCopiedBytes = 0L
            for (asset in kernelFiles) {
                val relative = safeAssetRelativePath(asset, kernelPrefix)
                val installedRelative = "kernel/$relative"
                if (!copiedPaths.add(installedRelative)) throw IOException("APK 资产路径重复：$installedRelative")
                if (records.size >= MAX_ASSET_FILES) throw IOException("APK 运行资产文件数超限")
                val record = copyAsset(asset, installedRelative, File(stagingRoot, installedRelative), MAX_TOTAL_ASSET_BYTES - totalCopiedBytes)
                totalCopiedBytes += record.bytes
                records += record
            }
            for (asset in stageFiles) {
                val relative = safeAssetRelativePath(asset, stagePrefix)
                val installedRelative = "plugins-builtin/default-stage/$relative"
                if (!copiedPaths.add(installedRelative)) throw IOException("APK 资产路径重复：$installedRelative")
                if (records.size >= MAX_ASSET_FILES) throw IOException("APK 运行资产文件数超限")
                val record = copyAsset(asset, installedRelative, File(stagingRoot, installedRelative), MAX_TOTAL_ASSET_BYTES - totalCopiedBytes)
                totalCopiedBytes += record.bytes
                records += record
            }
            for (asset in extraBuiltinFiles) {
                val relative = safeAssetRelativePath(asset, pluginsBuiltinPrefix)
                val installedRelative = "plugins-builtin/$relative"
                if (!copiedPaths.add(installedRelative)) continue
                if (records.size >= MAX_ASSET_FILES) throw IOException("APK 运行资产文件数超限")
                val record = copyAsset(asset, installedRelative, File(stagingRoot, installedRelative), MAX_TOTAL_ASSET_BYTES - totalCopiedBytes)
                totalCopiedBytes += record.bytes
                records += record
            }

            val stagedManifest = File(stagingRoot, MANIFEST_FILE)
            writeSynced(stagedManifest, manifestJson)
            val assetManifest = File(stagingRoot, ASSET_MANIFEST_FILE)
            val assetManifestJson = Gson().toJson(mapOf("format" to ASSET_MANIFEST_FORMAT, "files" to records))
            writeSynced(assetManifest, assetManifestJson)
            verifyStagedBundle(stagingRoot, records)

            activateStagedBundle()
            val stageRoot = File(partitions.runtimePluginsBuiltin, "default-stage")
            logger.info("bootstrap", "Runtime assets installed", mapOf(
                "kernelFiles" to kernelFiles.size,
                "stageFiles" to stageFiles.size,
                "runtimeDir" to partitions.runtime.absolutePath,
            ))
            return InstalledRuntimeAssets(partitions.runtimeKernel, stageRoot, manifestJson, records.size)
        } finally {
            if (!existsNoFollow(journalFile)) deleteNoFollow(stagingRoot)
        }
    }

    /** Confirms the new APK assets only after the kernel health check and WS connection succeed. */
    @Synchronized
    fun confirmInstalledRuntimeHealthy() {
        if (!existsNoFollow(journalFile)) return
        val journal = readJournal()
        if (journal.phase == PHASE_ACTIVATED) {
            writeJournal(PHASE_COMMITTED, journal.previousTargets)
        }
        recoverPendingInstall()
    }

    /** Restores the last usable runtime bundle after a failed bootstrap. */
    @Synchronized
    fun rollbackUnconfirmedInstall() {
        recoverPendingInstall()
    }

    /** Snapshot of already-installed assets; rejects interrupted or partially copied bundles. */
    @Synchronized
    fun installedSnapshot(): InstalledRuntimeAssets? {
        recoverPendingInstall()
        val manifest = File(partitions.runtime, MANIFEST_FILE)
        if (!isSafeRuntimeFile(manifest)) return null
        if (!verifyInstalledAssetManifest()) return null
        val stageRoot = File(partitions.runtimePluginsBuiltin, "default-stage")
        if (!isSafeRuntimeFile(File(stageRoot, "index.html"))) return null
        val hasKernelEntry = listOf("index.js", "index.ts", "src/index.ts", "src/index.js")
            .any { isSafeRuntimeFile(File(partitions.runtimeKernel, it)) }
        if (!hasKernelEntry) return null
        val manifestJson = runCatching { readBounded(manifest, MAX_MANIFEST_BYTES) }.getOrNull() ?: return null
        return InstalledRuntimeAssets(partitions.runtimeKernel, stageRoot, manifestJson, 0)
    }

    private fun safeAssetRelativePath(assetPath: String, prefix: String): String {
        val start = "$prefix/"
        if (!assetPath.startsWith(start)) throw IOException("APK 资产越出预期目录：$assetPath")
        val relative = assetPath.removePrefix(start).replace('\\', '/')
        val parts = relative.split('/')
        if (relative.isBlank() || parts.any { it.isBlank() || it == "." || it == ".." }) {
            throw IOException("APK 资产路径无效：$assetPath")
        }
        return relative
    }

    private fun copyAsset(assetPath: String, installedRelative: String, target: File, remainingBudget: Long): RuntimeAssetRecord {
        val parent = target.parentFile ?: throw IOException("APK 资产没有父目录：$assetPath")
        Files.createDirectories(parent.toPath())
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        source.open(assetPath).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    bytes += count
                    if (bytes > remainingBudget) throw IOException("APK 运行资产总大小超限")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
        }
        return RuntimeAssetRecord(installedRelative, digest.digest().toHex(), bytes)
    }

    private fun verifyStagedBundle(root: File, records: List<RuntimeAssetRecord>) {
        val hasKernel = listOf("kernel/index.js", "kernel/index.ts", "kernel/src/index.ts", "kernel/src/index.js")
            .any { isSafeFileUnder(root, File(root, it)) }
        if (!hasKernel) throw IOException("暂存运行资产缺少内核入口")
        if (!isSafeFileUnder(root, File(root, "plugins-builtin/default-stage/index.html"))) {
            throw IOException("暂存运行资产缺少出厂主舞台")
        }
        for (record in records) {
            val file = File(root, record.path)
            if (!isSafeFileUnder(root, file) || sha256(file) != record.sha256) {
                throw IOException("暂存运行资产校验失败：${record.path}")
            }
        }
    }

    private fun verifyInstalledAssetManifest(): Boolean = runCatching {
        val manifestFile = File(partitions.runtime, ASSET_MANIFEST_FILE)
        if (!isSafeRuntimeFile(manifestFile)) return@runCatching false
        val json = JsonParser.parseString(readBounded(manifestFile, MAX_MANIFEST_BYTES)).asJsonObject
        if (json.get("format")?.asString != ASSET_MANIFEST_FORMAT) return@runCatching false
        val files = json.getAsJsonArray("files") ?: return@runCatching false
        if (files.size() == 0 || files.size() > MAX_ASSET_FILES) return@runCatching false
        val seen = HashSet<String>()
        for (element in files) {
            if (!element.isJsonObject) return@runCatching false
            val item = element.asJsonObject
            val path = item.get("path")?.asString ?: return@runCatching false
            val expectedHash = item.get("sha256")?.asString ?: return@runCatching false
            if (!seen.add(path) || !isSafeRelativePath(path)) return@runCatching false
            val target = File(partitions.runtime, path)
            if (!isSafeRuntimeFile(target) || sha256(target) != expectedHash) return@runCatching false
        }
        true
    }.getOrDefault(false)

    private fun isSafeRuntimeFile(file: File): Boolean = isSafeFileUnder(partitions.runtime, file)

    private fun isSafeFileUnder(root: File, file: File): Boolean {
        val rootPath = root.absoluteFile.toPath().normalize()
        val target = file.absoluteFile.toPath().normalize()
        if (!target.startsWith(rootPath) || target == rootPath || Files.isSymbolicLink(rootPath) ||
            !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)
        ) return false
        var cursor = rootPath
        val relative = rootPath.relativize(target)
        for (index in 0 until relative.nameCount) {
            cursor = cursor.resolve(relative.getName(index))
            if (Files.isSymbolicLink(cursor)) return false
            if (index < relative.nameCount - 1 && !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) return false
        }
        return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
    }

    private fun isSafeRelativePath(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return !normalized.startsWith('/') && normalized.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }

    private fun activateStagedBundle() {
        if (existsNoFollow(backupRoot)) throw IOException("存在未恢复的运行资产备份，拒绝覆盖")
        if (!backupRoot.mkdirs() && !Files.isDirectory(backupRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("无法创建运行资产备份目录")
        }
        val targets = installTargets()
        val previous = targets.associate { it.name to existsNoFollow(it.installed) }
        writeJournal(PHASE_PREPARED, previous)
        try {
            for (target in targets) {
                val backup = File(backupRoot, target.name)
                if (existsNoFollow(target.installed)) moveNoReplace(target.installed, backup)
                moveNoReplace(target.staged, target.installed)
            }
            writeJournal(PHASE_ACTIVATED, previous)
        } catch (t: Throwable) {
            runCatching { recoverPendingInstall() }.exceptionOrNull()?.let(t::addSuppressed)
            throw t
        }
    }

    private fun installTargets(): List<InstallTarget> = listOf(
        InstallTarget("kernel", File(stagingRoot, "kernel"), partitions.runtimeKernel),
        InstallTarget("plugins-builtin", File(stagingRoot, "plugins-builtin"), partitions.runtimePluginsBuiltin),
        InstallTarget(MANIFEST_FILE, File(stagingRoot, MANIFEST_FILE), File(partitions.runtime, MANIFEST_FILE)),
        InstallTarget(ASSET_MANIFEST_FILE, File(stagingRoot, ASSET_MANIFEST_FILE), File(partitions.runtime, ASSET_MANIFEST_FILE)),
    )

    private fun recoverPendingInstall() {
        if (!existsNoFollow(journalFile)) {
            val backupEntries = if (existsNoFollow(backupRoot) &&
                Files.isDirectory(backupRoot.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(backupRoot.toPath())
            ) backupRoot.list()?.toList().orEmpty() else emptyList()
            if (existsNoFollow(backupRoot) && !Files.isDirectory(backupRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteNoFollow(backupRoot)
            }
            if (backupEntries.isNotEmpty()) throw IOException("运行资产备份存在但事务日志缺失，拒绝删除")
            deleteNoFollow(backupRoot)
            deleteNoFollow(stagingRoot)
            deleteNoFollow(File(partitions.runtime, ".$JOURNAL_FILE.tmp"))
            return
        }
        if (Files.isSymbolicLink(journalFile.toPath()) || !Files.isRegularFile(journalFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("运行资产事务日志不是普通文件")
        }
        val journal = readJournal()
        val targets = installTargets()
        if (journal.phase == PHASE_COMMITTED && targets.all { existsNoFollow(it.installed) }) {
            cleanupTransaction()
            return
        }

        for (target in targets.asReversed()) {
            val backup = File(backupRoot, target.name)
            val hadPrevious = journal.previousTargets[target.name] ?: false
            if (existsNoFollow(backup)) {
                deleteNoFollow(target.installed)
                moveNoReplace(backup, target.installed)
            } else if (!hadPrevious) {
                deleteNoFollow(target.installed)
            } else if (!existsNoFollow(target.installed)) {
                throw IOException("无法恢复旧运行资产：${target.name}")
            }
        }
        cleanupTransaction()
    }

    private fun readJournal(): RuntimeInstallJournal {
        val values = readBounded(journalFile, MAX_JOURNAL_BYTES).lineSequence().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()
        if (values["version"] != "1") throw IOException("运行资产事务日志版本无效")
        val phase = values["phase"] ?: throw IOException("运行资产事务日志缺少阶段")
        if (phase !in setOf(PHASE_PREPARED, PHASE_ACTIVATED, PHASE_COMMITTED)) {
            throw IOException("运行资产事务阶段无效：$phase")
        }
        val previous = TARGET_NAMES.associateWith { name ->
            when (values["had.$name"]) {
                "true" -> true
                "false" -> false
                else -> throw IOException("运行资产事务日志缺少目标状态：$name")
            }
        }
        return RuntimeInstallJournal(phase, previous)
    }

    private fun writeJournal(phase: String, previous: Map<String, Boolean>) {
        val temp = File(partitions.runtime, ".$JOURNAL_FILE.tmp")
        val text = buildString {
            append("version=1\nphase=").append(phase).append('\n')
            TARGET_NAMES.forEach { append("had.").append(it).append('=')
                .append(previous[it] == true).append('\n') }
        }
        deleteNoFollow(temp)
        writeSynced(temp, text)
        try {
            Files.move(temp.toPath(), journalFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), journalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun cleanupTransaction() {
        deleteNoFollow(backupRoot)
        deleteNoFollow(stagingRoot)
        deleteNoFollow(journalFile)
        deleteNoFollow(File(partitions.runtime, ".$JOURNAL_FILE.tmp"))
    }

    private fun moveNoReplace(from: File, to: File) {
        if (!existsNoFollow(from)) throw IOException("运行资产事务源不存在：${from.name}")
        if (existsNoFollow(to)) throw IOException("运行资产事务目标已存在：${to.name}")
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        }
    }

    private fun writeSynced(file: File, text: String) {
        file.parentFile?.let { Files.createDirectories(it.toPath()) }
        FileOutputStream(file).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
    }

    private fun readBounded(file: File, maxBytes: Int): String {
        val output = java.io.ByteArrayOutputStream()
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - total))
                if (count < 0) break
                total += count
                if (total > maxBytes) throw IOException("运行资产清单大小超限")
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun deleteNoFollow(file: File) {
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path)
            return
        }
        Files.newDirectoryStream(path).use { children -> children.forEach { deleteNoFollow(it.toFile()) } }
        Files.deleteIfExists(path)
    }

    companion object {
        const val ASSET_ROOT = "morphstage-runtime"
        const val MANIFEST_FILE = "rootfs-manifest.json"
        const val ASSET_MANIFEST_FILE = "runtime-assets-manifest.json"
        private const val STAGING_DIR = ".runtime-assets-staging"
        private const val BACKUP_DIR = ".runtime-assets-backup"
        private const val JOURNAL_FILE = ".runtime-assets-journal"
        private const val ASSET_MANIFEST_FORMAT = "morphstage-runtime-assets-v1"
        private const val PHASE_PREPARED = "PREPARED"
        private const val PHASE_ACTIVATED = "ACTIVATED"
        private const val PHASE_COMMITTED = "COMMITTED"
        private const val MAX_ASSET_FILES = 2_000
        private const val MAX_TOTAL_ASSET_BYTES = 256L * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = 1024 * 1024
        private const val MAX_JOURNAL_BYTES = 4096
        private val TARGET_NAMES = listOf("kernel", "plugins-builtin", MANIFEST_FILE, ASSET_MANIFEST_FILE)
    }
}
