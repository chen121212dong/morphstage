package io.github.morphstage.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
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

    @Test fun registerSecretEvictsSafelyBeyondCapacityWithoutThrowing() {
        val s = LogSanitizer()
        repeat(270) { i ->
            s.registerSecret("runtime-secret-token-${i.toString().padStart(4, '0')}")
        }
        val latest = "runtime-secret-token-0269"
        assertEquals("Bearer ${LogSanitizer.REDACTED}", s.sanitize("Bearer $latest"))
        assertFalse(s.sanitize("leaked=$latest").contains(latest))
    }

    @Test fun redactsGenericCookiesAndCredentialKeyVariants() {
        val sanitizer = LogSanitizer()
        val input = "Cookie: sessionid=private-cookie-value; refresh=private-refresh-value\n" +
            "x-api-key=nonstandard-api-key-123 clientSecret=private-client-secret"
        val out = sanitizer.sanitize(input)
        assertFalse(out.contains("private-cookie-value"))
        assertFalse(out.contains("private-refresh-value"))
        assertFalse(out.contains("nonstandard-api-key-123"))
        assertFalse(out.contains("private-client-secret"))
        val sanitizedJson = sanitizer.sanitize("{\"cookie\":\"session=private-cookie-value; refresh=private-refresh-value\",\"x-api-key\":\"api-key-value\"}")
        com.google.gson.JsonParser.parseString(sanitizedJson)
        assertFalse(sanitizedJson.contains("private-cookie-value"))
        assertFalse(sanitizedJson.contains("api-key-value"))

        val meta = sanitizer.sanitizeMap(mapOf(
            "x-api-key" to "api-key-value",
            "clientSecret" to "client-secret-value",
            "ordinaryLabel" to "keep-me",
        ))
        assertEquals(LogSanitizer.REDACTED, meta["x-api-key"])
        assertEquals(LogSanitizer.REDACTED, meta["clientSecret"])
        assertEquals("keep-me", meta["ordinaryLabel"])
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

    @Test fun exporterSkipsSymlinkAndNestedLogFiles() {
        val pm = StoragePartitionManager(tmp.newFolder("diag-symlink-root"))
        pm.ensureAllDirectories()
        val logger = DiagnosticsLogger(pm.diagnostics)
        val outside = File(tmp.root, "outside-private.txt").apply { writeText("private-outside-content") }
        val link = File(pm.diagnostics, "app.log.1")
        java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        val nested = File(pm.diagnostics, "nested").apply { mkdirs() }
        val nestedLog = File(nested, "extra.log").apply { writeText("private-nested-content") }

        val archive = File(tmp.root, "symlink-export.zip")
        DiagnosticsExporter(pm, logger).export(archive, listOf(link, nestedLog))
        java.util.zip.ZipFile(archive).use { zip ->
            val contents = zip.entries().asSequence().joinToString("\n") { entry ->
                "${entry.name} ${zip.getInputStream(entry).readBytes().decodeToString()}"
            }
            assertFalse(contents.contains("private-outside-content"))
            assertFalse(contents.contains("private-nested-content"))
            assertFalse(contents.contains("app.log.1"))
            assertTrue(contents.contains("logs/empty.txt"))
        }
    }

    @Test fun snapshotJsonAndDiskLogEscapeAnsiControlCharsValidly() {
        val dir = tmp.newFolder("diag-ctrl")
        val logger = DiagnosticsLogger(dir)
        logger.warn("proot", "colored \u001b[31mred\u001b[0m\tline\u0007bell")

        val snapshot = logger.snapshotJson()
        val parsed = com.google.gson.JsonParser.parseString(snapshot).asJsonObject
        assertTrue(parsed.get("zeroTelemetry").asBoolean)
        assertTrue(snapshot.contains("\\u001b"))
        assertTrue(snapshot.contains("\\t"))
        assertFalse(snapshot.contains("\u001b"))

        val diskLines = logger.readDiskLines()
        assertEquals(1, diskLines.size)
        com.google.gson.JsonParser.parseString(diskLines.first()).asJsonObject
    }

    @Test fun exporterIncludesSanitizedKernelJsonlAndRejectsSymlinkedKernelLog() {
        val pm = StoragePartitionManager(tmp.newFolder("diag-kernel-jsonl"))
        pm.ensureAllDirectories()
        val logger = DiagnosticsLogger(pm.diagnostics)
        File(pm.diagnostics, "kernel.jsonl").writeText("{\"msg\":\"Bearer secret-kernel-token-999\"}\n")
        val outside = File(tmp.root, "outside-kernel.txt").apply { writeText("outside-kernel-secret") }
        java.nio.file.Files.createSymbolicLink(File(pm.diagnostics, "kernel.jsonl.1").toPath(), outside.toPath())

        val archive = File(tmp.root, "kernel-export.zip")
        DiagnosticsExporter(pm, logger).export(archive)
        java.util.zip.ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertTrue("Expected logs/kernel.jsonl in export: $names", names.contains("logs/kernel.jsonl"))
            assertFalse("Symlinked kernel.jsonl.1 must be rejected", names.contains("logs/kernel.jsonl.1"))
            val kernelEntry = zip.getEntry("logs/kernel.jsonl")
            val content = zip.getInputStream(kernelEntry).readBytes().decodeToString()
            assertFalse(content.contains("secret-kernel-token-999"))
            assertTrue(content.contains(LogSanitizer.REDACTED))
            val allText = zip.entries().asSequence().joinToString("\n") {
                zip.getInputStream(it).readBytes().decodeToString()
            }
            assertFalse(allText.contains("outside-kernel-secret"))
        }
    }
}
