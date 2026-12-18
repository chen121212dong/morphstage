package io.github.morphstage.app.runtime

import java.io.File
import java.io.IOException
import java.io.InputStream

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
class RuntimeAssetInstaller(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val source: RuntimeAssetSource,
) {
    private val kernelPrefix = "$ASSET_ROOT/kernel"
    private val stagePrefix = "$ASSET_ROOT/plugins-builtin/default-stage"
    private val manifestAsset = "$ASSET_ROOT/rootfs-manifest.json"

    fun install(): InstalledRuntimeAssets {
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
        val manifestJson = runCatching { source.open(manifestAsset).bufferedReader().use { it.readText() } }
            .getOrElse { throw IOException("APK 缺少 rootfs 清单（未发布镜像/待配置）：$manifestAsset") }

        replaceDirectory(partitions.runtimeKernel)
        replaceDirectory(partitions.runtimePluginsBuiltin)

        var copied = 0
        for (asset in kernelFiles) {
            val relative = asset.removePrefix("$kernelPrefix/")
            if (relative == asset) continue
            copyAsset(asset, File(partitions.runtimeKernel, relative))
            copied++
        }
        // Preserve the default-stage directory name: /runtime/plugins-builtin/default-stage.
        val stageRoot = File(partitions.runtimePluginsBuiltin, "default-stage")
        for (asset in stageFiles) {
            val relative = asset.removePrefix("$stagePrefix/")
            if (relative == asset) continue
            copyAsset(asset, File(stageRoot, relative))
            copied++
        }
        // Persist the manifest with the installed runtime so a retry while PRoot is already
        // running can reuse the snapshot without deleting files in use.
        File(partitions.runtime, MANIFEST_FILE).apply {
            parentFile?.mkdirs()
            writeText(manifestJson)
        }
        logger.info("bootstrap", "Runtime assets installed", mapOf(
            "kernelFiles" to kernelFiles.size,
            "stageFiles" to stageFiles.size,
            "runtimeDir" to partitions.runtime.absolutePath,
        ))
        return InstalledRuntimeAssets(partitions.runtimeKernel, stageRoot, manifestJson, copied)
    }

    /** Snapshot of already-installed runtime assets, used when PRoot is already running. */
    fun installedSnapshot(): InstalledRuntimeAssets? {
        val stageRoot = File(partitions.runtimePluginsBuiltin, "default-stage")
        val manifest = File(partitions.runtime, MANIFEST_FILE)
        if (!manifest.exists()) return null
        if (!File(stageRoot, "index.html").exists()) return null
        val hasKernelEntry = listOf("index.js", "src/index.ts", "src/index.js")
            .any { File(partitions.runtimeKernel, it).exists() }
        if (!hasKernelEntry) return null
        val manifestJson = runCatching { manifest.readText() }.getOrNull() ?: return null
        return InstalledRuntimeAssets(partitions.runtimeKernel, stageRoot, manifestJson, 0)
    }

    private fun replaceDirectory(dir: File) {
        if (dir.exists()) StoragePartitionManager.deleteRecursively(dir)
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("无法创建运行资产目录：${dir.absolutePath}")
    }

    private fun copyAsset(assetPath: String, target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("无法创建资产子目录：${parent.absolutePath}")
        }
        source.open(assetPath).use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    companion object {
        const val ASSET_ROOT = "morphstage-runtime"
        const val MANIFEST_FILE = "rootfs-manifest.json"
    }
}
