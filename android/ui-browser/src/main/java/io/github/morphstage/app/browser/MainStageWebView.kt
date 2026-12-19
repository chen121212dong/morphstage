package io.github.morphstage.app.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebResourceError
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.morphstage.app.runtime.DiagnosticsLogger
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.StartupMetricsTracker
import io.github.morphstage.app.runtime.StartupPhase
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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
    private val onRestartProotRequested: (() -> Unit)? = null,
    private val onRenderCrash: ((String) -> Unit)? = null,
    private val onLoadError: ((String) -> Unit)? = null,
) : WebView(context) {

    private val bridge: MorphStageBridge
    private var loadStartedAtMs: Long = 0L
    private var lastLoadStartForMetrics: Long = 0L
    private var hotReloadPending: Boolean = false
    private var hotReloadStartedAtMs: Long = 0L
    private var reloadCount: Int = 0
    private var attachedKernel: KernelClient? = null
    private val sessionSeq = AtomicInteger(0)
    @Volatile private var loadResultCallback: ((Boolean, String?) -> Unit)? = null
    private val sessionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "morphstage-stage-session").apply { isDaemon = true }
    }
    private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)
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
            onRestartProotRequested = {
                logger?.warn("bridge", "PRoot restart requested from stage bridge")
                onRestartProotRequested?.invoke()
            },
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
        val normalized = normalizeStageCookieHeader(header) ?: return
        CookieManager.getInstance().setCookie(kernel.stageUrl(), normalized)
        // CookieManager.flush() persists to disk; keep it off the UI thread.
        enqueueSession {
            runCatching { CookieManager.getInstance().flush() }
                .onFailure { logger?.warn("stage", "Cookie flush failed", mapOf("error" to it.message)) }
        }
    }

    /** Keeps the server-issued Max-Age while enforcing the stage cookie attributes. */
    fun normalizeStageCookieHeader(header: String): String? {
        val parts = header.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val pair = parts.firstOrNull()?.takeIf { it.contains('=') } ?: return null
        val maxAge = parts.firstOrNull { it.startsWith("Max-Age=", ignoreCase = true) }
        return buildString {
            append(pair)
            append("; Path=/; HttpOnly; SameSite=Strict")
            if (maxAge != null) append("; ").append(maxAge)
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
    fun loadLocalStage(onLoadResult: ((Boolean, String?) -> Unit)? = null): Boolean {
        if (onLoadResult != null) loadResultCallback = onLoadResult
        val kernel = kernelClientProvider() ?: run {
            logger?.warn("stage", "Kernel client unavailable; stage not loaded")
            loadResultCallback?.invoke(false, "kernel client unavailable")
            return false
        }
        attachKernelEvents()
        val seq = sessionSeq.incrementAndGet()
        enqueueSession {
            val session = kernel.createStageSession()
            if (!session.success) {
                val error = session.error ?: "unknown"
                logger?.warn("stage", "Stage session bootstrap failed", mapOf("error" to error))
                post {
                    if (seq == sessionSeq.get()) {
                        loadResultCallback?.invoke(false, "stage session failed: $error")
                    }
                }
                return@enqueueSession
            }
            if (seq != sessionSeq.get()) return@enqueueSession
            post {
                if (seq != sessionSeq.get()) return@post
                applyStageSessionCookie(kernel, session)
                loadStartedAtMs = System.currentTimeMillis()
                lastLoadStartForMetrics = loadStartedAtMs
                loadUrl(kernel.stageUrl())
                loadResultCallback?.invoke(true, null)
            }
        }
        return true
    }

    private fun enqueueSession(task: () -> Unit) {
        runCatching { sessionExecutor.execute(task) }
            .onFailure { logger?.warn("stage", "Session executor rejected task", mapOf("error" to it.message)) }
    }

    /**
     * Reload triggered by a kernel `stage.reload` event or the native rescue panel.
     * Refreshes the HttpOnly session cookie off the UI thread, then reloads (or loads if blank).
     */
    fun reloadStage(reason: String = "manual") {
        val kernel = kernelClientProvider()
        if (kernel == null) {
            logger?.warn("stage", "Reload skipped: no kernel client", mapOf("reason" to reason))
            loadResultCallback?.invoke(false, "kernel client unavailable")
            return
        }
        attachKernelEvents()
        val seq = sessionSeq.incrementAndGet()
        enqueueSession {
            val session = kernel.createStageSession()
            if (seq != sessionSeq.get()) return@enqueueSession
            post {
                if (seq != sessionSeq.get()) return@post
                if (session.success) {
                    applyStageSessionCookie(kernel, session)
                } else {
                    val error = session.error ?: "unknown"
                    logger?.warn("stage", "Reload session refresh failed", mapOf("reason" to reason, "error" to error))
                    loadResultCallback?.invoke(false, "stage session failed: $error")
                    return@post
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
                loadResultCallback?.invoke(true, null)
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
        if (!destroyed.compareAndSet(false, true)) return
        detachKernelEvents()
        loadResultCallback = null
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
            return !WebViewBridgePolicy.isAllowedMainStageUrl(url, kernel?.stageUrl())
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString() ?: return null
            val kernel = kernelClientProvider()
            // Only the current kernel origin (exact scheme + host + port) is reachable from
            // the main stage. Other loopback ports and all remote origins are blocked.
            if (!WebViewBridgePolicy.isAllowedMainStageUrl(url, kernel?.stageUrl())) {
                logger?.warn("stage", "Blocked non-kernel stage request")
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            super.onReceivedError(view, request, error)
            val description = error?.description?.toString() ?: "unknown"
            logger?.warn("stage", "Main stage load error", mapOf(
                "url" to request?.url?.toString(),
                "code" to error?.errorCode,
                "description" to description,
                "mainFrame" to request?.isForMainFrame,
            ))
            if (request?.isForMainFrame == true) {
                runCatching { onLoadError?.invoke("load error: $description") }
                loadResultCallback?.invoke(false, "load error: $description")
            }
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame == true) {
                val status = errorResponse?.statusCode ?: 0
                logger?.warn("stage", "Main stage HTTP error", mapOf(
                    "url" to request.url.toString(), "status" to status,
                ))
                loadResultCallback?.invoke(false, "HTTP $status")
            }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val reason = "render process gone (crashed=${detail?.didCrash()}, priority=${detail?.rendererPriorityAtExit()})"
            logger?.error("stage", "Main stage render process gone", mapOf("reason" to reason))
            runCatching { onRenderCrash?.invoke(reason) }
            return true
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
