package io.github.morphstage.app.runtime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Boot steps exposed to UI so a failure can be pointed at the exact stage. */
enum class BootStage(val label: String) {
    INSTALL_ASSETS("解包运行资产"),
    CHECK_ROOTFS("检查系统底座"),
    DOWNLOAD_ROOTFS("下载并校验 rootfs"),
    LOCATE_BINARIES("定位 PRoot 内核"),
    START_PROOT("启动 PRoot + Node 内核"),
    WAIT_KERNEL("等待内核 HTTP 就绪"),
    CONNECT_KERNEL("连接内核 WebSocket"),
    LOAD_STAGE("加载主舞台"),
    READY("主舞台已就绪"),
}

data class BootProgress(
    val stage: BootStage,
    val message: String,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

data class BootResult(
    val ready: Boolean,
    val stage: BootStage,
    val message: String,
)

/** UI-facing snapshot of the single process-wide bootstrap. */
data class BootUiState(
    val progress: BootProgress? = null,
    val error: String? = null,
    val ready: Boolean = false,
)

/**
 * Stage 0 heart boot orchestration:
 * install assets -> ensure rootfs -> locate real PRoot/loader -> start PRoot+Node ->
 * wait for authenticated health -> open WebSocket. Runs off the main thread via [run].
 */
class RuntimeBootstrapper(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val metrics: StartupMetricsTracker,
    private val assetInstaller: RuntimeAssetInstaller,
    private val rootfsFactory: (RootfsManifest, (Long, Long) -> Unit) -> RootfsProvider,
    private val launcher: ProotLauncher = ProotLauncher(partitions, logger),
    private val processFactory: ((List<String>, Map<String, String>, File?) -> ProotLauncher.ManagedProcess)? = null,
    private val nativeLibraryDir: File? = null,
    private val kernelPort: Int = KernelClient.DEFAULT_PORT,
    private val kernelClientProvider: () -> KernelClient,
    private val connectKernel: (KernelClient) -> Unit = { it.connect() },
    private val healthCheck: (KernelClient) -> Boolean = { client ->
        client.health(quiet = true).let { it.success && it.value?.ok == true }
    },
    private val onProgress: (BootProgress) -> Unit = {},
    private val healthPollAttempts: Int = 120,
    private val healthPollIntervalMs: Long = 250L,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val dnsServersProvider: () -> List<String> = { emptyList() },
    private val guestUidProvider: () -> Int = { -1 },
    private val forceReinstallRuntime: Boolean = false,
    private val previousKernelPid: Long? = null,
    private val healthPidProvider: (KernelClient) -> Long? = { client ->
        client.health(quiet = true).takeIf { it.success && it.value?.ok == true }?.value?.pid
    },
) {
    fun run(): BootResult {
        var stage = BootStage.INSTALL_ASSETS
        var unconfirmedAssetsInstalled = false
        fun fail(at: BootStage, message: String, cause: Throwable? = null): BootResult {
            if (unconfirmedAssetsInstalled) {
                if (launcher.state() != ProotState.STOPPED) runCatching { launcher.stop(500) }
                runCatching { assetInstaller.rollbackUnconfirmedInstall() }.onFailure { rollbackError ->
                    logger.error("bootstrap", "Unable to restore previous runtime assets", mapOf(
                        "error" to (rollbackError.message ?: rollbackError.javaClass.simpleName),
                    ))
                }
                unconfirmedAssetsInstalled = false
            }
            logger.error("bootstrap", "Startup failed at $at", mapOf(
                "stage" to at.name, "message" to message, "cause" to cause?.javaClass?.simpleName,
            ))
            onProgress(BootProgress(at, message))
            return BootResult(false, at, message)
        }
        try {
            // A forced reinstall must not swap /runtime files underneath a live PRoot: stop it
            // first so the freshly installed kernel/stage is what actually starts.
            if (forceReinstallRuntime && launcher.state() != ProotState.STOPPED) {
                logger.info("bootstrap", "Force reinstall requested; stopping current PRoot before asset swap")
                launcher.stop(1500)
            }
            val alreadyRunning = launcher.state() == ProotState.RUNNING
            val installed = if (alreadyRunning && !forceReinstallRuntime) {
                stage = BootStage.INSTALL_ASSETS
                onProgress(BootProgress(stage, "PRoot 已在运行，复用已安装资产"))
                assetInstaller.installedSnapshot()
                    ?: return fail(stage, "PRoot 运行中但运行资产快照缺失；请重启应用")
            } else {
                onProgress(BootProgress(stage, "解包内核与出厂主舞台资产"))
                assetInstaller.install().also { unconfirmedAssetsInstalled = true }
            }

            stage = BootStage.CHECK_ROOTFS
            onProgress(BootProgress(stage, "校验 rootfs 清单"))
            val manifest = try {
                RootfsManifest.parse(installed.manifestJson)
            } catch (e: RootfsManifestException) {
                return fail(stage, e.message ?: "rootfs 清单未就绪（未发布镜像/待配置）", e)
            }

            // Crash-recovery: if power loss or process death interrupted an earlier rootfs swap,
            // restore intact rootfs-base.prev before attempting any network download.
            if (!alreadyRunning && !isRootfsUsable(partitions.rootfsBase) && isRootfsUsable(partitions.rootfsPrev)) {
                logger.warn("bootstrap", "Recovering rootfs-base from rootfs-base.prev after interrupted swap")
                StoragePartitionManager.deleteRecursively(partitions.rootfsBase)
                if (!partitions.rootfsPrev.renameTo(partitions.rootfsBase)) {
                    throw IOException("无法恢复 rootfs-base.prev，保留备份并停止启动")
                }
            }

            if (!alreadyRunning && needsRootfsDownloadOrUpgrade(partitions.rootfsBase, manifest)) {
                stage = BootStage.DOWNLOAD_ROOTFS
                val upgrading = isRootfsUsable(partitions.rootfsBase)
                onProgress(BootProgress(stage, if (upgrading) "升级系统底座：下载并校验新版 rootfs" else "首次启动：下载并校验 rootfs"))
                val manager = rootfsFactory(manifest) { downloaded, total ->
                    onProgress(BootProgress(stage, "下载 rootfs", downloaded, total))
                }
                manager.downloadAndActivate()
                if (!isRootfsUsable(partitions.rootfsBase)) {
                    return fail(stage, "rootfs 解包后缺少 glibc arm64 动态加载器")
                }
                writeRootfsMarker(partitions.rootfsBase, manifest)
            }
            if (!alreadyRunning) ensureRootfsLayout(partitions.rootfsBase)

            stage = BootStage.LOCATE_BINARIES
            onProgress(BootProgress(stage, "定位 PRoot 可执行文件与 loader"))
            val executable = launcher.locateProotBinary(nativeLibraryDir)
                ?: return fail(stage, "缺少 PRoot 可执行文件（libproot.so 未打包）")
            val loader = launcher.locateLoader(nativeLibraryDir)
                ?: return fail(stage, "缺少 PRoot loader（libproot-loader.so 未打包）")
            val kernelEntry = kernelEntryPath(installed.kernelDir)
                ?: return fail(stage, "内核入口缺失（期望 kernel/index.js 或 kernel/src/index.ts）")
            // A real Android install may extract libproot.so without an execute bit.
            executable.setExecutable(true, false)
            loader.setExecutable(true, false)
            if (alreadyRunning || launcher.state() == ProotState.RUNNING) {
                // Already running (e.g. retry after only WebView/health failed): reuse it.
            } else {
                stage = BootStage.START_PROOT
                onProgress(BootProgress(stage, "启动 PRoot + Node 内核"))
                val client = kernelClientProvider()
                val config = ProotStartConfig(
                    executable = executable,
                    loader = loader,
                    rootfs = partitions.rootfsBase,
                    hostRoot = partitions.rootDir,
                    bindings = launcher.defaultBindings(),
                    command = commandFor(kernelEntry),
                    environment = kernelEnvironment(client.token),
                    workDir = partitions.workspace,
                )
                val startedAt = metrics.start()
                val factory = processFactory
                val result = if (factory != null) {
                    launcher.start(config, factory)
                } else {
                    launcher.start(config)
                }
                if (!result.started) return fail(stage, result.message)
                metrics.end(StartupPhase.PROOT_START, startedAt, "bootstrap")
            }

            stage = BootStage.WAIT_KERNEL
            onProgress(BootProgress(stage, "等待内核健康检查就绪"))
            val client = kernelClientProvider()
            val healthStartedAt = metrics.start()
            val healthFailure = waitForHealth(client)
            if (healthFailure != null) {
                // Do not leave a half-dead PRoot behind: a retry should start clean.
                runCatching { launcher.stop(500) }
                return fail(stage, healthFailure)
            }
            metrics.end(StartupPhase.NODE_READY, healthStartedAt, "health-poll")

            stage = BootStage.CONNECT_KERNEL
            onProgress(BootProgress(stage, "建立内核 WebSocket"))
            connectKernel(client)
            if (unconfirmedAssetsInstalled) {
                assetInstaller.confirmInstalledRuntimeHealthy()
                unconfirmedAssetsInstalled = false
            }

            stage = BootStage.READY
            onProgress(BootProgress(stage, "内核已就绪，加载主舞台"))
            return BootResult(true, stage, "内核与主舞台已就绪")
        } catch (t: Throwable) {
            return fail(stage, t.message ?: t.javaClass.simpleName, t)
        }
    }

    /** The cloud-built rootfs ships Debian's loader as a symlink to the real multiarch file. */
    private fun isRootfsUsable(root: File): Boolean {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return runCatching {
            val paths = java.nio.file.Files.walk(root.toPath())
            try {
                paths.anyMatch { path ->
                    val name = path.fileName?.toString() ?: return@anyMatch false
                    java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                        (name.startsWith("ld-linux-aarch64") || name.startsWith("ld-2."))
                }
            } finally {
                paths.close()
            }
        }.getOrDefault(false)
    }

    /**
     * Checks whether rootfs is missing or stale compared to the packaged APK manifest.
     * - If `.morphstage-rootfs.json` exists, upgrades whenever its `sha256` differs from `manifest.sha256`.
     * - If no marker exists (legacy Stage 0 rootfs or test fixture), upgrades when `manifest.version`
     *   advances beyond `stage0-rootfs-v1`, otherwise stamps the marker on first boot.
     */
    private fun needsRootfsDownloadOrUpgrade(root: File, manifest: RootfsManifest): Boolean {
        if (!isRootfsUsable(root)) return true
        val marker = File(root, RootfsManager.ROOTFS_MARKER_FILE)
        if (!Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (manifest.version != LEGACY_STAGE0_ROOTFS_VERSION) {
                logger.info("bootstrap", "Legacy rootfs lacks version marker; triggering upgrade", mapOf(
                    "targetVersion" to manifest.version,
                ))
                return true
            }
            writeRootfsMarker(root, manifest)
            return false
        }
        val installedSha = runCatching {
            com.google.gson.JsonParser.parseString(
                RootfsConfigFiles.read(root, RootfsManager.ROOTFS_MARKER_FILE) ?: return@runCatching null,
            ).asJsonObject
                .get("sha256")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase()
        }.getOrNull()
        val expectedSha = manifest.sha256.trim().lowercase()
        if (installedSha != expectedSha) {
            logger.info("bootstrap", "Rootfs SHA-256 changed; scheduling atomic upgrade", mapOf(
                "targetVersion" to manifest.version,
            ))
            return true
        }
        return false
    }

    private fun writeRootfsMarker(root: File, manifest: RootfsManifest) {
        val obj = com.google.gson.JsonObject().apply {
            addProperty("version", manifest.version)
            addProperty("sha256", manifest.sha256.lowercase())
            addProperty("nodeVersion", manifest.nodeVersion)
            addProperty("activatedAtMs", System.currentTimeMillis())
        }
        RootfsConfigFiles.write(root, RootfsManager.ROOTFS_MARKER_FILE, obj.toString())
    }

    /** Ensures bind targets, writable dirs, hosts, dynamic DNS resolv.conf, and guest passwd entry exist. */
    private fun ensureRootfsLayout(root: File) {
        listOf(
            "dev", "proc", "sys", "tmp", "etc", "workspace", "workspace/plugins", "workspace/shell",
            "data", "home/user", "diagnostics", "runtime",
        ).forEach { relative ->
            RootfsConfigFiles.ensureDirectory(root, relative)
        }
        ensureGuestNetworkConfig(root)
        ensureGuestPasswdEntry(root)
    }

    private fun ensureGuestNetworkConfig(root: File) {
        val existingHosts = RootfsConfigFiles.read(root, "etc/hosts").orEmpty()
        val hasLocalhost = existingHosts.lineSequence().any { line ->
            val fields = line.substringBefore('#').trim().split(Regex("\\s+"))
            fields.firstOrNull() == "127.0.0.1" && "localhost" in fields.drop(1)
        }
        if (!hasLocalhost) {
            val prefix = existingHosts.trimEnd().let { if (it.isEmpty()) "" else "$it\n" }
            RootfsConfigFiles.write(root, "etc/hosts", "${prefix}127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        }

        val dynamicDns = runCatching { dnsServersProvider() }.getOrDefault(emptyList())
            .map { it.trim().substringBefore('%') }
            .filter(::isDnsAddress)
        val orderedDns = linkedSetOf<String>().apply {
            addAll(dynamicDns)
            addAll(FALLBACK_DNS_SERVERS)
        }
        RootfsConfigFiles.write(root, "etc/resolv.conf", orderedDns.joinToString("\n", postfix = "\n") { "nameserver $it" })
    }

    private fun isDnsAddress(address: String): Boolean {
        if (address.contains(':')) {
            // Restrict to numeric IPv6 syntax before parsing; no hostname/DNS lookup is performed.
            if (!VALID_DNS_IP_REGEX.matches(address)) return false
            return runCatching { java.net.InetAddress.getByName(address) is java.net.Inet6Address }.getOrDefault(false)
        }
        val octets = address.split('.')
        return octets.size == 4 && octets.all { octet ->
            octet.isNotEmpty() && octet.all { it in '0'..'9' } && (octet.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun ensureGuestPasswdEntry(root: File) {
        val uid = runCatching { guestUidProvider() }.getOrDefault(-1)
        val current = RootfsConfigFiles.read(root, "etc/passwd")
            ?: "root:x:0:0:root:/root:/bin/bash\n"
        val lines = current.lineSequence().filter { it.isNotEmpty() }.toList()
        val exists = lines.any { line ->
            val fields = line.split(':')
            fields.size >= 7 && if (uid >= 0) fields[2].toIntOrNull() == uid else fields[0] == "user"
        }
        if (exists) return
        // Unknown UID is used only by JVM callers; retain a usable user entry in that case too.
        val guestUid = uid.takeIf { it >= 0 } ?: 1000
        val retained = lines.filterNot { it.substringBefore(':') == "user" }
        val entry = "user:x:$guestUid:$guestUid:MorphStage:/home/user:/bin/bash"
        RootfsConfigFiles.write(root, "etc/passwd", (retained + entry).joinToString("\n", postfix = "\n"))
    }

    private fun waitForHealth(client: KernelClient): String? {
        var lastStalePid: Long? = null
        repeat(healthPollAttempts.coerceAtLeast(1)) { attempt ->
            val stateBefore = launcher.state()
            if (stateBefore == ProotState.FAILED || stateBefore == ProotState.STOPPED) {
                return formatExitFailure(stateBefore)
            }
            if (healthCheck(client)) {
                val stateAfter = launcher.state()
                if (stateAfter == ProotState.FAILED || stateAfter == ProotState.STOPPED) {
                    return formatExitFailure(stateAfter)
                }
                if (previousKernelPid != null) {
                    val observedPid = runCatching { healthPidProvider(client) }.getOrNull()
                    if (observedPid == null || observedPid == previousKernelPid) {
                        lastStalePid = observedPid
                        if (attempt < healthPollAttempts - 1) runCatching { sleep(healthPollIntervalMs) }
                        return@repeat
                    }
                }
                return null
            }
            val state = launcher.state()
            if (state == ProotState.FAILED || state == ProotState.STOPPED) {
                return formatExitFailure(state)
            }
            if (attempt < healthPollAttempts - 1) runCatching { sleep(healthPollIntervalMs) }
        }
        return if (lastStalePid != null) {
            "检测到旧内核进程（PID $lastStalePid）仍占用端口，新内核未接管"
        } else {
            "内核未在预期时间内就绪（token/端口或 Node 启动失败）"
        }
    }

    private fun formatExitFailure(state: ProotState): String {
        val exit = launcher.lastExit()
        val details = buildList {
            exit?.let { add("exitCode=${it.exitCode}") }
            exit?.signalName?.let { add("signal=$it") }
            val tail = exit?.stderrTail?.takeLast(5)?.filter { it.isNotBlank() }.orEmpty()
            if (tail.isNotEmpty()) add("stderr=${tail.joinToString(" | ")}")
        }.joinToString(", ")
        return if (details.isEmpty()) {
            "内核进程已退出（state=$state），未通过健康检查"
        } else {
            "内核进程已退出（$details）"
        }
    }

    /** Supports both the bundled kernel (index.js) and the raw TypeScript source tree. */
    private fun kernelEntryPath(kernelDir: File): String? = when {
        File(kernelDir, "index.js").exists() -> "/runtime/kernel/index.js"
        File(kernelDir, "src/index.ts").exists() -> "/runtime/kernel/src/index.ts"
        File(kernelDir, "src/index.js").exists() -> "/runtime/kernel/src/index.js"
        else -> null
    }

    private fun commandFor(kernelEntry: String): List<String> = listOf(
        "/usr/bin/node", kernelEntry,
    )

    private fun kernelEnvironment(token: String): Map<String, String> = mapOf(
        "MORPHSTAGE_AUTH_TOKEN" to token,
        "MORPHSTAGE_PORT" to kernelPort.toString(),
        "MORPHSTAGE_ROOT_DIR" to "/runtime",
        "MORPHSTAGE_ROOTFS_DIR" to "/runtime/rootfs-base",
        "MORPHSTAGE_WORKSPACE_DIR" to "/workspace",
        "MORPHSTAGE_PLUGINS_DIR" to "/workspace/plugins",
        "MORPHSTAGE_SHELL_DIR" to "/workspace/shell",
        "MORPHSTAGE_DATA_DIR" to "/data",
        "MORPHSTAGE_HOME_DIR" to "/home/user",
        "MORPHSTAGE_DIAGNOSTICS_DIR" to "/diagnostics",
        "MORPHSTAGE_BUILTIN_STAGE_DIR" to "/runtime/plugins-builtin/default-stage",
        "TMPDIR" to "/tmp",
    )

    companion object {
        val DEFAULT_COMMAND = listOf(
            "/usr/bin/node", "/runtime/kernel/index.js",
        )
        private const val LEGACY_STAGE0_ROOTFS_VERSION = "stage0-rootfs-v1"
        private val FALLBACK_DNS_SERVERS = listOf("223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8")
        private val VALID_DNS_IP_REGEX = Regex("^[0-9a-fA-F.:]+$")
    }
}
