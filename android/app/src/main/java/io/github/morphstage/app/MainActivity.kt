package io.github.morphstage.app

import android.content.res.Configuration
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    @Volatile private var localStageLoaded = false
    private val webViewCrashLock = Any()
    private var webViewRenderCrash: String? = null
    private var lastStageError: String? = null
    private var webViewGeneration by mutableStateOf(0)
    @Volatile private var darkStatusBarIcons = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MorphStageApplication
        enableEdgeToEdge()
        configureOriginOsHighRefresh()
        recordDeviceBaseline()
        val actions = RescueActions(
            runtime = app.runtime,
            automation = app.automation,
            kernelProvider = { app.kernelClient },
            onForceRestart = {
                app.forceRestartRuntime { ok, msg ->
                    if (ok && !isFinishing && !isDestroyed) mainHandler.post {
                        localStageLoaded = false
                        stageWebView?.reloadStage("force-restart")
                    }
                    if (!ok) mainHandler.post {
                        lastStageError = msg.ifBlank { "PRoot 重启失败" }
                    }
                }
                "PRoot 已请求重启"
            },
        )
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

    private fun onRestartCompleted(ok: Boolean, reason: String) {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            if (ok) {
                localStageLoaded = false
                lastStageError = null
                synchronized(webViewCrashLock) { webViewRenderCrash = null }
                app.runtime.logger.info("app", "Runtime restarted from $reason")
                webViewGeneration++
            } else {
                // Setting lastStageError is not observable by Compose; surface the failure
                // through bootUiState.error so RescuePanel definitely opens with the message.
                lastStageError = "PRoot 重启失败"
                app.runtime.logger.warn("app", "Runtime restart failed from $reason")
            }
        }
    }

    @Composable
    private fun MorphStageHost(actions: RescueActions) {
        var bootState by remember { mutableStateOf(app.bootUiState) }
        var stageError by remember { mutableStateOf<String?>(null) }
        var forceExpanded by remember { mutableStateOf(false) }
        var lastErrorState by remember { mutableStateOf<String?>(null) }
        val currentRootView = LocalView.current

        DisposableEffect(Unit) {
            val listener: (io.github.morphstage.app.runtime.BootUiState) -> Unit = { state ->
                runOnUiThread { bootState = state }
            }
            app.addBootListener(listener)
            onDispose { app.removeBootListener(listener) }
        }

        LaunchedEffect(currentRootView) {
            ViewCompat.setOnApplyWindowInsetsListener(currentRootView) { _, insets ->
                applyInsetsToStage(insets)
                insets
            }
            ViewCompat.requestApplyInsets(currentRootView)
        }

        val activeError: String? = stageError ?: lastErrorState
        Box(modifier = Modifier.fillMaxSize()) {
            // Main stage WebView is the bottom layer; the native rescue panel is always above it.
            key(webViewGeneration) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    synchronized(webViewCrashLock) { webViewRenderCrash = null }
                    MainStageWebView(
                        context = context,
                        kernelClientProvider = { kernelClient },
                        logger = app.runtime.logger,
                        metrics = app.runtime.metrics,
                        onStatusBarStyleChanged = { darkIcons ->
                            darkStatusBarIcons = darkIcons
                            runOnUiThread {
                                EdgeToEdgeDisplayController.applyStatusBarIconStyle(window, darkIcons)
                            }
                        },
                        onRestartProotRequested = {
                            app.forceRestartRuntime { ok, _ -> onRestartCompleted(ok, "bridge-restart") }
                        },
                        onRenderCrash = { reason ->
                            synchronized(webViewCrashLock) { webViewRenderCrash = reason }
                            runOnUiThread {
                                stageError = "WebView 渲染进程异常：$reason"
                                lastErrorState = stageError
                                forceExpanded = true
                            }
                        },
                        onLoadError = { reason ->
                            runOnUiThread {
                                stageError = reason
                                lastErrorState = reason
                                forceExpanded = true
                            }
                        },
                    ).also { webView ->
                        stageWebView = webView
                        localStageLoaded = false
                        runCatching { ViewCompat.requestApplyInsets(window.decorView) }
                        webView.registerMainStageBridges()
                        val loading = app.bootUiState.ready && webView.loadLocalStage { ok, err ->
                            localStageLoaded = ok
                            if (!ok) {
                                lastStageError = err
                                runOnUiThread {
                                    stageError = err ?: "主舞台加载失败"
                                    lastErrorState = stageError
                                    forceExpanded = true
                                }
                            } else {
                                runOnUiThread {
                                    stageError = null
                                    lastErrorState = null
                                    forceExpanded = false
                                }
                            }
                        }
                        if (loading) {
                            app.runtime.metrics.record(StartupPhase.WEBVIEW_LOAD, 0, "boot-ready")
                        }
                    }
                },
                onRelease = { webView ->
                    val wasCurrent = stageWebView === webView
                    if (wasCurrent) {
                        stageWebView = null
                        localStageLoaded = false
                    }
                    runCatching { webView.detachKernelEvents() }
                    runCatching { webView.destroy() }
                },
            )
            }
            RescuePanel(
                actions = actions,
                modifier = Modifier.fillMaxSize(),
                onReloadWebView = {
                    val crashed = synchronized(webViewCrashLock) { webViewRenderCrash != null }
                    stageError = null
                    lastErrorState = null
                    forceExpanded = false
                    synchronized(webViewCrashLock) { webViewRenderCrash = null }
                    lastStageError = null
                    localStageLoaded = false
                    if (crashed) {
                        webViewGeneration++
                    } else {
                        stageWebView?.reloadStage("rescue-panel")
                    }
                },
                onRestartProot = { actions.restartProot() },
                onRollback = { actions.rollbackGit() },
                onExport = { actions.exportDiagnostics() },
                bootMessage = bootState.progress?.let { formatBootProgress(it) },
                bootError = bootState.error ?: activeError,
                bootReady = bootState.ready,
                forceExpanded = forceExpanded,
                onRetryBoot = {
                    if (bootState.ready) {
                        app.forceRestartRuntime { ok, _ -> onRestartCompleted(ok, "retry-boot") }
                    } else {
                        app.retryBootstrap()
                    }
                },
                onRestartProotAsync = { callback ->
                    app.forceRestartRuntime { ok, msg ->
                        onRestartCompleted(ok, "rescue-async-restart")
                        callback(ok, msg)
                    }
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
                    val loaded = stageWebView?.loadLocalStage { ok, err ->
                        localStageLoaded = ok
                        if (!ok) {
                            lastStageError = err
                            runOnUiThread {
                                stageError = stageError ?: err ?: "主舞台加载失败"
                                lastErrorState = stageError
                                forceExpanded = true
                            }
                        } else {
                            runOnUiThread {
                                stageError = null
                                lastErrorState = null
                                forceExpanded = false
                            }
                        }
                    } == true
                    if (loaded) {
                        app.runtime.metrics.record(StartupPhase.WEBVIEW_LOAD, 0, "boot-ready")
                    }
                }
            }
        }
    }

    private fun applyInsetsToStage(insets: WindowInsetsCompat) {
        val webView = stageWebView ?: return
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        runCatching { webView.applyStatusBarInsets(bars.top, bars.bottom) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        app.runtime.logger.info("display", "Configuration changed", mapOf(
            "orientation" to newConfig.orientation,
            "uiMode" to newConfig.uiMode,
        ))
        runCatching {
            EdgeToEdgeDisplayController.enableEdgeToEdge(window, darkStatusBarIcons = darkStatusBarIcons)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            EdgeToEdgeDisplayController.applyHighestRefreshRate(window)
        }.onFailure { t ->
            app.runtime.logger.warn("display", "Reconfigure failed", mapOf("error" to t.message))
        }
        stageWebView?.let { webView ->
            val root = window.decorView
            ViewCompat.requestApplyInsets(root)
            val params = webView.rootWindowInsets
            if (params != null) {
                val bars = WindowInsetsCompat.toWindowInsetsCompat(params, root)
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                runCatching { webView.applyStatusBarInsets(bars.top, bars.bottom) }
            }
        }
    }

    override fun onDestroy() {
        localStageLoaded = false
        val webView = stageWebView
        stageWebView = null
        runCatching { webView?.detachKernelEvents() }
        runCatching { webView?.destroy() }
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
            val fallbackRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.refreshRate
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay?.refreshRate
            }
            app.runtime.logger.info("display", "Display baseline captured", mapOf(
                "refreshRateHz" to (appliedRate ?: fallbackRate ?: 60f),
            ))
        }.onFailure { t ->
            app.runtime.logger.warn("display", "High refresh configuration failed", mapOf(
                "error" to (t.message ?: t.javaClass.simpleName),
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
