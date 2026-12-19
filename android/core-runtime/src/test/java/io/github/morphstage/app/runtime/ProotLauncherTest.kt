package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProotLauncherTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeProcess(
        private val exitCode: Int,
        private val stderr: String,
        private val waitLatch: CountDownLatch = CountDownLatch(0),
    ) : ProotLauncher.ManagedProcess {
        val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun waitForExit(): Int { waitLatch.await(5, TimeUnit.SECONDS); return exitCode }
        override fun stderrStream(): InputStream = ByteArrayInputStream(stderr.toByteArray())
        override fun destroy(graceMs: Long): Boolean { destroyed.set(true); return true }
    }

    private fun setup(): Triple<StoragePartitionManager, DiagnosticsLogger, ProotLauncher> {
        val pm = StoragePartitionManager(tmp.newFolder("root-${System.nanoTime()}"))
        pm.ensureAllDirectories()
        val logger = DiagnosticsLogger(pm.diagnostics)
        return Triple(pm, logger, ProotLauncher(pm, logger) { true })
    }

    private fun config(pm: StoragePartitionManager): ProotStartConfig {
        val exe = File(tmp.root, "libproot.so").apply { writeText("fixture") }
        return ProotStartConfig(executable = exe, loader = null, rootfs = pm.rootfsBase, hostRoot = pm.rootDir, bindings = pm.let { ProotLauncher(it, DiagnosticsLogger(it.diagnostics)).defaultBindings() })
    }

    @Test fun buildsBindMountArgumentsForAllPartitions() {
        val (pm, logger, launcher) = setup()
        val args = launcher.buildArguments(config(pm))
        val joined = args.joinToString(" ")
        assertTrue(joined.contains("-b ${pm.plugins.absolutePath}:/workspace/plugins"))
        assertTrue(joined.contains("-b ${pm.shell.absolutePath}:/workspace/shell"))
        assertTrue(joined.contains("-b ${pm.data.absolutePath}:/data"))
        assertTrue(joined.contains("-b ${pm.homeUser.absolutePath}:/home/user"))
        assertTrue(joined.contains("-b ${pm.diagnostics.absolutePath}:/diagnostics"))
        assertTrue(joined.contains("-r ${pm.rootfsBase.absolutePath}"))
    }

    @Test fun startStopRestartStateMachine() {
        val (pm, logger, launcher) = setup()
        val cfg = config(pm)
        val process = FakeProcess(0, "", CountDownLatch(1))
        val r1 = launcher.start(cfg) { _, _, _ -> process }
        assertTrue(r1.started)
        assertEquals(ProotState.RUNNING, launcher.state())
        assertTrue(launcher.stop())
        assertTrue(process.destroyed.get())
        assertEquals(ProotState.STOPPED, launcher.state())

        val r2 = launcher.restart(cfg) { _, _, _ -> FakeProcess(0, "") }
        assertTrue(r2.started)
        assertEquals(1, launcher.restartCount())
        launcher.stop()
    }


    @Test fun startIsRejectedWhileStopIsStillInProgress() {
        val (pm, _, launcher) = setup()
        val cfg = config(pm)
        val destroyEntered = CountDownLatch(1)
        val releaseDestroy = CountDownLatch(1)
        val process = object : ProotLauncher.ManagedProcess {
            override fun waitForExit(): Int { releaseDestroy.await(5, TimeUnit.SECONDS); return 0 }
            override fun stderrStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun destroy(graceMs: Long): Boolean {
                destroyEntered.countDown()
                releaseDestroy.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        assertTrue(launcher.start(cfg) { _, _, _ -> process }.started)
        val stopper = Thread { launcher.stop() }.apply { start() }
        assertTrue(destroyEntered.await(2, TimeUnit.SECONDS))
        assertEquals(ProotState.STOPPING, launcher.state())
        val rejected = launcher.start(cfg) { _, _, _ -> FakeProcess(0, "") }
        assertFalse(rejected.started)
        releaseDestroy.countDown()
        stopper.join(2000)
        assertEquals(ProotState.STOPPED, launcher.state())
    }

    @Test fun capturesSigsegvFromStderrAndWritesDiagnostics() {
        val (pm, logger, launcher) = setup()
        val cfg = config(pm)
        val stderr = "proot warning: ptrace\nchild terminated with signal 11 (SIGSEGV)\n"
        val started = launcher.start(cfg) { _, _, _ -> FakeProcess(139, stderr) }
        assertTrue(started.started)
        val deadline = System.currentTimeMillis() + 3000
        while (launcher.lastExit() == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val exit = launcher.lastExit()
        assertNotNull(exit)
        assertEquals("SIGSEGV", exit!!.signalName)
        assertEquals(11, exit.signal)
        assertTrue(launcher.signalDiagnostics().observedSignals().contains("SIGSEGV"))
        assertTrue(logger.recent(50).any { it.category == "proot-signal" && it.message.contains("SIGSEGV") })
        assertTrue(logger.readDiskLines().any { it.contains("SIGSEGV") })
    }

    @Test fun capturesSigsysAndSigabrtSignals() {
        val cases = listOf(
            Triple("child terminated with signal 31 (SIGSYS)\n", 159, "SIGSYS"),
            Triple("Fatal: SIGABRT\n", 134, "SIGABRT"),
        )
        for ((stderr, code, name) in cases) {
            val (pm, logger, launcher) = setup()
            val started = launcher.start(config(pm)) { _, _, _ -> FakeProcess(code, stderr) }
            assertTrue(started.started)
            val deadline = System.currentTimeMillis() + 3000
            while (launcher.lastExit() == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(name, launcher.lastExit()?.signalName)
            assertTrue(logger.recent(50).any { it.message.contains(name) })
        }
    }

    @Test fun failsCleanlyWhenExecutableMissing() {
        val (pm, logger, _) = setup()
        val launcher = ProotLauncher(pm, logger) { false }
        val cfg = config(pm)
        val result = launcher.start(cfg) { _, _, _ -> FakeProcess(0, "") }
        assertEquals(false, result.started)
        assertEquals(ProotState.FAILED, launcher.state())
    }

    @Test fun loaderLookupDoesNotFallBackToGlibcDynamicLoader() {
        val (pm, _, launcher) = setup()
        File(pm.rootfsBase, "usr/lib/ld-linux-aarch64.so.1").apply {
            parentFile!!.mkdirs()
            writeText("glibc-loader")
        }
        assertNull(launcher.locateLoader(null))
    }

    @Test fun stripsAndroidHostEnvironmentAndKeepsGuestPath() {
        val inherited = mutableMapOf(
            "LD_PRELOAD" to "/system/lib64/libfoo.so",
            "LD_LIBRARY_PATH" to "/system/lib64",
            "ANDROID_ROOT" to "/system",
            "CLASSPATH" to "/system/framework/x.jar",
            "KEEP" to "yes",
        )
        ProotLauncher.applyEnvironment(inherited, mapOf(
            "PATH" to ProotLauncher.LINUX_PATH,
            "PROOT_LOADER" to "/data/app/x/lib/libproot-loader.so",
        ))
        assertTrue(inherited["LD_PRELOAD"] == null)
        assertTrue(inherited["LD_LIBRARY_PATH"] == null)
        assertTrue(inherited["ANDROID_ROOT"] == null)
        assertTrue(inherited["CLASSPATH"] == null)
        assertEquals("yes", inherited["KEEP"])
        assertEquals(ProotLauncher.LINUX_PATH, inherited["PATH"])
        assertEquals("/data/app/x/lib/libproot-loader.so", inherited["PROOT_LOADER"])
    }

    @Test fun guestEnvIncludesLinuxPathLangAndNoEnvWrapperCommand() {
        val (pm, logger, launcher) = setup()
        val cfg = config(pm)
        var capturedEnv: Map<String, String>? = null
        var capturedCommand: List<String>? = null
        launcher.start(cfg) { c, e, _ -> capturedCommand = c; capturedEnv = e; FakeProcess(0, "") }
        assertEquals(ProotLauncher.LINUX_PATH, capturedEnv!!["PATH"])
        assertEquals("C.UTF-8", capturedEnv!!["LANG"])
        assertEquals("/usr/bin/node", cfg.command.first())
        assertTrue(!capturedCommand!!.contains("/usr/bin/env"))
        launcher.stop()
    }

    @Test fun passesLoaderPathViaEnvironmentAndKeepsLink2SymlinkFlag() {
        val (pm, logger, launcher) = setup()
        val loader = File(tmp.root, "libproot-loader.so").apply { writeText("loader-fixture") }
        val exe = File(tmp.root, "libproot.so").apply { writeText("proot-fixture") }
        val cfg = ProotStartConfig(
            executable = exe,
            loader = loader,
            rootfs = pm.rootfsBase,
            hostRoot = pm.rootDir,
            bindings = launcher.defaultBindings(),
        )
        val args = launcher.buildArguments(cfg)
        assertTrue(args.contains("--link2symlink"))
        assertTrue("loader must not be passed as a bare -l argument", !args.contains("-l"))
        var capturedEnv: Map<String, String>? = null
        launcher.start(cfg) { _, env, _ ->
            capturedEnv = env
            FakeProcess(0, "")
        }
        assertEquals(loader.absolutePath, capturedEnv!!["PROOT_LOADER"])
        launcher.stop()
    }

    @Test fun packagedLibprootFixtureIs16kbAlignedArm64Elf() {
        val candidates = listOf(
            File("src/main/jniLibs/arm64-v8a/libproot.so"),
            File("core-runtime/src/main/jniLibs/arm64-v8a/libproot.so"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("libproot.so fixture must be present in jniLibs", file)
        val bytes = file!!.readBytes()
        assertEquals(0x7f, bytes[0].toInt() and 0xff)
        assertEquals('E'.code, bytes[1].toInt())
        assertEquals(183, (bytes[18].toInt() and 0xff) or ((bytes[19].toInt() and 0xff) shl 8))
        assertLoadSegments16kbAligned(bytes)
    }

    @Test fun packagedLoaderFixtureIsAlso16kbAlignedArm64Elf() {
        val file = listOf(
            File("src/main/jniLibs/arm64-v8a/libproot-loader.so"),
            File("core-runtime/src/main/jniLibs/arm64-v8a/libproot-loader.so"),
        ).firstOrNull { it.exists() }
        assertNotNull(file)
        val bytes = file!!.readBytes()
        assertEquals(0x7f, bytes[0].toInt() and 0xff)
        assertEquals(183, (bytes[18].toInt() and 0xff) or ((bytes[19].toInt() and 0xff) shl 8))
        assertLoadSegments16kbAligned(bytes)
    }

    /** Real NDK PIE ELF starts with PT_PHDR (p_align 8); only PT_LOAD segments need 16 KB. */
    private fun assertLoadSegments16kbAligned(bytes: ByteArray) {
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val phoff = buffer.getLong(32).toInt()
        val phentsize = buffer.getShort(54).toInt() and 0xffff
        val phnum = buffer.getShort(56).toInt() and 0xffff
        var loadCount = 0
        for (i in 0 until phnum) {
            val base = phoff + i * phentsize
            val pType = buffer.getInt(base)
            val pAlign = buffer.getLong(base + 48)
            if (pType == 1) {
                loadCount++
                assertTrue("PT_LOAD p_align must be >= 16384, got $pAlign", pAlign >= 16384 && pAlign % 16384L == 0L)
            }
        }
        assertTrue("ELF must contain at least one PT_LOAD segment", loadCount > 0)
    }

    @Test fun staleWaiterFromStoppedProcessDoesNotClobberRestartedProcessState() {
        val (pm, _, launcher) = setup()
        val cfg = config(pm)
        val latch1 = CountDownLatch(1)
        val latch2 = CountDownLatch(1)
        assertTrue(launcher.start(cfg) { _, _, _ -> FakeProcess(137, "killed", latch1) }.started)
        assertTrue(launcher.stop())

        assertTrue(launcher.start(cfg) { _, _, _ -> FakeProcess(0, "", latch2) }.started)
        assertEquals(ProotState.RUNNING, launcher.state())

        // Release old process waiter AFTER process #2 is already RUNNING.
        latch1.countDown()
        Thread.sleep(150)

        assertEquals("Stale waiter must not clobber active process state", ProotState.RUNNING, launcher.state())
        assertNull("Stale waiter must not overwrite lastExit of restarted process", launcher.lastExit())

        latch2.countDown()
        launcher.stop()
    }

    @Test fun guestEnvIncludesUserToolPathsAndHonorsCallerOverrides() {
        val (pm, _, launcher) = setup()
        val cfg = config(pm).copy(
            environment = mapOf(
                "HOME" to "/custom/home",
                "MORPHSTAGE_CUSTOM" to "enabled",
            ),
        )
        var capturedEnv: Map<String, String>? = null
        launcher.start(cfg) { _, env, _ -> capturedEnv = env; FakeProcess(0, "") }
        assertTrue(capturedEnv!!["PATH"]!!.contains("/home/user/.local/bin"))
        assertTrue(capturedEnv!!["PATH"]!!.contains("/home/user/.npm-global/bin"))
        assertEquals("/home/user/.npm-global", capturedEnv!!["NPM_CONFIG_PREFIX"])
        assertEquals("/custom/home", capturedEnv!!["HOME"])
        assertEquals("enabled", capturedEnv!!["MORPHSTAGE_CUSTOM"])
        launcher.stop()
    }
}
