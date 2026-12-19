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
import java.util.zip.GZIPOutputStream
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

    private fun makeTarGzWithPaxAndExec(): ByteArray {
        val tarBytes = ByteArrayOutputStream()
        fun writeEntry(name: String, modeOctal: String, typeFlag: Char, content: ByteArray) {
            val header = ByteArray(512)
            name.toByteArray(Charsets.UTF_8).copyInto(header, 0, 0, minOf(name.length, 100))
            modeOctal.padStart(7, '0').toByteArray().copyInto(header, 100)
            "0000000".toByteArray().copyInto(header, 108)
            "0000000".toByteArray().copyInto(header, 116)
            content.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
            "00000000000".toByteArray().copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = typeFlag.code.toByte()
            "ustar\u000000".toByteArray().copyInto(header, 257)
            val checksum = header.sumOf { it.toInt() and 0xff }
            checksum.toString(8).padStart(6, '0').toByteArray().copyInto(header, 148)
            header[154] = 0
            header[155] = ' '.code.toByte()
            tarBytes.write(header)
            tarBytes.write(content)
            val pad = (512 - (content.size % 512)) % 512
            if (pad > 0) tarBytes.write(ByteArray(pad))
        }

        writeEntry("PaxHeaders.0/usr", "0000644", 'x', "20 mtime=1700000000\n".toByteArray())
        writeEntry("lib/ld-linux-aarch64.so.1", "0000755", '0', "glibc-loader".toByteArray())
        writeEntry("usr/bin/node", "0000755", '0', "#!/bin/sh\necho ok\n".toByteArray())
        tarBytes.write(ByteArray(1024))

        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(tarBytes.toByteArray()) }
        return gz.toByteArray()
    }

    private fun paxRecord(key: String, value: String): String {
        val body = " $key=$value\n"
        var len = body.length + 1
        while (true) {
            val candidate = "$len$body"
            if (candidate.length == len) return candidate
            len = candidate.length
        }
    }

    private fun makeTarGzWithPaxPath(paxPath: String, fallbackName: String, content: String): ByteArray {
        val tarBytes = ByteArrayOutputStream()
        fun writeEntry(name: String, modeOctal: String, typeFlag: Char, data: ByteArray) {
            val header = ByteArray(512)
            name.toByteArray(Charsets.UTF_8).copyInto(header, 0, 0, minOf(name.length, 100))
            modeOctal.padStart(7, '0').toByteArray().copyInto(header, 100)
            "0000000".toByteArray().copyInto(header, 108)
            "0000000".toByteArray().copyInto(header, 116)
            data.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
            "00000000000".toByteArray().copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = typeFlag.code.toByte()
            "ustar\u000000".toByteArray().copyInto(header, 257)
            tarBytes.write(header)
            tarBytes.write(data)
            val pad = (512 - (data.size % 512)) % 512
            if (pad > 0) tarBytes.write(ByteArray(pad))
        }
        writeEntry("PaxHeaders.0/entry", "0000644", 'x', paxRecord("path", paxPath).toByteArray())
        writeEntry(fallbackName, "0000755", '0', content.toByteArray())
        writeEntry("lib/ld-linux-aarch64.so.1", "0000755", '0', "glibc-loader".toByteArray())
        tarBytes.write(ByteArray(1024))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(tarBytes.toByteArray()) }
        return gz.toByteArray()
    }

    @Test fun appliesPaxPathRecordsForLongEntryNames() {
        val longPath = "usr/lib/aarch64-linux-gnu/" + "nested/".repeat(12) + "liblong.so"
        val archive = makeTarGzWithPaxPath(longPath, "placeholder-name", "long-name-content")
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs.tar.gz")), sha256(archive))
            mgr.downloadAndActivate()
            val extracted = File(pm.rootfsBase, longPath)
            assertTrue("PAX path must be honored: $longPath", extracted.exists())
            assertEquals("long-name-content", extracted.readText())
            assertTrue(extracted.canExecute())
            assertFalse(File(pm.rootfsBase, "placeholder-name").exists())
        }
    }

    @Test fun extractsTarGzPreservingExecutableBitAndSkippingPaxHeaders() {
        val archive = makeTarGzWithPaxAndExec()
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/rootfs.tar.gz")), sha256(archive))
            mgr.downloadAndActivate()
            val nodeBin = File(pm.rootfsBase, "usr/bin/node")
            val loader = File(pm.rootfsBase, "lib/ld-linux-aarch64.so.1")
            assertTrue(nodeBin.exists())
            assertTrue("usr/bin/node must preserve POSIX executable bit", nodeBin.canExecute())
            assertTrue("ld-linux-aarch64.so.1 must preserve POSIX executable bit", loader.canExecute())
            assertFalse(File(pm.rootfsBase, "PaxHeaders.0").exists())
        }
    }

    private fun makeTarGz(entries: List<TarSpec>): ByteArray {
        val tarBytes = ByteArrayOutputStream()
        for (spec in entries) {
            val header = ByteArray(512)
            spec.name.toByteArray(Charsets.UTF_8).copyInto(header, 0, 0, minOf(spec.name.length, 100))
            spec.modeOctal.padStart(7, '0').toByteArray().copyInto(header, 100)
            "0000000".toByteArray().copyInto(header, 108)
            "0000000".toByteArray().copyInto(header, 116)
            spec.content.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
            "00000000000".toByteArray().copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = spec.typeFlag.code.toByte()
            if (spec.linkName.isNotEmpty()) {
                spec.linkName.toByteArray(Charsets.UTF_8).copyInto(header, 157, 0, minOf(spec.linkName.length, 100))
            }
            "ustar\u000000".toByteArray().copyInto(header, 257)
            val checksum = header.sumOf { it.toInt() and 0xff }
            checksum.toString(8).padStart(6, '0').toByteArray().copyInto(header, 148)
            header[154] = 0
            header[155] = ' '.code.toByte()
            tarBytes.write(header)
            tarBytes.write(spec.content)
            val pad = (512 - (spec.content.size % 512)) % 512
            if (pad > 0) tarBytes.write(ByteArray(pad))
        }
        tarBytes.write(ByteArray(1024))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(tarBytes.toByteArray()) }
        return gz.toByteArray()
    }

    private data class TarSpec(
        val name: String,
        val typeFlag: Char = '0',
        val content: ByteArray = ByteArray(0),
        val linkName: String = "",
        val modeOctal: String = "0000755",
    )

    @Test fun writesRootfsVersionMarkerAfterActivation() {
        val archive = makeZip(glibcEntries)
        val expectedSha = sha256(archive)
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(
                pm, logger, listOf(server.url("/rootfs")), expectedSha,
                rootfsVersion = "stage1-rootfs-v2",
                nodeVersion = "24.24.0",
            )
            mgr.downloadAndActivate()
            val marker = File(pm.rootfsBase, RootfsManager.ROOTFS_MARKER_FILE)
            assertTrue("Rootfs marker file must be written on activation", marker.exists())
            val obj = com.google.gson.JsonParser.parseString(marker.readText()).asJsonObject
            assertEquals("stage1-rootfs-v2", obj.get("version").asString)
            assertEquals(expectedSha, obj.get("sha256").asString)
            assertEquals("24.24.0", obj.get("nodeVersion").asString)
        }
    }

    @Test fun rejectsTarEntryWritingThroughEscapingSymlinkParent() {
        File(pm.rootfsBase, "old-marker").writeText("old-base")
        val archive = makeTarGz(listOf(
            TarSpec(name = "escape", typeFlag = '2', linkName = "../../outside-escape"),
            TarSpec(name = "escape/pwned.txt", typeFlag = '0', content = "pwn".toByteArray()),
            TarSpec(name = "lib/ld-linux-aarch64.so.1", typeFlag = '0', content = "glibc-loader".toByteArray()),
        ))
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/evil.tar.gz")), sha256(archive))
            try {
                mgr.downloadAndActivate()
                fail("Expected escaping symlink write to be rejected")
            } catch (e: MuslRootfsException) {
                assertTrue(e.message!!.contains("symlink"))
            }
        }
        assertFalse(File(pm.rootDir, "outside-escape/pwned.txt").exists())
        assertEquals("old-base", File(pm.rootfsBase, "old-marker").readText())
    }


    @Test fun rejectsHardlinkWithMissingTargetInsteadOfSilentlySkippingIt() {
        val archive = makeTarGz(listOf(
            TarSpec(name = "usr/bin/missing", typeFlag = '1', linkName = "usr/bin/not-present"),
            TarSpec(name = "lib/ld-linux-aarch64.so.1", typeFlag = '0', content = "glibc-loader".toByteArray()),
        ))
        File(pm.rootfsBase, "old-marker").writeText("old-base")
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(
                pm, logger, listOf(server.url("/hardlink.tar.gz")), sha256(archive), maxAttemptsPerMirror = 1,
            )
            val error = runCatching { mgr.downloadAndActivate() }.exceptionOrNull()
            assertTrue(error is RootfsDownloadException)
            assertTrue(error?.message.orEmpty().contains("all mirrors failed"))
        }
        assertEquals("old-base", File(pm.rootfsBase, "old-marker").readText())
        assertFalse(File(pm.rootfsBase, "usr/bin/missing").exists())
    }

    @Test fun extractsUsrmergeRelativeSymlinkAndHardlinkedBinary() {
        val archive = makeTarGz(listOf(
            TarSpec(name = "usr/bin/", typeFlag = '5'),
            TarSpec(name = "bin", typeFlag = '2', linkName = "usr/bin"),
            TarSpec(name = "usr/bin/git", typeFlag = '0', content = "git-bin".toByteArray(), modeOctal = "0000755"),
            TarSpec(name = "usr/bin/git-receive-pack", typeFlag = '1', linkName = "usr/bin/git"),
            TarSpec(name = "bin/sh", typeFlag = '0', content = "#!/bin/sh\n".toByteArray(), modeOctal = "0000755"),
            TarSpec(name = "lib/ld-linux-aarch64.so.1", typeFlag = '0', content = "glibc-loader".toByteArray()),
        ))
        TestHttpServer { TestHttpResponse(body = archive) }.use { server ->
            val mgr = RootfsManager(pm, logger, listOf(server.url("/usrmerge.tar.gz")), sha256(archive))
            mgr.downloadAndActivate()
            val hardlink = File(pm.rootfsBase, "usr/bin/git-receive-pack")
            val sh = File(pm.rootfsBase, "usr/bin/sh")
            assertTrue("Hardlinked binary must be extracted", hardlink.exists())
            assertEquals("git-bin", hardlink.readText())
            assertTrue("File written through legitimate usrmerge bin->usr/bin symlink must land inside rootfs", sh.exists())
            assertTrue(sh.canExecute())
        }
    }
}
