package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RootfsManifestTest {
    private val validJson = """
        {
          "version": "stage0-rootfs-v1",
          "arch": "arm64-v8a",
          "libc": "glibc",
          "nodeVersion": "24.24.0",
          "sha256": "${"a".repeat(64)}",
          "mirrors": ["https://example.com/rootfs.tar.gz"]
        }
    """.trimIndent()

    private fun failsWith(json: String, expected: String) {
        val error = runCatching { RootfsManifest.parse(json) }.exceptionOrNull()
        assertTrue("expected RootfsManifestException, got $error", error is RootfsManifestException)
        assertTrue("message should mention $expected: ${error?.message}", error?.message?.contains(expected) == true)
    }

    @Test fun parsesValidManifest() {
        val manifest = RootfsManifest.parse(validJson)
        assertEquals("stage0-rootfs-v1", manifest.version)
        assertEquals("arm64-v8a", manifest.arch)
        assertEquals("glibc", manifest.libc)
        assertEquals("24.24.0", manifest.nodeVersion)
        assertEquals("a".repeat(64), manifest.sha256)
        assertEquals(listOf("https://example.com/rootfs.tar.gz"), manifest.mirrors)
    }

    @Test fun rejectsEmptyShaAsNotReadyForRelease() {
        failsWith(validJson.replace("a".repeat(64), ""), "未就绪")
    }

    @Test fun rejectsWrongArchitecture() {
        failsWith(validJson.replace("arm64-v8a", "x86_64"), "架构不匹配")
    }

    @Test fun rejectsMuslLibc() {
        failsWith(validJson.replace("glibc", "musl"), "libc 不匹配")
    }

    @Test fun rejectsWrongNodeVersion() {
        failsWith(validJson.replace("24.24.0", "22.11.0"), "Node 版本")
        failsWith(validJson.replace("24.24.0", "20.19.0"), "Node 版本")
        failsWith(validJson.replace("24.24.0", "22.x"), "Node 版本")
    }

    @Test fun acceptsNode2218AndNewerLtsVersions() {
        for (version in listOf("22.18.0", "22.18", "22.18+", "24.24.0", "24.x", "26.0.0", "26.x")) {
            val manifest = RootfsManifest.parse(validJson.replace("24.24.0", version))
            assertEquals(version, manifest.nodeVersion)
        }
    }

    @Test fun rejectsMalformedShaLength() {
        failsWith(validJson.replace("a".repeat(64), "abc123"), "未就绪")
    }

    @Test fun rejectsEmptyMirrors() {
        failsWith(validJson.replace("\"mirrors\": [\"https://example.com/rootfs.tar.gz\"]", "\"mirrors\": []"), "mirrors")
    }

    @Test fun rejectsHttpMirror() {
        failsWith(validJson.replace("https://example.com/rootfs.tar.gz", "http://example.com/rootfs.tar.gz"), "HTTPS")
    }

    @Test fun rejectsInvalidJson() {
        val error = runCatching { RootfsManifest.parse("not-json") }.exceptionOrNull()
        assertTrue(error is RootfsManifestException)
    }
}
