package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RootfsManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var pm: StoragePartitionManager
    private lateinit var logger: DiagnosticsLogger

    @Before fun setUp() {
        pm = StoragePartitionManager(tmp.newFolder("root-${System.nanoTime()}"))
        pm.ensureAllDirectories()
        logger = DiagnosticsLogger(pm.diagnostics)
    }

    private fun makeZip(entries: Map<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val glibcEntries = mapOf(
        "etc/os-release" to "NAME=\"Ubuntu\"\nVERSION_ID=\"24.04\"\n",
        "lib/ld-linux-aarch64.so.1" to "glibc-loader-fixture",
        "usr/bin/node" to "node-fixture",
    )

    @Test fun resumesPartialDownloadWithHttpRangeAndActivatesAfterShaMatch() {
        val archive = makeZip(glibcEntries)
        val part = File(pm.downloads, "rootfs-arm64-glibc.tar.gz.part")
        val prefix = archive.copyOfRange(0, archive.size / 2)
        part.writeBytes(prefix)

        TestHttpServer { req ->
            val range = req.headers["range"]
            if (range == "bytes=${prefix.size}-") {
                TestHttpResponse(206, "Partial Content", mapOf(
                    "Content-Range" to "bytes ${prefix.size}-${archive.size - 1}/${archive.size}",
                ), archive.copyOfRange(prefix.size, archive.size))
            } else {
                TestHttpResponse(body = archive)
            }
        }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs")), sha256(archive))
            val result = mgr.downloadAndActivate()
            assertEquals(prefix.size.toLong(), result.resumedFromBytes)
            assertEquals(sha256(archive), result.sha256)
            assertTrue(File(pm.rootfsBase, "lib/ld-linux-aarch64.so.1").exists())
            assertTrue(File(pm.rootfsBase, "usr/bin/node").exists())
            assertTrue(server.requests.first().headers["range"] == "bytes=${prefix.size}-")
        }
    }

    @Test fun restartsFromZeroWhenServerIgnoresRange() {
        val archive = makeZip(glibcEntries)
        val part = File(pm.downloads, "rootfs-arm64-glibc.tar.gz.part")
        part.writeBytes(archive.copyOfRange(0, archive.size / 2))
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs")), sha256(archive))
            val result = mgr.downloadAndActivate()
            assertEquals(0L, result.resumedFromBytes)
            assertEquals(sha256(archive), result.sha256)
            assertTrue(File(pm.rootfsBase, "etc/os-release").exists())
        }
    }

    @Test fun fallsBackToNextMirrorWhenFirstFails() {
        val archive = makeZip(glibcEntries)
        TestHttpServer { TestHttpResponse(503, "Unavailable") }.use { bad ->
            TestHttpServer { TestHttpResponse(body = archive) }.use { good ->
                val mgr = RootfsManager(pm, logger, listOf(bad.url("/broken"), good.url("/rootfs")), sha256(archive), maxAttemptsPerMirror = 1)
                val result = mgr.downloadAndActivate()
                assertEquals(good.url("/rootfs"), result.mirror)
                assertTrue(File(pm.rootfsBase, "etc/os-release").exists())
                assertEquals(1, bad.requests.size)
                assertEquals(1, good.requests.size)
            }
        }
    }

    @Test fun sha256MismatchRefusesActivationAndKeepsOldRootfs() {
        val archive = makeZip(glibcEntries)
        File(pm.rootfsBase, "old-marker").writeText("old-base")
        File(pm.data, "chat.json").writeText("keep-me")
        File(pm.homeUser, "oauth.json").writeText("keep-me-too")
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val wrong = "0".repeat(64)
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs")), wrong, maxAttemptsPerMirror = 1)
            try {
                mgr.downloadAndActivate()
                fail("Expected SHA mismatch failure")
            } catch (e: RootfsDownloadException) {
                assertTrue(e.message!!.contains("SHA-256"))
            }
        }
        assertEquals("old-base", File(pm.rootfsBase, "old-marker").readText())
        assertFalse(File(pm.rootfsBase, "etc/os-release").exists())
        assertFalse(File(pm.rootfsPrev, "old-marker").exists())
        assertEquals("keep-me", File(pm.data, "chat.json").readText())
        assertEquals("keep-me-too", File(pm.homeUser, "oauth.json").readText())
    }

    @Test fun rejectsMuslAlpineArchiveAndKeepsOldRootfs() {
        val alpine = makeZip(mapOf(
            "etc/alpine-release" to "3.20",
            "lib/ld-musl-aarch64.so.1" to "musl-loader",
            "usr/bin/node" to "node",
        ))
        File(pm.rootfsBase, "old-marker").writeText("old-base")
        TestHttpServer { TestHttpResponse(body = alpine) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs")), sha256(alpine))
            try {
                mgr.downloadAndActivate()
                fail("Expected musl rejection")
            } catch (e: MuslRootfsException) {
                assertTrue(e.message!!.contains("musl") || e.message!!.contains("Alpine"))
            }
            assertEquals(1, server.requests.size)
        }
        assertEquals("old-base", File(pm.rootfsBase, "old-marker").readText())
        assertFalse(File(pm.rootfsBase, "etc/alpine-release").exists())
    }

    @Test fun rejectsArchiveWithoutGlibcLoader() {
        val noLoader = makeZip(mapOf("etc/os-release" to "NAME=Ubuntu", "usr/bin/node" to "node"))
        File(pm.rootfsBase, "old-marker").writeText("old-base")
        TestHttpServer { TestHttpResponse(body = noLoader) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs")), sha256(noLoader))
            try {
                mgr.downloadAndActivate()
                fail("Expected glibc loader validation failure")
            } catch (e: RootfsVerificationException) {
                assertTrue(e.message!!.contains("ld-linux-aarch64"))
            }
        }
        assertEquals("old-base", File(pm.rootfsBase, "old-marker").readText())
    }
}
