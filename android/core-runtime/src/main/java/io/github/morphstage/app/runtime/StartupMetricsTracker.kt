package io.github.morphstage.app.runtime

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Named Stage 0 startup phases. All values are measured durations in milliseconds. */
enum class StartupPhase(val key: String, val label: String) {
    PROOT_START("proot_start", "PRoot 启动"),
    NODE_READY("node_ready", "Node 就绪"),
    WEBVIEW_LOAD("webview_load", "WebView 加载"),
    WEBVIEW_HOT_RELOAD("webview_hot_reload", "WebView 热重载"),
}

data class StartupMeasurement(
    val phase: StartupPhase,
    val durationMs: Long,
    val recordedAtMs: Long,
    val method: String,
)

data class DeviceBaseline(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val romDescription: String,
    val displayRefreshRateHz: Float?,
    val appVersion: String,
)

data class StartupBaseline(
    val device: DeviceBaseline,
    val measurements: List<StartupMeasurement>,
)

/**
 * Records measured startup/hot-reload durations and the device/OS baseline.
 * No numeric threshold is assumed: the first real measurements are the baseline.
 */
class StartupMetricsTracker(
    private val logger: DiagnosticsLogger? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val measurements = ConcurrentHashMap<String, StartupMeasurement>()
    private val samples = java.util.concurrent.CopyOnWriteArrayList<StartupMeasurement>()
    @Volatile private var baseline: DeviceBaseline? = null

    fun setDeviceBaseline(device: DeviceBaseline) {
        baseline = device
    }

    fun deviceBaseline(): DeviceBaseline? = baseline

    /** Starts a phase and returns a token (timestamp) to be passed to [end]. */
    fun start(): Long = clock()

    fun end(phase: StartupPhase, startedAtMs: Long, method: String = "SystemClock.elapsedRealtime", ) {
        record(phase, (clock() - startedAtMs).coerceAtLeast(0), method)
    }

    fun record(phase: StartupPhase, durationMs: Long, method: String = "measured") {
        val m = StartupMeasurement(phase, durationMs.coerceAtLeast(0), clock(), method)
        measurements[phase.key] = m
        samples.add(m)
        logger?.info("metrics", "Startup phase measured", mapOf(
            "phase" to phase.key, "durationMs" to m.durationMs, "method" to method,
        ))
    }

    fun latest(phase: StartupPhase): StartupMeasurement? = measurements[phase.key]

    fun allSamples(): List<StartupMeasurement> = samples.toList()

    fun latestAll(): List<StartupMeasurement> = StartupPhase.entries.mapNotNull { measurements[it.key] }

    /** Cold-start total from PRoot start until Node ready, when both were measured. */
    fun coldStartTotalMs(): Long? {
        val p = measurements[StartupPhase.PROOT_START.key]?.durationMs ?: return null
        val n = measurements[StartupPhase.NODE_READY.key]?.durationMs ?: return null
        return p + n
    }

    fun toJson(): String {
        val dev = baseline
        val sb = StringBuilder()
        sb.append("{\"device\":{")
        if (dev != null) {
            sb.append("\"manufacturer\":\"").append(esc(dev.manufacturer)).append("\",")
            sb.append("\"model\":\"").append(esc(dev.model)).append("\",")
            sb.append("\"androidVersion\":\"").append(esc(dev.androidVersion)).append("\",")
            sb.append("\"sdkInt\":").append(dev.sdkInt).append(',')
            sb.append("\"rom\":\"").append(esc(dev.romDescription)).append("\",")
            sb.append("\"refreshRateHz\":").append(dev.displayRefreshRateHz?.toString() ?: "null").append(',')
            sb.append("\"appVersion\":\"").append(esc(dev.appVersion)).append("\"")
        }
        sb.append("},\"measurements\":[")
        latestAll().forEachIndexed { index, m ->
            if (index > 0) sb.append(',')
            sb.append("{\"phase\":\"").append(m.phase.key)
                .append("\",\"label\":\"").append(esc(m.phase.label))
                .append("\",\"durationMs\":").append(m.durationMs)
                .append(",\"method\":\"").append(esc(m.method))
                .append("\",\"recordedAt\":").append(m.recordedAtMs).append('}')
        }
        sb.append("],\"coldStartTotalMs\":").append(coldStartTotalMs()?.toString() ?: "null")
        sb.append(",\"thresholdAssumed\":false}")
        return sb.toString()
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    companion object {
        fun formatMs(ms: Long?): String = if (ms == null) "—" else String.format(Locale.US, "%.1f s", ms / 1000.0)
    }
}
