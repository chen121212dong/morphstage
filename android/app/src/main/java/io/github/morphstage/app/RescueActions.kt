package io.github.morphstage.app

import io.github.morphstage.app.automation.DegradedAutomationController
import io.github.morphstage.app.runtime.DiagnosticsExporter
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.ProotLauncher
import io.github.morphstage.app.runtime.ProotStartConfig
import io.github.morphstage.app.runtime.RuntimeServices
import io.github.morphstage.app.runtime.StartupMetricsTracker
import java.io.File

/**
 * Native rescue operations. This object is independent of WebView and works when the stage
 * is white-screened. It performs no network calls other than to the loopback kernel.
 */
class RescueActions(
    private val runtime: RuntimeServices,
    private val automation: DegradedAutomationController,
    private val onForceRestart: (() -> String)? = null,
    private val kernelProvider: () -> KernelClient?,
) {
    /** Stage 1 placeholder: plugin crash-disable is not active in Stage 0. */
    fun stage1DisableCrashPluginPlaceholder(): String =
        "阶段 1 预留：禁用崩溃插件（当前阶段 0 未激活）"

    /** Stage 3 placeholder: sensitive handoff confirmation is not active in Stage 0. */
    fun stage3SensitiveHandoffPlaceholder(): String =
        "阶段 3 预留：敏感场景交还人工确认（当前阶段 0 未激活）"

    fun automationStatusLine(): String {
        val s = automation.status()
        return "自动化：${if (s.enabled) "已启用标志" else "已禁用"}（阶段 0 降级空壳，不影响主舞台与对话）"
    }

    fun restartProot(config: ProotStartConfig? = null): String {
        if (config == null && onForceRestart != null) {
            return runCatching { onForceRestart() }.getOrElse { t ->
                "PRoot 重启失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        val launcher = runtime.proot
        if (config != null) {
            val result = launcher.restart(config)
            return if (result.started) "PRoot 已重启" else "PRoot 重启失败：${result.message}"
        }
        val kernel = kernelProvider()
        if (kernel != null) {
            // In the real PRoot flow the native launcher owns the process; report its state.
            return when (launcher.state().name) {
                "RUNNING" -> "PRoot 正在运行；请通过内核重载服务"
                else -> "PRoot 当前状态：${launcher.state().name}（未配置可执行文件）"
            }
        }
        return "PRoot 当前状态：${launcher.state().name}"
    }

    fun rollbackGit(): String {
        // Prefer the kernel's Git service: on a real Android device /usr/bin/git only exists
        // inside the PRoot rootfs, not on the Android host.
        val kernel = kernelProvider()
        if (kernel != null) {
            val result = runCatching { kernel.gitRollback() }.getOrNull()
            if (result != null && result.success) {
                val rollback = result.value
                return if (rollback?.rolledBack == true) {
                    val prev = rollback.previousCommit?.take(8)
                    val curr = rollback.currentCommit?.take(8)
                    if (!prev.isNullOrBlank() && prev == curr) {
                        "Git 当前已位于首个提交（$curr），无可回退的历史提交"
                    } else {
                        "Git 已回滚：$prev → $curr"
                    }
                } else {
                    "Git 回滚未执行：${result.error ?: "内核未返回回滚结果"}"
                }
            }
            runtime.logger.warn("rescue", "Kernel git rollback unavailable; falling back to host git", mapOf(
                "error" to (result?.error ?: "kernel unavailable"),
            ))
        }
        return try {
            val summary = runtime.git.rollback()
            "Git 已回滚：${summary.previousCommit?.take(8)} → ${summary.currentCommit?.take(8)}"
        } catch (t: Throwable) {
            runtime.logger.warn("rescue", "Git rollback failed", mapOf("error" to t.message))
            val hostGitAvailable = runtime.git.runGit(listOf("--version")).ok
            if (!hostGitAvailable) {
                "Git 回滚失败：内核未就绪且安卓宿主无 git，请先重启 PRoot 内核后再回滚"
            } else {
                "Git 回滚失败：${t.message}"
            }
        }
    }

    fun reloadWebView(): String = "WebView 重载已请求"

    fun diagnosticsText(): String = runtime.logger.snapshotJson(80)

    fun exportDiagnostics(destinationDir: File = runtime.partitions.diagnostics): File {
        val exporter: DiagnosticsExporter = runtime.exporter
        val out = File(destinationDir, exporter.suggestedFileName())
        return exporter.export(out)
    }

    fun metricsText(): String {
        val tracker: StartupMetricsTracker = runtime.metrics
        return tracker.toJson()
    }

    /**
     * Immutable snapshot of the last PRoot exit. Shown separately from the rolling log so a
     * health-poll flood or later entries can never push the real exit reason off screen.
     */
    fun prootExitSnapshot(): String? {
        val exit = runtime.proot.lastExit() ?: return null
        val tail = exit.stderrTail.takeLast(5).filter { it.isNotBlank() }
        return buildString {
            append("PRoot 退出快照：exitCode=").append(exit.exitCode)
            exit.signalName?.let { append("，signal=").append(it) }
            if (tail.isNotEmpty()) {
                append("\n").append(tail.joinToString("\n"))
            }
        }
    }
}
