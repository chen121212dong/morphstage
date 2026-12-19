package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

class RuntimeBootstrapperTest {
    @get:Rule val tmp = TemporaryFolder()

    private val manifestJson = """
        {
          "version": "stage0-rootfs-v1",
          "arch": "arm64-v8a",
          "libc": "glibc",
          "nodeVersion": "24.24.0",
          "sha256": "${"b".repeat(64)}",
          "mirrors": ["https://example.com/rootfs.tar.gz"]
        }
    """.trimIndent()

    private class FakeProcess : ProotLauncher.ManagedProcess {
        val destroyed = AtomicBoolean(false)
        override fun waitForExit(): Int { Thread.sleep(60_000); return 0 }
        override fun stderrStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun destroy(graceMs: Long): Boolean { destroyed.set(true); return true }
    }

    private inner class Fixture(val pm: StoragePartitionManager, val logger: DiagnosticsLogger, val metrics: StartupMetricsTracker) {
        fun assets(kernelEntry: String = "index.js", manifest: String? = manifestJson): File {
            val assets = File(tmp.root, "assets-${System.nanoTime()}")
            File(assets, "morphstage-runtime/kernel/$kernelEntry").apply {
                parentFile!!.mkdirs(); writeText("console.log('k')")
            }
            File(assets, "morphstage-runtime/plugins-builtin/default-stage/index.html").apply {
                parentFile!!.mkdirs(); writeText("<html/>")
            }
            if (manifest != null) File(assets, "morphstage-runtime/rootfs-manifest.json").writeText(manifest)
            return assets
        }
        fun bootstrapper(
            assetsRoot: File,
            nativeDir: File?,
            processFactory: (List<String>, Map<String, String>, File?) -> ProotLauncher.ManagedProcess =
                { _, _, _ -> FakeProcess() },
            client: KernelClient? = null,
            rootfs: RootfsProvider = RootfsProvider { RootfsActivationResult(File("x"), "b".repeat(64), "m", RootfsSwapResult(pm.rootfsBase, null, true, true)) },
            health: () -> Boolean = { true },
            target: File = pm.rootfsBase,
            onProgress: (BootProgress) -> Unit = {},
            healthPollAttempts: Int = 3,
            sleep: (Long) -> Unit = { },
            dnsServersProvider: () -> List<String> = { emptyList() },
            guestUidProvider: () -> Int = { -1 },
            forceReinstallRuntime: Boolean = false,
            previousKernelPid: Long? = null,
            healthPidProvider: (KernelClient) -> Long? = { null },
        ): RuntimeBootstrapper {
            if (!target.exists()) target.mkdirs()
            val launcher = ProotLauncher(pm, logger) { it.isFile }
            return RuntimeBootstrapper(
                partitions = pm, logger = logger, metrics = metrics,
                assetInstaller = RuntimeAssetInstaller(pm, logger, DirectoryRuntimeAssetSource(assetsRoot)),
                rootfsFactory = { _, onProgress -> object : RootfsProvider {
                    override fun downloadAndActivate(): RootfsActivationResult {
                        onProgress(100L, 200L); return rootfs.downloadAndActivate()
                    }
                } },
                launcher = launcher,
                processFactory = processFactory,
                nativeLibraryDir = nativeDir,
                kernelClientProvider = { client ?: error("no client") },
                connectKernel = { },
                healthCheck = { health() },
                onProgress = onProgress,
                healthPollAttempts = healthPollAttempts,
                sleep = sleep,
                dnsServersProvider = dnsServersProvider,
                guestUidProvider = guestUidProvider,
                forceReinstallRuntime = forceReinstallRuntime,
                previousKernelPid = previousKernelPid,
                healthPidProvider = healthPidProvider,
            )
        }
    }

    private fun setup(): Fixture {
        val root = tmp.newFolder("root-${System.nanoTime()}")
        val pm = StoragePartitionManager(root)
        pm.ensureAllDirectories()
        return Fixture(pm, DiagnosticsLogger(pm.diagnostics), StartupMetricsTracker())
    }

    private fun nativeDir(executable: Boolean = true): File {
        val dir = tmp.newFolder("native-${System.nanoTime()}")
        File(dir, "libproot.so").apply { writeText("x"); setExecutable(executable, false) }
        File(dir, "libproot-loader.so").apply { writeText("x"); setExecutable(executable, false) }
        return dir
    }

    private fun client(): KernelClient = KernelClient("http://127.0.0.1:18765", "c".repeat(64))

    @Test fun bootFailureAtManifestOpensForReason() {
        val f = setup()
        val stages = mutableListOf<BootStage>()
        val result = f.bootstrapper(
            f.assets(manifest = manifestJson.replace("b".repeat(64), "")),
            nativeDir(), client = client(),
            onProgress = { stages.add(it.stage) },
        ).run()
        assertFalse(result.ready)
        assertEquals(BootStage.CHECK_ROOTFS, result.stage)
        assertTrue(result.message.contains("未就绪"))
        assertTrue(stages.contains(BootStage.CHECK_ROOTFS))
    }

    @Test fun downloadsRootfsWhenMissingAndPassesProgress() {
        val f = setup()
        var downloadCalls = 0
        val progress = mutableListOf<BootProgress>()
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            rootfs = RootfsProvider {
                downloadCalls++
                File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
                RootfsActivationResult(File("x"), "b".repeat(64), "m", RootfsSwapResult(f.pm.rootfsBase, null, true, true))
            },
            onProgress = { progress.add(it) },
        ).run()
        assertTrue(result.ready)
        assertEquals(1, downloadCalls)
        assertTrue(progress.any { it.stage == BootStage.DOWNLOAD_ROOTFS && it.downloadedBytes == 100L && it.totalBytes == 200L })
    }

    @Test fun skipsDownloadWhenRootfsAlreadyHasGlibcLoader() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        var downloadCalls = 0
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            rootfs = RootfsProvider { downloadCalls++; error("should not download") },
        ).run()
        assertTrue(result.ready)
        assertEquals(0, downloadCalls)
    }

    @Test fun missingRealProotBinariesFailsToRescue() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val emptyNative = tmp.newFolder("empty-native")
        val missing = f.bootstrapper(f.assets(), emptyNative, client = client()).run()
        assertFalse(missing.ready)
        assertEquals(BootStage.LOCATE_BINARIES, missing.stage)
        assertTrue(missing.message.contains("PRoot"))
    }

    @Test fun startsProotWithContractCommandEnvironmentAndBindings() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        var capturedCommand: List<String>? = null
        var capturedEnv: Map<String, String>? = null
        var capturedWorkDir: File? = null
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            processFactory = { c, e, w -> capturedCommand = c; capturedEnv = e; capturedWorkDir = w; FakeProcess() },
        ).run()
        assertTrue(result.message, result.ready)
        val args = capturedCommand!!
        assertTrue(
            "PRoot args must end with the guest command",
            args.takeLast(RuntimeBootstrapper.DEFAULT_COMMAND.size) == RuntimeBootstrapper.DEFAULT_COMMAND,
        )
        assertTrue(args.contains(f.pm.runtime.absolutePath + ":/runtime"))
        assertTrue(args.contains("-w") && args[args.indexOf("-w") + 1] == "/workspace")
        assertEquals("c".repeat(64), capturedEnv!!["MORPHSTAGE_AUTH_TOKEN"])
        assertEquals("18765", capturedEnv!!["MORPHSTAGE_PORT"])
        assertEquals("/workspace", capturedEnv!!["MORPHSTAGE_WORKSPACE_DIR"])
        assertEquals("/runtime/plugins-builtin/default-stage", capturedEnv!!["MORPHSTAGE_BUILTIN_STAGE_DIR"])
        assertEquals("/runtime", capturedEnv!!["MORPHSTAGE_ROOT_DIR"])
        assertEquals("/runtime/rootfs-base", capturedEnv!!["MORPHSTAGE_ROOTFS_DIR"])
        assertEquals(f.pm.workspace.absolutePath, capturedWorkDir!!.absolutePath)
        assertTrue(f.pm.runtimeRootfsMount.isDirectory)
    }

    @Test fun healthPollFailureStopsWithRescueReason() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            processFactory = { _, _, _ -> FakeProcess() },
            health = { false },
        ).run()
        assertFalse(result.ready)
        assertEquals(BootStage.WAIT_KERNEL, result.stage)
        assertTrue(result.message.contains("未在预期时间"))
    }

    @Test fun kernelExitFailsFastAndExposesExitReason() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val process = object : ProotLauncher.ManagedProcess {
            override fun waitForExit(): Int {
                Thread.sleep(50)
                return 1
            }
            override fun stderrStream(): InputStream = ByteArrayInputStream("Error: Cannot find module '/runtime/kernel/index.js'\n".toByteArray())
            override fun destroy(graceMs: Long): Boolean = true
        }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            processFactory = { _, _, _ -> process },
            health = { Thread.sleep(100); false },
        ).run()
        assertFalse(result.ready)
        assertEquals(BootStage.WAIT_KERNEL, result.stage)
        assertTrue(result.message.contains("退出"))
        assertTrue(result.message.contains("exitCode=1"))
        assertTrue(result.message.contains("Cannot find module"))
    }

    @Test fun bundledKernelIndexJsIsSelectedAsEntry() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        var command: List<String>? = null
        val result = f.bootstrapper(
            f.assets(kernelEntry = "index.js"), nativeDir(), client = client(),
            processFactory = { c, _, _ -> command = c; FakeProcess() },
        ).run()
        assertTrue(result.ready)
        assertTrue(command!!.contains("/runtime/kernel/index.js"))
    }

    @Test fun rawTypeScriptEntryIsSupported() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        var command: List<String>? = null
        val result = f.bootstrapper(
            f.assets(kernelEntry = "src/index.ts"), nativeDir(), client = client(),
            processFactory = { c, _, _ -> command = c; FakeProcess() },
        ).run()
        assertTrue(result.ready)
        assertTrue(command!!.contains("/runtime/kernel/src/index.ts"))
    }

    @Test fun retryWhileRunningReusesInstalledSnapshotWithoutReinstall() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val assetsRoot = f.assets()
        val native = nativeDir()
        val process = FakeProcess()
        val launcher = ProotLauncher(f.pm, f.logger) { true }
        launcher.start(
            ProotStartConfig(
                executable = File(native, "libproot.so"),
                loader = File(native, "libproot-loader.so"),
                rootfs = f.pm.rootfsBase,
                hostRoot = f.pm.rootDir,
                bindings = launcher.defaultBindings(),
            )
        ) { _, _, _ -> process }
        assertTrue(File(f.pm.runtime, "rootfs-manifest.json").let { !it.exists() })
        RuntimeAssetInstaller(f.pm, f.logger, DirectoryRuntimeAssetSource(assetsRoot)).apply {
            install()
            confirmInstalledRuntimeHealthy()
        }
        val second = RuntimeBootstrapper(
            partitions = f.pm, logger = f.logger, metrics = f.metrics,
            assetInstaller = RuntimeAssetInstaller(f.pm, f.logger, DirectoryRuntimeAssetSource(File(tmp.root, "nonexistent"))),
            rootfsFactory = { _, _ -> error("no download") },
            launcher = launcher,
            processFactory = { _, _, _ -> error("must not start twice") },
            nativeLibraryDir = native,
            kernelClientProvider = { client() },
            connectKernel = { },
            healthCheck = { true },
            healthPollAttempts = 1,
            sleep = { },
        ).run()
        assertTrue(second.message, second.ready)
        launcher.stop()
    }

    @Test fun upgradesRootfsWhenInstalledMarkerShaDiffers() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("old-ld") }
        File(f.pm.rootfsBase, RootfsManager.ROOTFS_MARKER_FILE).writeText(
            """{"version":"stage0-rootfs-v1","sha256":"${"1".repeat(64)}","nodeVersion":"24.24.0"}""",
        )
        var downloadCalls = 0
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            rootfs = RootfsProvider {
                downloadCalls++
                File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").writeText("new-ld")
                RootfsActivationResult(File("x"), "b".repeat(64), "m", RootfsSwapResult(f.pm.rootfsBase, null, true, true))
            },
        ).run()
        assertTrue(result.message, result.ready)
        assertEquals(1, downloadCalls)
        val markerText = File(f.pm.rootfsBase, RootfsManager.ROOTFS_MARKER_FILE).readText()
        assertTrue(markerText.contains("b".repeat(64)))
    }

    @Test fun recoversRootfsBaseFromPrevAfterInterruptedSwap() {
        val f = setup()
        File(f.pm.rootfsPrev, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("prev-ld") }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            rootfs = RootfsProvider { error("should recover rootfs-base.prev instead of downloading") },
        ).run()
        assertTrue(result.message, result.ready)
        assertTrue(File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").exists())
    }


    @Test fun refusesRootfsDirectorySymlinkInsteadOfWritingOutsideGuest() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val outside = tmp.newFolder("outside-guest-config")
        File(outside, "hosts").writeText("outside")
        java.nio.file.Files.createSymbolicLink(File(f.pm.rootfsBase, "etc").toPath(), outside.toPath())
        val result = f.bootstrapper(f.assets(), nativeDir(), client = client()).run()
        assertFalse(result.ready)
        assertEquals(BootStage.CHECK_ROOTFS, result.stage)
        assertEquals("outside", File(outside, "hosts").readText())
    }

    @Test fun writesGuestHostsDynamicResolvConfAndPasswdEntry() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            dnsServersProvider = { listOf("192.168.1.1", "fe80::1%wlan0", "invalid dns!") },
            guestUidProvider = { 10234 },
        ).run()
        assertTrue(result.message, result.ready)

        val hosts = File(f.pm.rootfsBase, "etc/hosts").readText()
        assertTrue(hosts.contains("127.0.0.1 localhost"))

        val resolvLines = File(f.pm.rootfsBase, "etc/resolv.conf").readLines()
        assertEquals("nameserver 192.168.1.1", resolvLines.first())
        assertTrue(resolvLines.contains("nameserver fe80::1"))
        assertTrue(resolvLines.contains("nameserver 223.5.5.5"))
        assertTrue(resolvLines.none { it.contains("invalid") })

        val passwd = File(f.pm.rootfsBase, "etc/passwd").readText()
        assertTrue(passwd.contains("user:x:10234:10234:MorphStage:/home/user:/bin/bash"))
    }

    @Test fun rejectsStaleKernelPidAndReportsEaddrinuseExit() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val sawStalePoll = java.util.concurrent.CountDownLatch(1)
        val exitRecorded = java.util.concurrent.CountDownLatch(1)
        val crashingNewProcess = object : ProotLauncher.ManagedProcess {
            override fun waitForExit(): Int {
                sawStalePoll.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return 1
            }
            override fun stderrStream(): InputStream =
                ByteArrayInputStream("MorphStage kernel failed to start: listen EADDRINUSE: address already in use 127.0.0.1:18765\n".toByteArray())
            override fun destroy(graceMs: Long): Boolean = true
        }
        val launcher = ProotLauncher(f.pm, f.logger) { it.isFile }
        launcher.addStateListener { s ->
            if (s == ProotState.FAILED) exitRecorded.countDown()
        }
        val result = RuntimeBootstrapper(
            partitions = f.pm, logger = f.logger, metrics = f.metrics,
            assetInstaller = RuntimeAssetInstaller(f.pm, f.logger, DirectoryRuntimeAssetSource(f.assets())),
            rootfsFactory = { _, _ -> error("no download") },
            launcher = launcher,
            processFactory = { _, _, _ -> crashingNewProcess },
            nativeLibraryDir = nativeDir(),
            kernelClientProvider = { client() },
            connectKernel = { },
            healthCheck = { true },
            healthPollAttempts = 3,
            sleep = { exitRecorded.await(5, java.util.concurrent.TimeUnit.SECONDS) },
            previousKernelPid = 1833L,
            healthPidProvider = {
                sawStalePoll.countDown()
                1833L
            },
        ).run()
        assertFalse("Must never report restart success when only stale PID 1833 responds", result.ready)
        assertEquals(BootStage.WAIT_KERNEL, result.stage)
        assertTrue(result.message.contains("EADDRINUSE"))
        assertTrue(result.message.contains("exitCode=1"))
    }

    @Test fun acceptsNewKernelPidAfterRestart() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            health = { true },
            previousKernelPid = 1833L,
            healthPidProvider = { 2468L },
        ).run()
        assertTrue(result.message, result.ready)
    }

    @Test fun failsWhenOnlyStaleKernelPidKeepsResponding() {
        val f = setup()
        File(f.pm.rootfsBase, "lib/ld-linux-aarch64.so.1").apply { parentFile!!.mkdirs(); writeText("ld") }
        val result = f.bootstrapper(
            f.assets(), nativeDir(), client = client(),
            health = { true },
            previousKernelPid = 1833L,
            healthPidProvider = { 1833L },
        ).run()
        assertFalse(result.ready)
        assertEquals(BootStage.WAIT_KERNEL, result.stage)
        assertTrue(result.message.contains("1833"))
    }
}
