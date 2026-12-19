package io.github.morphstage.app.runtime

import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

enum class ProotState { STOPPED, STARTING, RUNNING, STOPPING, FAILED }

data class ProotStartConfig(
    val executable: File,
    val loader: File?,
    val rootfs: File,
    val hostRoot: File,
    val bindings: List<MountBinding>,
    val command: List<String> = listOf("/usr/bin/node", "/runtime/kernel/index.js"),
    val environment: Map<String, String> = emptyMap(),
    val workDir: File? = null,
)

data class MountBinding(val hostPath: File, val guestPath: String, val readOnly: Boolean = false)

/** A terminated process and the signal that ended it (if any). */
data class ProcessExit(val exitCode: Int, val signal: Int?, val signalName: String?, val stderrTail: List<String>)

data class ProotLaunchResult(val started: Boolean, val state: ProotState, val message: String, val command: List<String>)

class SignalDiagnostics(
    private val logger: DiagnosticsLogger,
    private val maxTailLines: Int = 80,
) {
    private val reportedKeys = CopyOnWriteArrayList<String>()
    private val reportedSignals = CopyOnWriteArrayList<String>()

    fun report(signalName: String, exitCode: Int, stage: String, stderrTail: List<String>) {
        val key = "$signalName:$exitCode:$stage"
        if (reportedKeys.contains(key)) return
        reportedKeys.add(key)
        if (!reportedSignals.contains(signalName)) reportedSignals.add(signalName)
        logger.error("proot-signal", "PRoot terminated by signal $signalName", mapOf(
            "signal" to signalName,
            "exitCode" to exitCode,
            "stage" to stage,
            "stderrTail" to stderrTail.takeLast(20),
        ))
    }

    fun observedSignals(): List<String> = reportedSignals.toList()

    companion object {
        private val SIGNAL_NAMES = mapOf(
            1 to "SIGHUP", 2 to "SIGINT", 3 to "SIGQUIT", 4 to "SIGILL", 5 to "SIGTRAP",
            6 to "SIGABRT", 7 to "SIGBUS", 8 to "SIGFPE", 9 to "SIGKILL", 11 to "SIGSEGV",
            13 to "SIGPIPE", 14 to "SIGALRM", 15 to "SIGTERM", 31 to "SIGSYS",
        )

        fun nameOf(signal: Int): String = SIGNAL_NAMES[signal] ?: "SIG$signal"

        /** Extracts "signal 11 (SIGSEGV)" or "SIGSYS" from process stderr lines. */
        fun detectSignal(stderrLines: List<String>, exitCode: Int): Pair<Int?, String?> {
            val text = stderrLines.joinToString("\n")
            val patterns = listOf(
                Regex("signal\\s+(\\d+)\\s*\\(([A-Z0-9]+)\\)", RegexOption.IGNORE_CASE),
                Regex("\\b(SIG[A-Z0-9]+)\\b"),
            )
            for (line in text.lines().reversed()) {
                val m1 = patterns[0].find(line)
                if (m1 != null) {
                    val num = m1.groupValues[1].toIntOrNull()
                    return num to (m1.groupValues[2].uppercase().let { if (it.startsWith("SIG")) it else nameOf(num ?: 0) })
                }
                val m2 = patterns[1].find(line)
                if (m2 != null) {
                    val name = m2.groupValues[1].uppercase()
                    val num = SIGNAL_NAMES.entries.firstOrNull { it.value == name }?.key
                    return num to name
                }
            }
            // POSIX shells report 128+signal for killed children.
            if (exitCode in 129..159) {
                val sig = exitCode - 128
                return sig to nameOf(sig)
            }
            return null to null
        }
    }
}

/**
 * State machine around the PRoot process. It supports injectable executors/process factories
 * so signal handling and the start/stop/restart lifecycle can be tested on the JVM.
 */
class ProotLauncher(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val executableProbe: (File) -> Boolean = { it.isFile && it.canExecute() },
) {
    private val lock = Any()
    private val signalDiagnostics = SignalDiagnostics(logger)
    private var state: ProotState = ProotState.STOPPED
    private var current: ManagedProcess? = null
    private var processGeneration: Long = 0L
    private var restartCount = 0
    private var lastExit: ProcessExit? = null
    private var listeners = CopyOnWriteArrayList<(ProotState) -> Unit>()

    fun state(): ProotState = synchronized(lock) { state }

    fun lastExit(): ProcessExit? = synchronized(lock) { lastExit }

    fun signalDiagnostics(): SignalDiagnostics = signalDiagnostics

    fun addStateListener(listener: (ProotState) -> Unit) { listeners.add(listener) }

    fun restartCount(): Int = synchronized(lock) { restartCount }

    /** Locates the packaged arm64 libproot.so from the native library dir or a fallback dir. */
    fun locateProotBinary(nativeLibraryDir: File?): File? {
        val candidates = buildList {
            if (nativeLibraryDir != null) {
                add(File(nativeLibraryDir, "libproot.so"))
                add(File(nativeLibraryDir, "arm64-v8a/libproot.so"))
            }
            add(File(partitions.rootfsBase, "usr/bin/proot"))
        }
        // An Android package lib directory normally contains other shared libraries too;
        // never mistake a loader or unrelated library for the PRoot executable.
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    fun locateLoader(nativeLibraryDir: File?): File? {
        val candidates = buildList {
            if (nativeLibraryDir != null) {
                add(File(nativeLibraryDir, "libproot-loader.so"))
                add(File(nativeLibraryDir, "libproot-loader-arm64.so"))
            }
        }
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    /**
     * Android 10+ only allows exec from the app's native library dir. `useLegacyPackaging`
     * extracts packaged jniLibs there at install time, so this is the only valid PRoot path
     * for targetSdk 29+. If a future APK ships binaries differently, copy them there first.
     */

    /**
     * PRoot CLI flags are order-sensitive: options must precede the guest command.
     * The custom loader is supplied via the PROOT_LOADER environment variable (see start()).
     */
    fun buildArguments(config: ProotStartConfig): List<String> = buildList {
        add(config.executable.absolutePath)
        add("--link2symlink")
        // The custom loader is provided via PROOT_LOADER in the environment; -l in
        // termux/proot is an alias of --link2symlink and takes no path.
        for (binding in config.bindings) {
            // PRoot's -r is the rootfs root option, not read-only. All bindings use -b.
            // readOnly is carried as metadata for callers; PRoot 5.x has no per-binding ro flag.
            add("-b")
            add("${binding.hostPath.absolutePath}:${binding.guestPath}")
        }
        val guestWorkDir = config.workDir?.let { resolveGuestWorkDir(it, config.bindings) }
        if (guestWorkDir != null) {
            add("-w")
            add(guestWorkDir)
        }
        add("-r")
        add(config.rootfs.absolutePath)
        addAll(config.command)
    }

    /**
     * PRoot `-w` takes a guest path. Callers configure host directories, so translate a host
     * work directory through the bindings (e.g. host `workspace` -> guest `/workspace`).
     */
    fun resolveGuestWorkDir(hostWorkDir: File, bindings: List<MountBinding>): String? {
        val target = hostWorkDir.absoluteFile.normalize()
        val match = bindings
            .map { it to it.hostPath.absoluteFile.normalize() }
            .filter { (_, hostPath) ->
                target == hostPath || target.path.startsWith(hostPath.path + File.separator)
            }
            .maxByOrNull { (_, hostPath) -> hostPath.path.length }
            ?: return null
        val (binding, hostPath) = match
        val relative = target.relativeTo(hostPath).invariantSeparatorsPath
        val base = binding.guestPath.trimEnd('/')
        return if (relative.isEmpty() || relative == ".") base.ifEmpty { "/" } else "$base/$relative"
    }

    fun defaultBindings(): List<MountBinding> = listOf(
        MountBinding(partitions.workspace, "/workspace"),
        MountBinding(partitions.plugins, "/workspace/plugins"),
        MountBinding(partitions.shell, "/workspace/shell"),
        MountBinding(partitions.data, "/data"),
        MountBinding(partitions.homeUser, "/home/user"),
        MountBinding(partitions.diagnostics, "/diagnostics"),
        MountBinding(partitions.runtime, "/runtime", readOnly = true),
        // Android apps run under an unprivileged uid; /dev/null and friends are needed by
        // git/node, and some libc calls expect /proc and /sys to exist from the host.
        MountBinding(File("/dev"), "/dev", readOnly = true),
        MountBinding(File("/proc"), "/proc", readOnly = true),
        MountBinding(File("/sys"), "/sys", readOnly = true),
    )

    fun start(config: ProotStartConfig, processFactory: (List<String>, Map<String, String>, File?) -> ManagedProcess = ::defaultFactory): ProotLaunchResult {
        val generation: Long
        synchronized(lock) {
            if (state == ProotState.RUNNING || state == ProotState.STARTING || state == ProotState.STOPPING) {
                return ProotLaunchResult(false, state, "PRoot lifecycle transition already in progress", emptyList())
            }
            if (!executableProbe(config.executable)) {
                state = ProotState.FAILED
                logger.error("proot", "PRoot binary not executable", mapOf("path" to config.executable.absolutePath))
                notifyState()
                return ProotLaunchResult(false, state, "PRoot binary is missing or not executable", emptyList())
            }
            if (!config.rootfs.exists() || !config.rootfs.isDirectory) {
                state = ProotState.FAILED
                logger.error("proot", "Rootfs base is missing", mapOf("rootfs" to config.rootfs.absolutePath))
                notifyState()
                return ProotLaunchResult(false, state, "Rootfs base is missing", emptyList())
            }
            generation = ++processGeneration
            lastExit = null
            state = ProotState.STARTING
            notifyState()
        }

        val args = buildArguments(config)
        val env = buildMap {
            // Defaults first so caller-provided config.environment overrides are respected instead of clobbered.
            put("PROOT_TMP_DIR", File(partitions.downloads, "tmp").apply { mkdirs() }.absolutePath)
            put("PROOT_NO_SECCOMP", "1")
            config.loader?.let { put("PROOT_LOADER", it.absolutePath) }
            put("PATH", LINUX_PATH)
            put("LANG", "C.UTF-8")
            put("HOME", "/home/user")
            put("USER", "user")
            put("LOGNAME", "user")
            put("SHELL", "/bin/bash")
            put("TMPDIR", "/tmp")
            put("NPM_CONFIG_PREFIX", "/home/user/.npm-global")
            put("UV_TOOL_BIN_DIR", "/home/user/.local/bin")
            put("XDG_CONFIG_HOME", "/home/user/.config")
            put("XDG_DATA_HOME", "/home/user/.local/share")
            put("XDG_CACHE_HOME", "/home/user/.cache")
            put("MORPHSTAGE_ROOTFS_DIR", "/runtime/rootfs-base")
            put("MORPHSTAGE_ROOT_DIR", "/runtime")
            put("MORPHSTAGE_BUILTIN_STAGE_DIR", "/runtime/plugins-builtin/default-stage")
            put("MORPHSTAGE_WORKSPACE_DIR", "/workspace")
            put("MORPHSTAGE_PLUGINS_DIR", "/workspace/plugins")
            put("MORPHSTAGE_SHELL_DIR", "/workspace/shell")
            put("MORPHSTAGE_DATA_DIR", "/data")
            put("MORPHSTAGE_HOME_DIR", "/home/user")
            put("MORPHSTAGE_DIAGNOSTICS_DIR", "/diagnostics")
            putAll(config.environment)
        }
        val tail = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            val process = processFactory(args, env, config.workDir)
            val abortedByStop = synchronized(lock) {
                if (processGeneration != generation || state != ProotState.STARTING) {
                    true
                } else {
                    current = process
                    state = ProotState.RUNNING
                    false
                }
            }
            if (abortedByStop) {
                runCatching { process.destroy(500) }
                return ProotLaunchResult(false, state(), "PRoot start cancelled by concurrent stop", args)
            }
            notifyState()

            // Drain stderr synchronously before waiting: fake and real processes may close
            // quickly, and diagnostics must be complete before lastExit is published.
            val reader = Thread({
                try {
                    process.stderrStream().bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            synchronized(tail) {
                                tail.add(line)
                                if (tail.size > 80) tail.removeAt(0)
                            }
                            logger.debug("proot", line.take(500))
                        }
                    }
                } catch (_: Throwable) { }
            }, "proot-stderr").apply { isDaemon = true; start() }
            Thread({
                val code = process.waitForExit()
                reader.join(1500)
                val tailSnapshot = synchronized(tail) { tail.toList() }
                val (sigNum, sigName) = SignalDiagnostics.detectSignal(tailSnapshot, code)
                val exit = ProcessExit(code, sigNum, sigName, tailSnapshot)
                // A deliberate stop()/restart() invalidates this generation; the old waiter must
                // not emit crash/signal diagnostics for a process the caller just killed.
                val stillCurrent = synchronized(lock) {
                    processGeneration == generation && current === process
                }
                if (stillCurrent) {
                    if (sigName != null) {
                        signalDiagnostics.report(sigName, code, "running", tailSnapshot)
                        logger.error("proot", "PRoot signal failure captured", mapOf("signal" to sigName, "exitCode" to code))
                    } else if (code != 0) {
                        logger.error("proot", "PRoot exited with non-zero code", mapOf("exitCode" to code))
                    }
                }
                val published = synchronized(lock) {
                    if (processGeneration != generation || current !== process) {
                        false
                    } else {
                        lastExit = exit
                        current = null
                        state = if (state == ProotState.STOPPING || code == 0) ProotState.STOPPED else ProotState.FAILED
                        true
                    }
                }
                if (published) notifyState()
            }, "proot-wait").apply { isDaemon = true; start() }

            logger.info("proot", "PRoot started", mapOf(
                "executable" to config.executable.name,
                "loader" to (config.loader?.name ?: "none"),
                "bindings" to config.bindings.size,
            ))
            return ProotLaunchResult(true, state(), "PRoot started", args)
        } catch (t: Throwable) {
            synchronized(lock) {
                if (processGeneration == generation) {
                    state = ProotState.FAILED
                    current = null
                }
            }
            notifyState()
            logger.error("proot", "Failed to start PRoot", mapOf("error" to (t.message ?: t.javaClass.simpleName)))
            return ProotLaunchResult(false, state(), "Failed to start PRoot: ${t.message}", args)
        }
    }

    fun stop(graceMs: Long = 1500): Boolean {
        val process: ManagedProcess?
        val stopGeneration: Long
        synchronized(lock) {
            stopGeneration = ++processGeneration
            process = current
            if (process == null) {
                state = ProotState.STOPPED
                notifyState()
                return true
            }
            state = ProotState.STOPPING
            notifyState()
        }
        val killed = runCatching { process!!.destroy(graceMs) }.getOrElse {
            logger.warn("proot", "PRoot stop failed", mapOf("error" to (it.message ?: it.javaClass.simpleName)))
            false
        }
        synchronized(lock) {
            if (processGeneration == stopGeneration) {
                if (current === process) current = null
                state = ProotState.STOPPED
            }
        }
        notifyState()
        logger.info("proot", "PRoot stopped", mapOf("graceful" to killed))
        return killed
    }

    fun restart(config: ProotStartConfig, processFactory: (List<String>, Map<String, String>, File?) -> ManagedProcess = ::defaultFactory): ProotLaunchResult {
        stop()
        synchronized(lock) { restartCount++ }
        return start(config, processFactory)
    }

    private fun notifyState() {
        val s = synchronized(lock) { state }
        listeners.forEach { runCatching { it(s) } }
    }

    /** Minimal abstraction over Process so tests can inject a scripted exit. */
    interface ManagedProcess {
        fun waitForExit(): Int
        fun stderrStream(): InputStream
        fun destroy(graceMs: Long): Boolean
    }

    class JavaProcess(private val process: Process) : ManagedProcess {
        override fun waitForExit(): Int = process.waitFor()
        // defaultFactory merges stdout+stderr; the merged pipe is exposed as the input stream.
        override fun stderrStream(): InputStream = process.inputStream
        override fun destroy(graceMs: Long): Boolean {
            process.destroy()
            val exited = process.waitFor(graceMs, TimeUnit.MILLISECONDS)
            if (!exited) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
            return exited
        }
    }

    companion object {
        const val LINUX_PATH = "/home/user/.local/bin:/home/user/.npm-global/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        /** Android Zygote variables that must not leak into the glibc guest environment. */
        private val ANDROID_HOST_ENV = listOf(
            "LD_PRELOAD", "LD_LIBRARY_PATH", "CLASSPATH", "BOOTCLASSPATH",
            "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "ANDROID_DATA",
            "ANDROID_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        )

        /** Replaces inherited Android host vars with the sanitized guest environment. */
        fun applyEnvironment(target: MutableMap<String, String>, env: Map<String, String>) {
            for (key in ANDROID_HOST_ENV) target.remove(key)
            target.putAll(env)
        }

        fun defaultFactory(command: List<String>, env: Map<String, String>, workDir: File?): ManagedProcess {
            val pb = ProcessBuilder(command)
            applyEnvironment(pb.environment(), env)
            if (workDir != null) pb.directory(workDir)
            // Merge stdout+stderr so Node errors are captured by the diagnostics reader.
            pb.redirectErrorStream(true)
            return JavaProcess(pb.start())
        }
    }
}
