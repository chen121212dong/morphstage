package io.github.morphstage.app.runtime

import java.io.File

/** Result of atomically swapping the system rootfs base while preserving user layers. */
data class RootfsSwapResult(
    val activatedPath: File,
    val backupPath: File?,
    val preservedData: Boolean,
    val preservedHomeUser: Boolean,
)

/**
 * Physical storage layout for Stage 0:
 * rootfs-base / rootfs-base.prev / downloads, workspace/{plugins,shell}, data, home/user, diagnostics.
 *
 * The protected persistent partitions (`data`, `home/user`) are never placed inside the
 * Git-managed workspace or the replaceable rootfs base.
 */
class StoragePartitionManager(rootDir: File) {

    val rootDir: File = rootDir.absoluteFile
    val rootfsBase: File = File(this.rootDir, "rootfs-base")
    val rootfsPrev: File = File(this.rootDir, "rootfs-base.prev")
    val downloads: File = File(this.rootDir, "downloads")
    val workspace: File = File(this.rootDir, "workspace")
    val plugins: File = File(this.workspace, "plugins")
    val shell: File = File(this.workspace, "shell")
    val data: File = File(this.rootDir, "data")
    val homeUser: File = File(this.rootDir, "home/user")
    val diagnostics: File = File(this.rootDir, "diagnostics")
    val runtime: File = File(this.rootDir, "runtime")
    val runtimeKernel: File = File(runtime, "kernel")
    val runtimePluginsBuiltin: File = File(runtime, "plugins-builtin")
    /** Empty directory exposed to the guest at /runtime/rootfs-base for the kernel's partition check. */
    val runtimeRootfsMount: File = File(runtime, "rootfs-base")

    init {
        assertPhysicalSeparation()
    }

    fun ensureAllDirectories() {
        listOf(
            rootfsBase, downloads, workspace, plugins, shell, data, homeUser, diagnostics,
            runtime, runtimeRootfsMount,
        ).forEach {
            if (!it.exists() && !it.mkdirs() && !it.isDirectory) {
                throw IllegalStateException("Unable to create partition directory: ${it.absolutePath}")
            }
        }
    }

    /**
     * Verifies the physical separation invariant:
     * - plugins/shell live inside workspace;
     * - data and home/user never overlap workspace, rootfs-base, rootfs-base.prev or downloads.
     */
    fun assertPhysicalSeparation() {
        require(isWithinOrEqual(plugins, workspace)) { "plugins must live inside workspace" }
        require(isWithinOrEqual(shell, workspace)) { "shell must live inside workspace" }

        val protectedDirs = listOf("data" to data, "homeUser" to homeUser)
        val volatileDirs = listOf(
            "workspace" to workspace,
            "rootfsBase" to rootfsBase,
            "rootfsPrev" to rootfsPrev,
            "downloads" to downloads,
        )
        for ((protName, prot) in protectedDirs) {
            for ((volName, vol) in volatileDirs) {
                val overlaps = isWithinOrEqual(prot, vol) || isWithinOrEqual(vol, prot)
                require(!overlaps) {
                    "Partition isolation violation: $protName (${prot.absolutePath}) overlaps $volName (${vol.absolutePath})"
                }
            }
        }
        require(!isWithinOrEqual(rootfsBase, rootfsPrev) && !isWithinOrEqual(rootfsPrev, rootfsBase)) {
            "rootfs-base and rootfs-base.prev must be separate directories"
        }
        require(rootfsBase.absolutePath != rootfsPrev.absolutePath) { "rootfs paths must differ" }
    }

    /**
     * Atomically activates a staged, already-verified rootfs directory.
     * The previous base is retained at rootfs-base.prev. data and home/user are untouched.
     */
    @Synchronized
    fun replaceRootfsBase(stagedDir: File): RootfsSwapResult {
        val staged = stagedDir.absoluteFile
        require(staged.exists() && staged.isDirectory) { "Staged rootfs does not exist: ${staged.absolutePath}" }
        require(!isWithinOrEqual(staged, rootfsBase)) { "Staged rootfs must not be inside rootfs-base" }

        var backupCreated = false
        try {
            if (rootfsPrev.exists()) deleteRecursively(rootfsPrev)
            if (rootfsBase.exists()) {
                if (!rootfsBase.renameTo(rootfsPrev)) {
                    throw IllegalStateException("Unable to move current rootfs-base to rootfs-base.prev")
                }
                backupCreated = true
            }
            if (!staged.renameTo(rootfsBase)) {
                // Cross-filesystem fallback: copy into a sibling staging dir then rename.
                val siblingStaging = File(rootDir, ".rootfs-activation-${System.nanoTime()}")
                if (siblingStaging.exists()) deleteRecursively(siblingStaging)
                staged.copyRecursively(siblingStaging, overwrite = true)
                if (!siblingStaging.renameTo(rootfsBase)) {
                    deleteRecursively(siblingStaging)
                    throw IllegalStateException("Unable to activate staged rootfs")
                }
                deleteRecursively(staged)
            }
        } catch (t: Throwable) {
            if (backupCreated && !rootfsBase.exists() && rootfsPrev.exists()) {
                rootfsPrev.renameTo(rootfsBase)
            }
            throw t
        }

        return RootfsSwapResult(
            activatedPath = rootfsBase,
            backupPath = if (backupCreated) rootfsPrev else null,
            preservedData = data.exists(),
            preservedHomeUser = homeUser.exists(),
        )
    }

    /** True when [target] is home/user or inside a sensitive authentication directory under it. */
    fun isSensitiveAuthPath(target: File): Boolean {
        val resolved = target.absoluteFile
        if (!isWithinOrEqual(resolved, homeUser)) return false
        val rel = resolved.relativeTo(homeUser.absoluteFile).path
        if (rel.isEmpty()) return false
        val segments = rel.split(File.separatorChar).filter { it.isNotEmpty() }.map { it.lowercase() }
        return segments.any { seg ->
            seg in SENSITIVE_HOME_SEGMENTS || seg.contains("oauth") || seg.contains("credential") || seg.contains("token")
        }
    }

    /** True when [target] is home/user itself or any path under it. */
    fun isInsideHomeUser(target: File): Boolean = isWithinOrEqual(target.absoluteFile, homeUser.absoluteFile)

    fun isInsideData(target: File): Boolean = isWithinOrEqual(target.absoluteFile, data.absoluteFile)

    fun isInsideWorkspace(target: File): Boolean = isWithinOrEqual(target.absoluteFile, workspace.absoluteFile)

    fun isInsideRootfs(target: File): Boolean = isWithinOrEqual(target.absoluteFile, rootfsBase.absoluteFile)

    fun isInsideRuntime(target: File): Boolean = isWithinOrEqual(target.absoluteFile, runtime.absoluteFile)

    companion object {
        private val SENSITIVE_HOME_SEGMENTS = setOf(
            ".ssh", ".gnupg", ".aws", ".config", ".claude", ".codex", ".dsh", ".npm", ".netrc",
            "oauth", "credentials", "tokens", ".local/share/keyrings", "keyrings", ".kube", ".docker",
        )

        fun isWithinOrEqual(child: File, parent: File): Boolean {
            val c = child.absoluteFile.toPath().normalize()
            val p = parent.absoluteFile.toPath().normalize()
            return c.startsWith(p)
        }

        fun deleteRecursively(file: File) {
            if (!file.exists()) return
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        }
    }
}
