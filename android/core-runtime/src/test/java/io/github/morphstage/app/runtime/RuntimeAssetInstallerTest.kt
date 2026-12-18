package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuntimeAssetInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun assetsTree(root: File, kernelEntry: String, withStage: Boolean = true, manifest: String? = null) {
        File(root, "morphstage-runtime/kernel/$kernelEntry").apply {
            parentFile!!.mkdirs()
            writeText("console.log('kernel')")
        }
        File(root, "morphstage-runtime/kernel/package.json").writeText("{\"type\":\"module\"}")
        if (withStage) {
            File(root, "morphstage-runtime/plugins-builtin/default-stage/index.html").apply {
                parentFile!!.mkdirs()
                writeText("<html>stage</html>")
            }
            File(root, "morphstage-runtime/plugins-builtin/default-stage/stage.js")
                .writeText("console.log('stage')")
        }
        if (manifest != null) {
            File(root, "morphstage-runtime/rootfs-manifest.json").writeText(manifest)
        }
    }

    private fun sourceWithEntry(entry: String, withStage: Boolean = true, manifest: String? = "{}"): Pair<RuntimeAssetSource, File> {
        val assets = tmp.newFolder("assets-${System.nanoTime()}")
        assetsTree(assets, entry, withStage, manifest)
        return DirectoryRuntimeAssetSource(assets) to assets
    }

    @Test fun installsKernelAndDefaultStageOutsideWorkspace() {
        val assets = tmp.newFolder("assets")
        assetsTree(assets, "index.js", withStage = true, manifest = "{\"version\":\"v\"}")
        val pm = StoragePartitionManager(tmp.newFolder("root"))
        val logger = DiagnosticsLogger(pm.diagnostics)
        val result = RuntimeAssetInstaller(pm, logger, DirectoryRuntimeAssetSource(assets)).install()

        assertEquals(File(pm.runtimeKernel, "index.js").absolutePath, File(result.kernelDir, "index.js").absolutePath)
        assertTrue(File(pm.runtimeKernel, "index.js").exists())
        assertEquals("{\"version\":\"v\"}", result.manifestJson)
        assertTrue(File(pm.runtimePluginsBuiltin, "default-stage/index.html").exists())
        assertTrue(result.builtinStageDir.absolutePath.endsWith("plugins-builtin/default-stage"))
        assertEquals(4, result.fileCount)
    }

    @Test fun supportsRawTypeScriptKernelTree() {
        val assets = tmp.newFolder("assets-ts")
        assetsTree(assets, "src/index.ts", withStage = true, manifest = "{}")
        val pm = StoragePartitionManager(tmp.newFolder("root-ts"))
        val logger = DiagnosticsLogger(pm.diagnostics)
        val result = RuntimeAssetInstaller(pm, logger, DirectoryRuntimeAssetSource(assets)).install()
        assertTrue(File(result.kernelDir, "src/index.ts").exists())
    }

    @Test fun reinstallReplacesStaleAssetsInsteadOfAccumulating() {
        val first = tmp.newFolder("a1")
        assetsTree(first, "index.js", withStage = true, manifest = "{}")
        File(first, "morphstage-runtime/kernel/obsolete.js").writeText("old")
        val second = tmp.newFolder("a2")
        assetsTree(second, "index.js", withStage = true, manifest = "{}")
        val pm = StoragePartitionManager(tmp.newFolder("root2"))
        val logger = DiagnosticsLogger(pm.diagnostics)
        RuntimeAssetInstaller(pm, logger, DirectoryRuntimeAssetSource(first)).install()
        assertTrue(File(pm.runtimeKernel, "obsolete.js").exists())
        RuntimeAssetInstaller(pm, logger, DirectoryRuntimeAssetSource(second)).install()
        assertTrue(!File(pm.runtimeKernel, "obsolete.js").exists())
        assertTrue(File(pm.runtimeKernel, "index.js").exists())
    }

    @Test fun missingKernelOrStageOrManifestFailsWithChineseReason() {
        val cases = listOf<Pair<String, RuntimeAssetSource>>(
            "内核入口" to sourceWithEntry("index.js", withStage = true, manifest = "{}").first.let { src ->
                object : RuntimeAssetSource by src {
                    override fun list(prefix: String) = if (prefix.endsWith("kernel")) emptyList() else src.list(prefix)
                }
            },
            "出厂主舞台" to sourceWithEntry("index.js", withStage = true, manifest = "{}").first.let { src ->
                object : RuntimeAssetSource by src {
                    override fun list(prefix: String) = if (prefix.endsWith("default-stage")) emptyList() else src.list(prefix)
                }
            },
            "rootfs 清单" to sourceWithEntry("index.js", withStage = true, manifest = null).first,
        )
        cases.forEachIndexed { index, (expected, src) ->
            val pm = StoragePartitionManager(tmp.newFolder("root-missing-$index"))
            val error = runCatching {
                RuntimeAssetInstaller(pm, DiagnosticsLogger(pm.diagnostics), src).install()
            }.exceptionOrNull()
            assertTrue("case $index expected failure: $error", error is java.io.IOException)
            assertTrue("case $index message: ${error?.message}", error?.message?.contains(expected) == true)
        }
    }
}
