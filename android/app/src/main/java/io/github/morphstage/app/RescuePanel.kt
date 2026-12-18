package io.github.morphstage.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native rescue panel rendered ABOVE the WebView. It is deliberately not a WebView and
 * does not depend on stage JavaScript, so it remains usable on a white screen.
 * Stage 0 exposes PRoot restart, one-click Git rollback, WebView reload, sanitized
 * diagnostics view/export, and the performance baseline, plus Stage 1/3 placeholders.
 */
@Composable
fun RescuePanel(
    actions: RescueActions,
    modifier: Modifier = Modifier,
    onReloadWebView: () -> Unit = {},
    onRestartProot: () -> String,
    onRollback: () -> String,
    onExport: () -> java.io.File,
    bootMessage: String? = null,
    bootError: String? = null,
    bootReady: Boolean = false,
    onRetryBoot: () -> Unit = {},
) {
    var statusLine by remember { mutableStateOf("原生急救面板就绪（白屏可用）") }
    var diagnostics by remember { mutableStateOf(actions.diagnosticsText()) }
    var metrics by remember { mutableStateOf(actions.metricsText()) }
    var exitSnapshot by remember { mutableStateOf(actions.prootExitSnapshot()) }
    val scope = rememberCoroutineScope()
    // Only automatically open the rescue panel when boot failed; a successful boot stays full-screen.
    var expanded by remember { mutableStateOf(bootError != null) }
    LaunchedEffect(bootError, bootReady) {
        if (bootError != null) expanded = true
        else if (bootReady) expanded = false
        diagnostics = actions.diagnosticsText()
        metrics = actions.metricsText()
        exitSnapshot = actions.prootExitSnapshot()
    }

    Box(modifier = modifier, contentAlignment = Alignment.BottomCenter) {
        if (expanded) {
            Surface(
                color = Color(0xF21B1B1F),
                tonalElevation = 6.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("MorphStage 原生急救", color = Color.White)
                    if (bootError != null) {
                        Text("启动失败：$bootError", color = Color(0xFFFF9E9E))
                        Button(onClick = onRetryBoot) { Text("重试启动") }
                    } else if (bootMessage != null) {
                        Text(bootMessage, color = Color(0xFFB8E0FF))
                    }
                    if (exitSnapshot != null) {
                        Text(exitSnapshot!!, color = Color(0xFFFFC857))
                    }
                    Text(statusLine, color = Color(0xFFB8E0FF))
                    Text(actions.automationStatusLine(), color = Color(0xFF9BD4A0))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { statusLine = onRestartProot() }) { Text("重启 PRoot") }
                        Button(onClick = {
                            // Kernel HTTP Git rollback is blocking I/O; never run it on the UI thread.
                            scope.launch {
                                statusLine = "Git 回滚中…"
                                val message = withContext(Dispatchers.IO) { onRollback() }
                                statusLine = message
                            }
                        }) { Text("一键 Git 回滚") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onReloadWebView(); statusLine = "WebView 重载已请求" }) { Text("重载 WebView") }
                        OutlinedButton(onClick = {
                            diagnostics = actions.diagnosticsText()
                            exitSnapshot = actions.prootExitSnapshot()
                        }) { Text("刷新诊断") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val file = onExport()
                            statusLine = "诊断已导出：${file.name}"
                        }) { Text("导出脱敏诊断") }
                        OutlinedButton(onClick = { metrics = actions.metricsText() }) { Text("刷新性能基线") }
                    }
                    Text("诊断（已脱敏，零遥测）", color = Color.White)
                    Text(diagnostics.take(2000), color = Color(0xFFD0D0D0))
                    Text("性能基线", color = Color.White)
                    Text(metrics.take(1200), color = Color(0xFFD0D0D0))
                    Text(actions.stage1DisableCrashPluginPlaceholder(), color = Color(0xFFE0C080))
                    Text(actions.stage3SensitiveHandoffPlaceholder(), color = Color(0xFFE0C080))
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedButton(onClick = { expanded = false }) { Text("收起急救面板") }
                }
            }
        } else {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.padding(16.dp),
            ) { Text("展开原生急救") }
        }
    }
}
