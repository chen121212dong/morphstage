package io.github.morphstage.app

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.viewinterop.AndroidView
import io.github.morphstage.app.browser.EdgeToEdgeDisplayController
import io.github.morphstage.app.browser.MainStageWebView
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.StartupPhase
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var app: MorphStageApplication
    private var kernelClient: KernelClient? = null
    private var stageWebView: MainStageWebView? = null
    private var rescue: RescueActions? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MorphStageApplication
        enableEdgeToEdge()
        configureOriginOsHighRefresh()
        recordDeviceBaseline()
        attachStageReloadListener()
        kernelClient = app.runtime.createKernelClient()

        val actions = RescueActions(app.runtime, app.automation) { kernelClient }
        rescue = actions

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = ComposeColor.Transparent) {
                    MorphStageHost(actions)
                }
            }
        }
        app.runtime.logger.info("app", "MainActivity created")
    }

    @Composable
    private fun MorphStageHost(actions: RescueActions) {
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
                    ).also { webView ->
                        stageWebView = webView
                        webView.registerMainStageBridges()
                        val start = System.currentTimeMillis()
                        if (webView.loadLocalStage()) {
                            app.runtime.metrics.record(StartupPhase.WEBVIEW_LOAD, 0, "load-started")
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
            )
        }
    }

    /** Receives kernel stage.reload events and asks the WebView to hot-reload. */
    private fun attachStageReloadListener() {
        kernelClient?.addEventListener { event ->
            if (event.type == "stage.reload") {
                runOnUiThread { stageWebView?.reloadStage("kernel-event") }
            }
        }
    }

    override fun onDestroy() {
        stageWebView?.destroy()
        stageWebView = null
        kernelClient?.close()
        kernelClient = null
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

/** Small holder so BuildConfig does not need to be generated in unit tests. */
object BuildConfigVersion {
    const val VERSION = "0.1.0-stage0"
}
