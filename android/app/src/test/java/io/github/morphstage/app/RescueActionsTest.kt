package io.github.morphstage.app

import io.github.morphstage.app.automation.Stage0DegradedAutomationController
import io.github.morphstage.app.runtime.KernelClient
import io.github.morphstage.app.runtime.RuntimeServices
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class RescueActionsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun runtime(): RuntimeServices {
        val services = RuntimeServices.create(tmp.newFolder("root-${System.nanoTime()}"))
        services.git.ensureInitialized()
        return services
    }

    @Test fun rollbackWorksFromNativeRescueWithoutWebViewAndPreservesData() {
        val services = runtime()
        File(services.partitions.plugins, "p.js").writeText("v1")
        services.git.autoCommit("v1")
        val chat = File(services.partitions.data, "chat.json").apply { writeText("chat-data") }
        File(services.partitions.plugins, "p.js").writeText("v2-broken")
        services.git.autoCommit("v2")

        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { null }
        val message = rescue.rollbackGit()
        assertTrue(message.contains("Git 已回滚"))
        assertEquals("v1", File(services.partitions.plugins, "p.js").readText())
        assertEquals("chat-data", chat.readText())
    }

    @Test fun exportDiagnosticsCreatesSanitizedZipWithoutHomeUser() {
        val services = runtime()
        File(services.partitions.homeUser, ".ssh").mkdirs()
        File(services.partitions.homeUser, ".ssh/id_rsa").writeText("PRIVATE")
        services.logger.info("test", "Bearer abcdefghijklmnopqrstuvwxyz")
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { null }
        val file = rescue.exportDiagnostics()
        assertTrue(file.exists())
        ZipFile(file).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertTrue(names.contains("manifest.json"))
            assertTrue(names.none { it.contains("id_rsa") || it.contains("home") })
            val content = names.filter { it.startsWith("logs/") }.joinToString("\n") { n -> zip.getInputStream(zip.getEntry(n)).readBytes().decodeToString() }
            assertFalse(content.contains("abcdefghijklmnopqrstuvwxyz"))
        }
    }

    @Test fun stage1AndStage3PlaceholdersAreExplicitAndAutomationIndependent() {
        val services = runtime()
        val automation = Stage0DegradedAutomationController()
        val rescue = RescueActions(services, automation) { null }
        assertTrue(rescue.stage1DisableCrashPluginPlaceholder().contains("阶段 1"))
        assertTrue(rescue.stage3SensitiveHandoffPlaceholder().contains("阶段 3"))
        assertFalse(automation.isEnabled)
        assertTrue(rescue.automationStatusLine().contains("已禁用"))
        automation.disable("user off")
        assertTrue(services.git.status().initialized)
        assertTrue(rescue.metricsText().contains("thresholdAssumed"))
        assertTrue(rescue.diagnosticsText().contains("zeroTelemetry"))
    }

    @Test fun restartProotReportsStateWithoutConfig() {
        val services = runtime()
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { null }
        val msg = rescue.restartProot()
        assertTrue(msg.contains("STOPPED"))
    }

    @Test fun restartProotInvokesForceRestartWhenConfigured() {
        val services = runtime()
        var invoked = false
        val rescue = RescueActions(
            runtime = services,
            automation = Stage0DegradedAutomationController(),
            kernelProvider = { null },
            onForceRestart = {
                invoked = true
                "PRoot 已请求重启"
            },
        )
        val msg = rescue.restartProot()
        assertTrue(invoked)
        assertTrue(msg.contains("已请求重启"))
    }

    @Test fun prootExitSnapshotIsNullWithoutExit() {
        val services = runtime()
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { null }
        org.junit.Assert.assertNull(rescue.prootExitSnapshot())
    }

    @Test fun rollbackPrefersKernelHttpService() {
        val services = runtime()
        var calledPath: String? = null
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                calledPath = request.url.encodedPath
                val body = "{\"rolledBack\":true,\"previousCommit\":\"abcdef1234567890\",\"currentCommit\":\"12345678\"}"
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val kernel = KernelClient("http://127.0.0.1:18765", "d".repeat(64), http)
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { kernel }
        val message = rescue.rollbackGit()
        assertEquals("/api/v1/git/rollback", calledPath)
        assertTrue(message.contains("Git 已回滚"))
        assertTrue(message.contains("abcdef12"))
    }

    @Test fun rollbackSingleCommitReportsAlreadyAtInitialCommit() {
        val services = runtime()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = "{\"rolledBack\":true,\"previousCommit\":\"27139dde45aa\",\"currentCommit\":\"27139dde45aa\"}"
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val kernel = KernelClient("http://127.0.0.1:18765", "e".repeat(64), http)
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { kernel }
        val message = rescue.rollbackGit()
        assertTrue(message.contains("首个提交"))
        assertTrue(message.contains("27139dde"))
    }
}
