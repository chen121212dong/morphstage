package io.github.morphstage.app.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.morphstage.app.runtime.DiagnosticsLogger
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.StartupMetricsTracker
import io.github.morphstage.app.runtime.StartupPhase
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors

/**
 * Full-screen local main stage WebView.
 * - Loads the local kernel's authenticated `/stage/` page (cookie is minted via Bearer API).
 * - Receives `stage.reload` and reloads the page, measuring hot-reload duration.
 * - Registers only the controlled [MorphStageBridge] skeleton.
 * - Edge-to-edge: transparent background and no insets consumed.
 */
@SuppressLint("SetJavaScriptEnabled")
class MainStageWebView(
    context: Context,
    private val kernelClientProvider: () -> KernelClient?,
    private val logger: DiagnosticsLogger?,
    private val metrics: StartupMetricsTracker?,
    private val onStatusBarStyleChanged: ((Boolean) -> Unit)? = null,
) : WebView(context) {

    private val bridge: MorphStageBridge
    private var loadStartedAtMs: Long = 0L
    private var lastLoadStartForMetrics: Long = 0L
    private var hotReloadPending: Boolean = false
    private var hotReloadStartedAtMs: Long = 0L
    private var reloadCount: Int = 0
    private var attachedKernel: KernelClient? = null
    private val sessionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "morphstage-stage-session").apply { isDaemon = true }
    }
    private val kernelEventListener: (io.github.morphstage.app.runtime.KernelEvent) -> Unit = { event ->
        if (event.type == "stage.reload") {
            // Runs session refresh on background executor, then posts WebView reload onto UI thread.
            reloadStage("kernel-event")
        }
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webViewClient = StageWebViewClient()
        bridge = MorphStageBridge(
            kernelClientProvider = kernelClientProvider,
            logger = logger,
            metrics = metrics,
            onStageReload = { reloadStage("bridge-request") },
            onRestartProotRequested = { logger?.warn("bridge", "PRoot restart requested from stage bridge") },
            onStatusBarStyleChanged = onStatusBarStyleChanged,
        )
        addJavascriptInterface(bridge, MorphStageBridge.JS_NAME)
        CookieManager.getInstance().setAcceptCookie(true)
        attachKernelEvents()
    }

    /** Subscribes to kernel WS events once per client; stage.reload triggers hot reload. */
    private fun attachKernelEvents() {
        val kernel = kernelClientProvider() ?: return
        if (attachedKernel === kernel) return
        attachedKernel?.removeEventListener(kernelEventListener)
        kernel.addEventListener(kernelEventListener)
        attachedKernel = kernel
    }

    private fun applyStageSessionCookie(kernel: KernelClient, session: io.github.morphstage.app.runtime.KernelCallResult<com.google.gson.JsonObject>) {
        val header = session.cookieHeader ?: return
        val cookie = header.substringBefore(';').trim()
        if (cookie.isNotEmpty()) {
            CookieManager.getInstance().setCookie(kernel.stageUrl(), "$cookie; Path=/; HttpOnly; SameSite=Strict")
            CookieManager.getInstance().flush()
        }
    }

    /** Registers the main-stage bridge boundary explicitly; only this class may register it. */
    fun registerMainStageBridges(boundary: MainStageBridgeBoundary = MainStageBridgeBoundary()): Boolean {
        return boundary.registerBridge(MorphStageBridge.JS_NAME, bridge)
    }

    fun bridge(): MorphStageBridge = bridge

    /**
     * Loads the local stage asynchronously: mints the HttpOnly stage session cookie off the
     * main thread (avoiding NetworkOnMainThreadException on real Android), then posts loadUrl
     * to the UI thread.
     */
    fun loadLocalStage(): Boolean {
        val kernel = kernelClientProvider() ?: run {
            logger?.warn("stage", "Kernel client unavailable; stage not loaded")
            return false
        }
        attachKernelEvents()
        sessionExecutor.execute {
            val session = kernel.createStageSession()
            if (!session.success) {
                logger?.warn("stage", "Stage session bootstrap failed", mapOf("error" to (session.error ?: "unknown")))
                return@execute
            }
            post {
                applyStageSessionCookie(kernel, session)
                loadStartedAtMs = System.currentTimeMillis()
                lastLoadStartForMetrics = loadStartedAtMs
                loadUrl(kernel.stageUrl())
            }
        }
        return true
    }

    /**
     * Reload triggered by a kernel `stage.reload` event or the native rescue panel.
     * Refreshes the HttpOnly session cookie off the UI thread, then reloads (or loads if blank).
     */
    fun reloadStage(reason: String = "manual") {
        val kernel = kernelClientProvider()
        if (kernel == null) {
            logger?.warn("stage", "Reload skipped: no kernel client", mapOf("reason" to reason))
            return
        }
        sessionExecutor.execute {
            val session = kernel.createStageSession()
            post {
                if (session.success) {
                    applyStageSessionCookie(kernel, session)
                }
                hotReloadPending = true
                hotReloadStartedAtMs = System.currentTimeMillis()
                loadStartedAtMs = hotReloadStartedAtMs
                lastLoadStartForMetrics = hotReloadStartedAtMs
                logger?.info("stage", "Reloading main stage", mapOf("reason" to reason))
                if (url.isNullOrBlank() || url == "about:blank") {
                    loadUrl(kernel.stageUrl())
                } else {
                    reload()
                }
            }
        }
    }

    fun reloadCount(): Int = reloadCount

    /** Detach WS listener when the WebView is destroyed. */
    fun detachKernelEvents() {
        attachedKernel?.removeEventListener(kernelEventListener)
        attachedKernel = null
    }

    override fun destroy() {
        detachKernelEvents()
        sessionExecutor.shutdownNow()
        super.destroy()
    }

    fun lastLoadStartMs(): Long = lastLoadStartForMetrics

    /** Edge-to-edge status bar linkage: report the system bar insets as CSS variables. */
    fun applyStatusBarInsets(topPx: Int, bottomPx: Int) {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val topDp = (topPx / density).toInt()
        val bottomDp = (bottomPx / density).toInt()
        val js = "document.documentElement.style.setProperty('--morphstage-inset-top','${topDp}px');" +
            "document.documentElement.style.setProperty('--morphstage-inset-bottom','${bottomDp}px');"
        evaluateJavascript(js, null)
    }

    private inner class StageWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url?.toString() ?: return true
            val kernel = kernelClientProvider()
            return kernel == null || !url.startsWith(kernel.stageUrl())
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString() ?: return null
            // Never allow the main stage to fetch arbitrary remote URLs; Stage 0 is local-only.
            if (!url.startsWith("http://127.0.0.1:") && !url.startsWith("https://127.0.0.1:")) {
                logger?.warn("stage", "Blocked non-local stage request")
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            val now = System.currentTimeMillis()
            if (hotReloadPending) {
                val duration = (now - hotReloadStartedAtMs).coerceAtLeast(0)
                hotReloadPending = false
                reloadCount++
                metrics?.record(StartupPhase.WEBVIEW_HOT_RELOAD, duration, "page-finished")
                logger?.info("stage", "Main stage hot reload completed", mapOf("durationMs" to duration))
                bridge.notifyStageReload(reloadCount)
            } else {
                val duration = (now - loadStartedAtMs).coerceAtLeast(0)
                metrics?.record(StartupPhase.WEBVIEW_LOAD, duration, "page-finished")
                bridge.notifyWebViewLoaded(loadStartedAtMs)
            }
        }
    }
}
