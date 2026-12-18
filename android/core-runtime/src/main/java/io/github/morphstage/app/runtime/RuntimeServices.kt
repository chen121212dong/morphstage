package io.github.morphstage.app.runtime

import java.io.File

/**
 * Convenience container wiring the Stage 0 runtime components for one app process.
 * It performs no network activity at construction time.
 */
class RuntimeServices(
    val partitions: StoragePartitionManager,
    val logger: DiagnosticsLogger,
    val exporter: DiagnosticsExporter,
    val metrics: StartupMetricsTracker,
    val git: WorkspaceGitManager,
    val proot: ProotLauncher,
) {
    /**
     * Process-stable kernel auth token. The PRoot kernel is started with this token and keeps
     * running across Activity recreation; a fresh random token per client would make every
     * health check and stage session fail after rotation.
     */
    val kernelToken: String = KernelClient.generateToken()

    fun createKernelClient(baseUrl: String = KernelClient.DEFAULT_BASE_URL, token: String? = null): KernelClient =
        KernelClient(baseUrl = baseUrl, authToken = token ?: kernelToken, logger = logger)

    companion object {
        fun create(rootDir: File): RuntimeServices {
            val partitions = StoragePartitionManager(rootDir)
            partitions.ensureAllDirectories()
            val logger = DiagnosticsLogger(partitions.diagnostics)
            val exporter = DiagnosticsExporter(partitions, logger)
            val metrics = StartupMetricsTracker(logger)
            val git = WorkspaceGitManager(partitions, logger)
            val proot = ProotLauncher(partitions, logger)
            return RuntimeServices(partitions, logger, exporter, metrics, git, proot)
        }
    }
}
