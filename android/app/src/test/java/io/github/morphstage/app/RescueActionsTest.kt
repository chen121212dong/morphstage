package io.github.morphstage.app

import io.github.morphstage.app.automation.Stage0DegradedAutomationController
import io.github.morphstage.app.runtime.RuntimeServices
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

    @Test fun prootExitSnapshotIsNullWithoutExit() {
        val services = runtime()
        val rescue = RescueActions(services, Stage0DegradedAutomationController()) { null }
        org.junit.Assert.assertNull(rescue.prootExitSnapshot())
    }
}
