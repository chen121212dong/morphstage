package io.github.morphstage.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogSanitizerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun redactsBearerTokensApiKeysPasswordsAndOtp() {
        val s = LogSanitizer()
        val token = "a".repeat(64)
        s.registerSecret(token)
        val input = "Authorization: Bearer $token api_key=sk-abcdefghijklmnop password=hunter2 验证码: 123456 otp=654321"
        val out = s.sanitize(input)
        assertFalse(out.contains(token))
        assertFalse(out.contains("sk-abcdefghijklmnop"))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("123456"))
        assertFalse(out.contains("654321"))
        assertTrue(out.contains(LogSanitizer.REDACTED))
    }

    @Test fun loggerWritesOnlySanitizedEntriesAndRolls() {
        val dir = tmp.newFolder("diag")
        val logger = DiagnosticsLogger(dir, maxFileBytes = 600, maxRotatedFiles = 2, maxMemoryEntries = 10)
        logger.sanitizer.registerSecret("secret-token-value-123")
        repeat(8) { logger.info("test", "event $it Bearer secret-token-value-123 password=abc") }
        val all = logger.recent(10)
        assertTrue(all.all { !it.message.contains("secret-token-value-123") && !it.message.contains("password=abc") })
        assertTrue(logger.readDiskLines().all { !it.contains("secret-token-value-123") })
        assertTrue(File(dir, "app.log.1").exists())
    }

    @Test fun exporterExcludesHomeUserDataAndWorkspace() {
        val pm = StoragePartitionManager(tmp.newFolder("root"))
        pm.ensureAllDirectories()
        val logger = DiagnosticsLogger(pm.diagnostics)
        File(pm.homeUser, ".ssh").mkdirs()
        File(pm.homeUser, ".ssh/id_rsa").writeText("PRIVATE KEY SECRET")
        File(pm.homeUser, "oauth.json").writeText("oauth-secret")
        File(pm.data, "chat.json").writeText("private chat")
        File(pm.workspace, "secret.txt").writeText("workspace secret")
        File(pm.diagnostics, "extra.txt").writeText("safe diag Bearer abcdefghijklmnop")
        logger.info("test", "hello Bearer abcdefghijklmnop")

        val out = File(tmp.root, "export.zip")
        DiagnosticsExporter(pm, logger).export(out, listOf(File(pm.diagnostics, "extra.txt"), File(pm.homeUser, "oauth.json")))
        val entries = java.util.zip.ZipFile(out).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertTrue(entries.none { it.contains("id_rsa") || it.contains("oauth") || it.contains("chat.json") || it.contains("workspace") })
        assertTrue(entries.contains("manifest.json"))
        val text = java.util.zip.ZipFile(out).use { z -> z.entries().asSequence().filter { it.name.startsWith("logs/") }.joinToString("\n") { z.getInputStream(it).readBytes().decodeToString() } }
        assertFalse(text.contains("abcdefghijklmnop"))
        assertFalse(text.contains("PRIVATE KEY SECRET"))
    }

    @Test fun snapshotJsonRetainsSanitizedMeta() {
        val dir = tmp.newFolder("diag-meta")
        val logger = DiagnosticsLogger(dir)
        logger.sanitizer.registerSecret("a".repeat(64))
        logger.error("proot", "PRoot exited", mapOf(
            "exitCode" to 1,
            "stderr" to "Authorization: Bearer ${"a".repeat(64)}",
            "token" to "should-not-leak",
        ))
        val snapshot = logger.snapshotJson()
        assertTrue(snapshot.contains("\"meta\""))
        assertTrue(snapshot.contains("\"exitCode\":1"))
        assertFalse(snapshot.contains("a".repeat(64)))
        assertFalse(snapshot.contains("should-not-leak"))
    }
}
