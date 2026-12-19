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
                runCatching { runtime.proot.stop(1500) }
                // Drop the old client's reconnect loop, then create a fresh one so the
                // restarted kernel gets a clean WebSocket handshake.
                runCatching { kernelClient.close() }
                kernelClient = runtime.createKernelClient()
                restartRequested = false
                val result = runCatching { createBootstrapper(forceReinstallRuntime = true).run() }.getOrElse { t ->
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

    private fun createBootstrapper(forceReinstallRuntime: Boolean = false): RuntimeBootstrapper {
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
        )
    }
}
