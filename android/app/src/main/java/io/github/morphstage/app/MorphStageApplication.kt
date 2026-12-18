package io.github.morphstage.app

import android.app.Application
import android.os.Build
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

    private fun createBootstrapper(): RuntimeBootstrapper {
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
        )
    }
}
