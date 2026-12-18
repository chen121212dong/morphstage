package io.github.morphstage.app.runtime

import java.io.File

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
) {
    fun run(): BootResult {
        var stage = BootStage.INSTALL_ASSETS
        fun fail(at: BootStage, message: String, cause: Throwable? = null): BootResult {
            logger.error("bootstrap", "Startup failed at $at", mapOf(
                "stage" to at.name, "message" to message, "cause" to cause?.javaClass?.simpleName,
            ))
            onProgress(BootProgress(at, message))
            return BootResult(false, at, message)
        }
        try {
            val alreadyRunning = launcher.state() == ProotState.RUNNING
            val installed = if (alreadyRunning) {
                stage = BootStage.INSTALL_ASSETS
                onProgress(BootProgress(stage, "PRoot 已在运行，复用已安装资产"))
                assetInstaller.installedSnapshot()
                    ?: return fail(stage, "PRoot 运行中但运行资产快照缺失；请重启应用")
            } else {
                onProgress(BootProgress(stage, "解包内核与出厂主舞台资产"))
                assetInstaller.install()
            }

            stage = BootStage.CHECK_ROOTFS
            onProgress(BootProgress(stage, "校验 rootfs 清单"))
            val manifest = try {
                RootfsManifest.parse(installed.manifestJson)
            } catch (e: RootfsManifestException) {
                return fail(stage, e.message ?: "rootfs 清单未就绪（未发布镜像/待配置）", e)
            }

            if (!alreadyRunning && !isRootfsUsable(partitions.rootfsBase)) {
                stage = BootStage.DOWNLOAD_ROOTFS
                onProgress(BootProgress(stage, "首次启动：下载并校验 rootfs"))
                val manager = rootfsFactory(manifest) { downloaded, total ->
                    onProgress(BootProgress(stage, "下载 rootfs", downloaded, total))
                }
                manager.downloadAndActivate()
                if (!isRootfsUsable(partitions.rootfsBase)) {
                    return fail(stage, "rootfs 解包后缺少 glibc arm64 动态加载器")
                }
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

            stage = BootStage.READY
            onProgress(BootProgress(stage, "内核已就绪，加载主舞台"))
            return BootResult(true, stage, "内核与主舞台已就绪")
        } catch (t: Throwable) {
            return fail(stage, t.message ?: t.javaClass.simpleName, t)
        }
    }

    /** The cloud-built rootfs ships Debian's loader as a symlink to the real multiarch file. */
    private fun isRootfsUsable(root: File): Boolean {
        if (!root.exists() || !root.isDirectory) return false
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

    /** Ensures bind targets and writable standard dirs exist even in a minimal cloud rootfs. */
    private fun ensureRootfsLayout(root: File) {
        listOf(
            "dev", "proc", "sys", "tmp", "workspace", "workspace/plugins", "workspace/shell",
            "data", "home/user", "diagnostics", "runtime",
        ).forEach { relative ->
            val dir = File(root, relative)
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                throw java.io.IOException("无法创建 guest 目录：/$relative")
            }
        }
    }

    private fun waitForHealth(client: KernelClient): String? {
        repeat(healthPollAttempts.coerceAtLeast(1)) { attempt ->
            if (healthCheck(client)) return null
            val state = launcher.state()
            if (state == ProotState.FAILED || state == ProotState.STOPPED) {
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
            if (attempt < healthPollAttempts - 1) runCatching { sleep(healthPollIntervalMs) }
        }
        return "内核未在预期时间内就绪（token/端口或 Node 启动失败）"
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
    }
}
