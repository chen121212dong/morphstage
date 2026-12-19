package io.github.morphstage.app.browser

import android.webkit.JavascriptInterface
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import io.github.morphstage.app.runtime.DiagnosticsLogger
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.StartupMetricsTracker
import io.github.morphstage.app.runtime.StartupPhase
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Minimal, controlled native bridge for the MAIN STAGE only. Stage 0 exposes:
 * version, capabilities, stage reload, PRoot restart request, diagnostics summary and ping.
 * It is never registered on the isolated browser (see IsolatedBrowserBridgeBoundary).
 */
class MorphStageBridge(
    private val kernelClientProvider: () -> KernelClient?,
    private val logger: DiagnosticsLogger?,
    private val metrics: StartupMetricsTracker?,
    private val onStageReload: (() -> Unit)? = null,
    private val onRestartProotRequested: (() -> Unit)? = null,
    private val onStatusBarStyleChanged: ((Boolean) -> Unit)? = null,
) {
    interface EventSink { fun onBridgeEvent(name: String, payload: JSONObject) }
    private val sinks = CopyOnWriteArrayList<EventSink>()

    private fun clampDuration(value: Long): Long =
        value.coerceIn(0L, MAX_REPORTED_DURATION_MS)

    fun addEventSink(sink: EventSink) { sinks.add(sink) }

    @JavascriptInterface
    fun version(): String = "0.1.0-stage0"

    @JavascriptInterface
    fun capabilities(): String = JsonObject().apply {
        addProperty("stage", "stage0")
        addProperty("proot", true)
        addProperty("automation", false)
        addProperty("diagnostics", true)
        addProperty("mobileControl", false)
    }.toString()

    @JavascriptInterface
    fun ping(): String = JsonObject().apply {
        addProperty("ok", true)
        addProperty("pong", true)
        addProperty("bridge", JS_NAME)
        addProperty("stage", "main-stage")
        addProperty("version", version())
        addProperty("timestamp", System.currentTimeMillis())
    }.toString()

    @JavascriptInterface
    fun setStatusBarStyle(darkIcons: Boolean) {
        logger?.info("bridge", "Main stage requested status bar style", mapOf("darkIcons" to darkIcons))
        runCatching { onStatusBarStyleChanged?.invoke(darkIcons) }
            .onFailure { logger?.warn("bridge", "Status bar style callback failed", mapOf("error" to it.message)) }
    }

    @JavascriptInterface
    fun reportStageReady(loadMs: Long) {
        val clamped = clampDuration(loadMs)
        metrics?.record(StartupPhase.WEBVIEW_LOAD, clamped, "stage-js-performance-now")
        val payload = JSONObject().apply { put("type", "stage.ready"); put("loadMs", clamped) }
        sinks.forEach { sink -> runCatching { sink.onBridgeEvent("stage.ready", payload) } }
    }

    @JavascriptInterface
    fun reportHotReload(reloadMs: Long) {
        val clamped = clampDuration(reloadMs)
        metrics?.record(StartupPhase.WEBVIEW_HOT_RELOAD, clamped, "stage-js-hot-reload")
        val payload = JSONObject().apply { put("type", "stage.hot_reload"); put("reloadMs", clamped) }
        sinks.forEach { sink -> runCatching { sink.onBridgeEvent("stage.hot_reload", payload) } }
    }

    @JavascriptInterface
    fun requestStageReload(): String {
        logger?.info("bridge", "Main stage requested reload")
        val started = metrics?.start() ?: System.currentTimeMillis()
        runCatching { onStageReload?.invoke() }
            .onFailure { logger?.warn("bridge", "Stage reload callback failed", mapOf("error" to it.message)) }
        return JsonObject().apply {
            addProperty("accepted", true)
            addProperty("startedAt", started)
        }.toString()
    }

    @JavascriptInterface
    fun requestRestartProot(): String {
        logger?.warn("bridge", "Main stage requested PRoot restart")
        runCatching { onRestartProotRequested?.invoke() }
            .onFailure { logger?.warn("bridge", "Restart callback failed", mapOf("error" to it.message)) }
        return JsonObject().apply { addProperty("accepted", true) }.toString()
    }

    @JavascriptInterface
    fun diagnosticsSummary(): String {
        val kernel = kernelClientProvider()
        return JsonObject().apply {
            addProperty("zeroTelemetry", true)
            addProperty("kernelConnected", kernel?.isConnected() ?: false)
            addProperty("recentLogCount", logger?.recent(20)?.size ?: 0)
            val prootMs = metrics?.latest(StartupPhase.PROOT_START)?.durationMs
            if (prootMs != null) addProperty("prootMs", prootMs) else add("prootMs", JsonNull.INSTANCE)
            val webviewMs = metrics?.latest(StartupPhase.WEBVIEW_LOAD)?.durationMs
            if (webviewMs != null) addProperty("webviewLoadMs", webviewMs) else add("webviewLoadMs", JsonNull.INSTANCE)
        }.toString()
    }

    /** Called when the WebView finished loading; records the measured load duration. */
    fun notifyWebViewLoaded(startedAtMs: Long) {
        metrics?.end(StartupPhase.WEBVIEW_LOAD, startedAtMs, "SystemClock.elapsedRealtime")
        val payload = JSONObject().apply { put("type", "webview.loaded") }
        sinks.forEach { sink -> runCatching { sink.onBridgeEvent("webview.loaded", payload) }.getOrNull() }
    }

    /** Called on stage.reload from the kernel. */
    fun notifyStageReload(reloadCount: Int) {
        val payload = JSONObject().apply { put("type", "stage.reload"); put("reloadCount", reloadCount) }
        sinks.forEach { sink -> runCatching { sink.onBridgeEvent("stage.reload", payload) }.getOrNull() }
    }

    companion object {
        const val JS_NAME = "MorphStageBridge"
        const val MAX_REPORTED_DURATION_MS = 300_000L
    }
}
