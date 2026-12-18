package io.github.morphstage.app

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.viewinterop.AndroidView
import io.github.morphstage.app.browser.EdgeToEdgeDisplayController
import io.github.morphstage.app.browser.MainStageWebView
import io.github.morphstage.app.runtime.BootProgress
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.StartupPhase

class MainActivity : ComponentActivity() {
    private lateinit var app: MorphStageApplication
    private val kernelClient: KernelClient get() = app.kernelClient
    private var stageWebView: MainStageWebView? = null
    private var rescue: RescueActions? = null
    private var localStageLoaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MorphStageApplication
        enableEdgeToEdge()
        configureOriginOsHighRefresh()
        recordDeviceBaseline()
        val actions = RescueActions(app.runtime, app.automation) { app.kernelClient }
        rescue = actions

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = ComposeColor.Transparent) {
                    MorphStageHost(actions)
                }
            }
        }
        // One process-wide bootstrap: Activity recreation does not restart PRoot or lose the
        // in-flight download/health state.
        app.ensureBootstrapStarted()
        app.runtime.logger.info("app", "MainActivity created")
    }

    @Composable
    private fun MorphStageHost(actions: RescueActions) {
        var bootState by remember { mutableStateOf(app.bootUiState) }
        DisposableEffect(Unit) {
            val listener: (io.github.morphstage.app.runtime.BootUiState) -> Unit = { state ->
                runOnUiThread { bootState = state }
            }
            app.addBootListener(listener)
            onDispose { app.removeBootListener(listener) }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            // Main stage WebView is the bottom layer; the native rescue panel is always above it.
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    MainStageWebView(
                        context = context,
                        kernelClientProvider = { kernelClient },
                        logger = app.runtime.logger,
                        metrics = app.runtime.metrics,
                        onStatusBarStyleChanged = { darkIcons ->
                            runOnUiThread {
                                EdgeToEdgeDisplayController.applyStatusBarIconStyle(window, darkIcons)
                            }
                        },
                    ).also { webView ->
                        stageWebView = webView
                        localStageLoaded = false
                        webView.registerMainStageBridges()
                        if (app.bootUiState.ready && webView.loadLocalStage()) {
                            localStageLoaded = true
                            app.runtime.metrics.record(StartupPhase.WEBVIEW_LOAD, 0, "boot-ready")
                        }
                    }
                },
            )
            RescuePanel(
                actions = actions,
                modifier = Modifier.fillMaxSize(),
                onReloadWebView = {
                    stageWebView?.reloadStage("rescue-panel")
                },
                onRestartProot = { actions.restartProot() },
                onRollback = { actions.rollbackGit() },
                onExport = { actions.exportDiagnostics() },
                bootMessage = bootState.progress?.let { formatBootProgress(it) },
                bootError = bootState.error,
                bootReady = bootState.ready,
                onRetryBoot = {
                    app.retryBootstrap()
                },
            )
            if (!bootState.ready && bootState.error == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        bootState.progress?.let { formatBootProgress(it) } ?: "正在启动内核…",
                        color = ComposeColor.White,
                    )
                }
            }
            LaunchedEffect(bootState.ready) {
                if (bootState.ready && !localStageLoaded) {
                    val loaded = stageWebView?.loadLocalStage() == true
                    if (loaded) {
                        localStageLoaded = true
                        app.runtime.metrics.record(StartupPhase.WEBVIEW_LOAD, 0, "boot-ready")
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        localStageLoaded = false
        stageWebView?.destroy()
        stageWebView = null
        super.onDestroy()
    }

    private fun recordDeviceBaseline() {
        val refreshRate = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.refreshRate
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.refreshRate
            }
        }.getOrNull()
        app.runtime.metrics.setDeviceBaseline(
            io.github.morphstage.app.runtime.DeviceBaseline(
                manufacturer = Build.MANUFACTURER,
                model = Build.MODEL,
                androidVersion = Build.VERSION.RELEASE,
                sdkInt = Build.VERSION.SDK_INT,
                romDescription = "${Build.MANUFACTURER} ${Build.DISPLAY}",
                displayRefreshRateHz = refreshRate,
                appVersion = BuildConfigVersion.VERSION,
            )
        )
    }

    private fun configureOriginOsHighRefresh() {
        runCatching {
            EdgeToEdgeDisplayController.enableEdgeToEdge(window, darkStatusBarIcons = false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            val appliedRate = EdgeToEdgeDisplayController.applyHighestRefreshRate(window)
            // OriginOS exposes high refresh rates via supported display modes; record the selected one.
            app.runtime.logger.info("display", "Display baseline captured", mapOf(
                "refreshRateHz" to (appliedRate ?: display?.refreshRate ?: 60f),
            ))
        }
    }
}

private fun formatBootProgress(progress: BootProgress): String {
    val base = "${progress.stage.label}：${progress.message}"
    if (progress.totalBytes <= 0) return base
    val mb = 1024.0 * 1024.0
    return "$base（${"%.1f".format(progress.downloadedBytes / mb)} / ${"%.1f".format(progress.totalBytes / mb)} MB）"
}


/** Small holder so BuildConfig does not need to be generated in unit tests. */
object BuildConfigVersion {
    const val VERSION = "0.1.0-stage0"
}
