package io.github.morphstage.app

import android.app.Application
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import io.github.morphstage.app.automation.DegradedAutomationController
import io.github.morphstage.app.automation.Stage0DegradedAutomationController
import io.github.morphstage.app.runtime.BootProgress
import io.github.morphstage.app.runtime.BootResult
import io.github.morphstage.app.runtime.BootStage
import io.github.morphstage.app.runtime.BootUiState
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.RootfsManager
import io.github.morphstage.app.runtime.RuntimeAssetInstaller
import io.github.morphstage.app.runtime.RuntimeBootstrapper
import io.github.morphstage.app.runtime.RuntimeServices
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Application-scoped wiring. Automation is optional and disabled by default. */
class MorphStageApplication : Application() {
    lateinit var runtime: RuntimeServices
        private set
    lateinit var automation: DegradedAutomationController
        private set
    lateinit var kernelClient: KernelClient
        private set
    private val bootListeners = CopyOnWriteArrayList<(BootUiState) -> Unit>()
    private val bootLock = AtomicBoolean(false)
    @Volatile private var bootStarted = false
    @Volatile private var restartRequested = false
    @Volatile var bootUiState: BootUiState = BootUiState()
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = RuntimeServices.create(File(filesDir, "morphstage"))
        automation = Stage0DegradedAutomationController()
        kernelClient = runtime.createKernelClient()
        runtime.logger.info("app", "Application created", mapOf(
            "androidSdk" to android.os.Build.VERSION.SDK_INT,
            "device" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
        ))
    }

    fun addBootListener(listener: (BootUiState) -> Unit) {
        bootListeners.add(listener)
        listener(bootUiState)
    }

    fun removeBootListener(listener: (BootUiState) -> Unit) {
        bootListeners.remove(listener)
    }

    fun ensureBootstrapStarted() {
        if (bootStarted) return
        bootStarted = true
        launchBootstrap()
    }

    fun retryBootstrap() {
        if (bootUiState.ready) return
        if (bootLock.get()) return
        restartRequested = true
        publish(BootUiState())
        launchBootstrap()
    }

    /**
     * Forcefully stops PRoot and boots the kernel again, even when a previous boot
     * succeeded. The native rescue panel uses this when the kernel crashes or hangs
     * after startup. Runs on a background thread; [onComplete] is invoked on that
     * background thread with (success, message).
     */
    fun forceRestartRuntime(onComplete: ((Boolean, String) -> Unit)? = null) {
        if (!bootLock.compareAndSet(false, true)) {
            runCatching { onComplete?.invoke(false, "启动或重启正在进行中，请稍候") }
            return
        }
        if (Build.FINGERPRINT.startsWith("robolectric", ignoreCase = true)) {
            bootLock.set(false)
            publish(BootUiState(progress = null, error = null, ready = false))
            runCatching { onComplete?.invoke(false, "测试环境不启动 PRoot") }
            return
        }
        restartRequested = true
        publish(BootUiState(progress = null, error = null, ready = false))
        Thread({
            var ok = false
            var message = ""
            try {
                runtime.logger.info("bootstrap", "Force restarting PRoot from rescue panel")
                val oldClient = kernelClient
                val oldHealth = runCatching {
                    oldClient.health(quiet = true).takeIf { it.success && it.value?.ok == true }?.value
                }.getOrNull()
                val oldPid = oldHealth?.pid
                // Stop the old WebSocket reconnect loop first, then gracefully shut down the old
                // Node kernel (and fall back to signaling oldPid) before releasing PRoot.
                runCatching { oldClient.close() }
                val stopError = terminatePreviousKernel(oldClient, oldPid, KernelClient.DEFAULT_PORT)
                if (stopError != null) {
                    runtime.logger.error("bootstrap", "Force restart aborted; old kernel still alive", mapOf(
                        "oldPid" to (oldPid ?: -1L),
                        "error" to stopError,
                    ))
                    publish(BootUiState(progress = bootUiState.progress, error = stopError, ready = false))
                    message = stopError
                    return@Thread
                }
                // Rotate auth token per forced restart so no stale orphaned process can satisfy
                // the new generation's health check even in a race.
                runtime.rotateKernelToken()
                kernelClient = runtime.createKernelClient()
                restartRequested = false
                val result = runCatching {
                    createBootstrapper(forceReinstallRuntime = true, previousKernelPid = oldPid).run()
                }.getOrElse { t ->
                    BootResult(false, BootStage.START_PROOT, t.message ?: t.javaClass.simpleName)
                }
                if (result.ready) {
                    runtime.logger.info("bootstrap", "Force restart complete")
                    publish(BootUiState(progress = bootUiState.progress, error = null, ready = true))
                    ok = true
                    message = "PRoot 已重启"
                } else {
                    val error = runtime.logger.sanitizer.sanitize("${result.stage.name}: ${result.message}")
                    runtime.logger.error("bootstrap", "Force restart failed", mapOf(
                        "stage" to result.stage.name, "message" to result.message,
                    ))
                    publish(BootUiState(progress = bootUiState.progress, error = error, ready = false))
                    message = error
                }
            } catch (t: Throwable) {
                val error = runtime.logger.sanitizer.sanitize(t.message ?: t.javaClass.simpleName)
                runtime.logger.error("bootstrap", "Force restart crashed", mapOf("error" to error))
                publish(BootUiState(progress = bootUiState.progress, error = error, ready = false))
                message = error
            } finally {
                bootLock.set(false)
                runCatching { onComplete?.invoke(ok, message) }
            }
        }, "morphstage-force-restart").apply { isDaemon = true; start() }
    }

    private fun publish(state: BootUiState) {
        bootUiState = state
        bootListeners.forEach { runCatching { it(state) } }
    }

    private fun launchBootstrap() {
        if (!bootLock.compareAndSet(false, true)) return
        // Robolectric unit tests never start PRoot or download the rootfs.
        if (Build.FINGERPRINT.startsWith("robolectric", ignoreCase = true)) {
            bootLock.set(false)
            return
        }
        Thread({
            if (restartRequested) {
                runCatching { runtime.proot.stop(800) }
                restartRequested = false
            }
            val result = runCatching { createBootstrapper().run() }.getOrElse { t ->
                BootResult(false, BootStage.INSTALL_ASSETS, t.message ?: t.javaClass.simpleName)
            }
            bootLock.set(false)
            if (result.ready) {
                runtime.logger.info("bootstrap", "Stage 0 boot complete")
                publish(BootUiState(progress = bootUiState.progress, error = null, ready = true))
            } else {
                val error = runtime.logger.sanitizer.sanitize("${result.stage.name}: ${result.message}")
                runtime.logger.error("bootstrap", "Boot failed; rescue panel opened", mapOf(
                    "stage" to result.stage.name, "message" to result.message,
                ))
                publish(BootUiState(progress = bootUiState.progress, error = error, ready = false))
            }
        }, "morphstage-bootstrap").apply { isDaemon = true; start() }
    }

    private fun resolveHostDnsServers(): List<String> = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching emptyList()
        val network = cm.activeNetwork ?: return@runCatching emptyList()
        cm.getLinkProperties(network)?.dnsServers
            ?.mapNotNull { it.hostAddress?.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
    }.getOrDefault(emptyList())

    /**
     * Ensures the previous PRoot tracer AND its child Node kernel have released the loopback port.
     * Returns null when stopped/unreachable, or a descriptive error if the old kernel stays alive.
     */
    private fun terminatePreviousKernel(oldClient: KernelClient, oldPid: Long?, port: Int): String? {
        if (oldPid != null) {
            runCatching { oldClient.shutdown() }
        }
        runCatching { runtime.proot.stop(1500) }
        if (oldPid == null) {
            return null
        }
        if (waitUntilKernelStopped(oldClient, maxAttempts = 15, intervalMs = 100L)) {
            return null
        }
        // Fallback for older kernels without POST /api/v1/shutdown or orphaned PRoot children.
        // PRoot runs under the same Android app UID, so signaling oldPid requires no root/Shizuku.
        if (oldPid > 0L && oldPid <= Int.MAX_VALUE && oldPid.toInt() != Process.myPid()) {
            val currentPid = runCatching {
                oldClient.health(quiet = true).takeIf { it.success && it.value?.ok == true }?.value?.pid
            }.getOrNull()
            if (currentPid == oldPid) {
                runtime.logger.warn("bootstrap", "Old kernel survived shutdown; sending SIGTERM", mapOf("pid" to oldPid))
                runCatching { Process.sendSignal(oldPid.toInt(), POSIX_SIGTERM) }
                if (waitUntilKernelStopped(oldClient, maxAttempts = 10, intervalMs = 100L)) {
                    return null
                }
            }
            val stillPid = runCatching {
                oldClient.health(quiet = true).takeIf { it.success && it.value?.ok == true }?.value?.pid
            }.getOrNull()
            if (stillPid == oldPid) {
                runtime.logger.warn("bootstrap", "Old kernel survived SIGTERM; sending SIGKILL", mapOf("pid" to oldPid))
                runCatching { Process.sendSignal(oldPid.toInt(), Process.SIGNAL_KILL) }
                if (waitUntilKernelStopped(oldClient, maxAttempts = 10, intervalMs = 100L)) {
                    return null
                }
            }
        }
        return "旧内核进程（PID $oldPid）未退出，端口 $port 仍被占用，已中止重启"
    }

    private fun waitUntilKernelStopped(client: KernelClient, maxAttempts: Int, intervalMs: Long): Boolean {
        repeat(maxAttempts.coerceAtLeast(1)) { attempt ->
            val alive = runCatching { client.health(quiet = true).let { it.success && it.value?.ok == true } }.getOrDefault(false)
            if (!alive) return true
            if (attempt < maxAttempts - 1) runCatching { Thread.sleep(intervalMs) }
        }
        return false
    }

    private fun createBootstrapper(
        forceReinstallRuntime: Boolean = false,
        previousKernelPid: Long? = null,
    ): RuntimeBootstrapper {
        val services = runtime
        return RuntimeBootstrapper(
            partitions = services.partitions,
            logger = services.logger,
            metrics = services.metrics,
            assetInstaller = RuntimeAssetInstaller(
                services.partitions, services.logger, AndroidAssetSource(assets),
            ),
            rootfsFactory = { manifest, onProgress ->
                RootfsManager(
                    partitions = services.partitions,
                    logger = services.logger,
                    mirrorUrls = manifest.mirrors,
                    expectedSha256 = manifest.sha256,
                    onProgress = onProgress,
                    rootfsVersion = manifest.version,
                    nodeVersion = manifest.nodeVersion,
                )
            },
            launcher = services.proot,
            nativeLibraryDir = runCatching { applicationInfo.nativeLibraryDir }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let(::File),
            kernelClientProvider = { kernelClient },
            onProgress = { progress ->
                val safe = services.logger.sanitizer.sanitize(progress.message)
                val redacted = BootProgress(progress.stage, safe, progress.downloadedBytes, progress.totalBytes)
                publish(BootUiState(progress = redacted, error = bootUiState.error, ready = false))
            },
            dnsServersProvider = ::resolveHostDnsServers,
            guestUidProvider = { Process.myUid() },
            forceReinstallRuntime = forceReinstallRuntime,
            previousKernelPid = previousKernelPid,
        )
    }

    companion object {
        private const val POSIX_SIGTERM = 15
    }
}
