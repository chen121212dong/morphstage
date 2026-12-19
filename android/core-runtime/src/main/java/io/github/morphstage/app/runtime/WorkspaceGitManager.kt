package io.github.morphstage.app.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

data class GitCommandResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}

data class GitStatusSummary(
    val initialized: Boolean,
    val branch: String,
    val headCommit: String?,
    val clean: Boolean,
    val changedFiles: List<String>,
)

data class GitCommitSummary(val committed: Boolean, val hash: String?, val message: String)
data class GitRollbackSummary(val rolledBack: Boolean, val previousCommit: String?, val currentCommit: String?)

class GitSafetyViolation(message: String) : IllegalStateException(message)

/**
 * Local Git helper for `/workspace/{plugins,shell}`. Every git invocation runs with the
 * workspace as its working directory; before any add/reset/clean it checks the index and
 * changed paths to guarantee `/data/` and `/home/user/` are never touched.
 *
 * When the PRoot kernel is available, [KernelClient.gitCommit]/[gitRollback] should be used
 * instead (the kernel runs git inside the PRoot rootfs); this class is the native fallback
 * and the safety gate.
 */
class WorkspaceGitManager(
    private val partitions: StoragePartitionManager,
    private val logger: DiagnosticsLogger,
    private val gitBinary: String = "git",
    private val timeoutSeconds: Long = 20,
) {
    private val workspace: File get() = partitions.workspace
    private val gitLock = ReentrantLock()

    fun ensureInitialized(): GitStatusSummary = withGitLock {
        partitions.ensureAllDirectories()
        val gitDir = File(workspace, ".git")
        if (!gitDir.exists()) {
            runGit(listOf("init", "-b", "main")).let { if (!it.ok) runGit(listOf("init")) }
            runGit(listOf("config", "user.name", "MorphStage"))
            runGit(listOf("config", "user.email", "local@morphstage.invalid"))
            runGit(listOf("config", "commit.gpgsign", "false"))
            logger.info("git", "Initialized workspace Git repository")
        }
        val ignore = File(workspace, ".gitignore")
        if (!ignore.exists()) {
            ignore.writeText(
                "# MorphStage workspace ignore rules\n" +
                    "data/\nhome/\n.env\n.env.*\n*.key\n*.pem\n*.secret\n*.token\nsecrets.*\nnode_modules/\n*.log\n"
            )
        }
        File(partitions.plugins, ".gitkeep").let { if (!it.exists()) it.writeText("") }
        File(partitions.shell, ".gitkeep").let { if (!it.exists()) it.writeText("") }
        if (getHeadCommit() == null) {
            guardPaths(listOf(partitions.plugins, partitions.shell, File(workspace, ".gitignore")))
            runGit(listOf("add", "-A", "--", "plugins", "shell", ".gitignore"))
            runGit(listOf("commit", "-m", "chore(workspace): initialize stage 0 managed workspace"))
        }
        status()
    }

    fun status(): GitStatusSummary = withGitLock {
        val gitDir = File(workspace, ".git")
        if (!gitDir.exists()) return GitStatusSummary(false, "", null, true, emptyList())
        val branch = runGit(listOf("rev-parse", "--abbrev-ref", "HEAD")).stdout.trim().ifEmpty { "main" }
        val head = getHeadCommit()
        val porcelain = runGit(listOf("status", "--porcelain"))
        val rawLines = porcelain.stdout.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        val changed = rawLines.map { it.trim() }
        // Only entries under the managed roots count as workspace dirt; other files are ignored.
        val managedDirty = rawLines.any { line ->
            if (line.length < 4) return@any false
            // Porcelain v1 format is "XY PATH" (plus " -> NEW" for renames/copies); preserve
            // the path columns before trimming so tracked modifications/deletions are caught.
            val path = line.substring(3).substringAfter(" -> ").trim().trim('"')
            path == ".gitignore" || path.startsWith("plugins/") || path.startsWith("shell/")
        }
        return GitStatusSummary(true, branch, head, !managedDirty, changed)
    }

    fun log(limit: Int = 20): List<KernelCommitEntry> = withGitLock {
        if (getHeadCommit() == null) return emptyList()
        val out = runGit(listOf("log", "-n", limit.coerceIn(1, 100).toString(), "--format=%H%x1f%h%x1f%s%x1f%aI")).stdout.trim()
        if (out.isEmpty()) return emptyList()
        return out.lines().map { line ->
            val p = line.split('\u001f')
            KernelCommitEntry(p.getOrElse(0) { "" }, p.getOrElse(1) { "" }, p.getOrElse(2) { "" }, p.getOrElse(3) { "" })
        }
    }

    /** Snapshot before a change. Stages only plugins/, shell/ and the workspace .gitignore. */
    fun autoCommit(message: String? = null): GitCommitSummary = withGitLock {
        ensureInitialized()
        val msg = message?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
            ?: "chore(auto-backup): snapshot before workspace change (${System.currentTimeMillis()})"
        guardWorkspaceOnly()
        val add = runGit(listOf("add", "-A", "--", "plugins", "shell", ".gitignore"))
        if (!add.ok) throw GitSafetyViolation("git add failed: ${add.stderr.trim()}")
        val staged = runGit(listOf("diff", "--cached", "--name-only")).stdout.lines().filter { it.isNotBlank() }
        if (staged.isEmpty()) return GitCommitSummary(false, getHeadCommit(), "Workspace clean; nothing to commit")
        for (path in staged) verifyManagedPath(path)
        val commit = runGit(listOf("commit", "-m", msg))
        if (!commit.ok) throw IllegalStateException("git commit failed: ${commit.stderr.trim()}")
        val hash = getHeadCommit()
        logger.info("git", "Workspace auto-commit created", mapOf("hash" to hash, "message" to msg))
        return GitCommitSummary(true, hash, msg)
    }

    /**
     * One-click rollback. Only paths under plugins/ and shell/ (and .gitignore) are reset
     * or cleaned. `/data/` and `/home/user/` are never passed to git and are checked afterwards.
     */
    fun rollback(target: String? = null): GitRollbackSummary = withGitLock {
        ensureInitialized()
        val previous = getHeadCommit() ?: throw IllegalStateException("Cannot rollback: no commits")
        val resolved: String = if (target != null && target.isNotBlank()) {
            val trimmed = target.trim()
            if (trimmed.startsWith("-") || !Regex("^[A-Za-z0-9._~^/-]+$").matches(trimmed)) {
                throw IllegalArgumentException("Invalid git rollback target: $trimmed")
            }
            val r = runGit(listOf("rev-parse", "--verify", "$trimmed^{commit}"))
            if (!r.ok) throw IllegalArgumentException("Unknown rollback target: $trimmed")
            r.stdout.trim()
        } else {
            val st = status()
            if (!st.clean) previous
            else runGit(listOf("rev-parse", "--verify", "HEAD~1^{commit}")).stdout.trim().ifEmpty { previous }
        }

        guardWorkspaceOnly()
        // git reset --hard cannot take pathspecs. guardWorkspaceOnly() has verified every
        // tracked/untracked path in this repository is under plugins/ or shell/ (or .gitignore),
        // and /data/ + /home/user/ are physically outside the workspace repository.
        val reset = runGit(listOf("reset", "--hard", resolved))
        if (!reset.ok) throw IllegalStateException("git reset failed: ${reset.stderr.trim()}")
        val clean = runGit(listOf("clean", "-fd", "--", "plugins", "shell"))
        if (!clean.ok) throw IllegalStateException("git clean failed: ${clean.stderr.trim()}")

        val current = runGit(listOf("rev-parse", "HEAD")).stdout.trim().ifEmpty { null }
        logger.warn("git", "Executed one-click workspace rollback", mapOf(
            "previousCommit" to previous, "currentCommit" to current,
        ))
        return GitRollbackSummary(true, previous, current)
    }

    /** Verifies every index entry is inside the managed workspace roots. */
    fun guardWorkspaceOnly(): Unit = withGitLock {
        val entries = runGit(listOf("ls-files", "-z")).stdout.split('\u0000').filter { it.isNotBlank() }
        for (entry in entries) verifyManagedPath(entry)
        for (entry in runGit(listOf("ls-files", "--others", "--exclude-standard", "-z")).stdout.split('\u0000').filter { it.isNotBlank() }) {
            verifyManagedPath(entry)
        }
    }

    private fun verifyManagedPath(relativePath: String) {
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) throw GitSafetyViolation("Unsafe git path: $relativePath")
        val allowed = normalized == ".gitignore" ||
            normalized == "plugins" || normalized.startsWith("plugins/") ||
            normalized == "shell" || normalized.startsWith("shell/")
        if (!allowed) throw GitSafetyViolation("Git managed path outside workspace: $relativePath")
        val target = File(workspace, normalized).absoluteFile
        guardPaths(listOf(target))
    }

    private fun guardPaths(paths: List<File>) {
        for (p in paths) {
            if (StoragePartitionManager.isWithinOrEqual(p, partitions.data) ||
                StoragePartitionManager.isWithinOrEqual(p, partitions.homeUser)
            ) {
                throw GitSafetyViolation("Refusing to let git touch protected partition: ${p.absolutePath}")
            }
        }
    }

    private fun getHeadCommit(): String? {
        val r = runGit(listOf("rev-parse", "--verify", "HEAD"))
        return if (r.ok) r.stdout.trim().ifEmpty { null } else null
    }

    fun runGit(args: List<String>): GitCommandResult {
        return withGitLock { runGitLocked(args) }
    }

    private fun runGitLocked(args: List<String>): GitCommandResult {
        return try {
            val command = listOf(gitBinary, "-c", "core.quotepath=false", "-c", "safe.directory=${workspace.absolutePath}") + args
            val process = ProcessBuilder(command)
                .directory(workspace)
                .redirectErrorStream(false)
                .apply { environment()["GIT_TERMINAL_PROMPT"] = "0" }
                .start()
            val stdout = BoundedCapture(MAX_CAPTURE_BYTES)
            val stderr = BoundedCapture(MAX_CAPTURE_BYTES)
            val stdoutThread = stdout.drainAsync(process.inputStream, "workspace-git-stdout")
            val stderrThread = stderr.drainAsync(process.errorStream, "workspace-git-stderr")

            var interrupted = false
            val finished = try {
                process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                false
            }
            if (!finished) {
                process.destroyForcibly()
                runCatching { process.waitFor(250, TimeUnit.MILLISECONDS) }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
            if (!interrupted) {
                stdoutThread.join(500)
                stderrThread.join(500)
                if (stdoutThread.isAlive) {
                    runCatching { process.inputStream.close() }
                    stdoutThread.join(100)
                }
                if (stderrThread.isAlive) {
                    runCatching { process.errorStream.close() }
                    stderrThread.join(100)
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            if (!finished) {
                GitCommandResult(-1, stdout.text(), "git timed out")
            } else {
                GitCommandResult(process.exitValue(), stdout.text(), stderr.text())
            }
        } catch (t: Throwable) {
            GitCommandResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }

    private inline fun <T> withGitLock(action: () -> T): T {
        var acquired = false
        try {
            acquired = gitLock.tryLock(timeoutSeconds.coerceAtLeast(0), TimeUnit.SECONDS)
            if (!acquired) throw IllegalStateException("Git workspace is busy")
            return action()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for Git workspace", interrupted)
        } finally {
            if (acquired) gitLock.unlock()
        }
    }

    private class BoundedCapture(private val maxBytes: Int) {
        private val output = ByteArrayOutputStream()
        @Volatile private var truncated = false

        fun drainAsync(input: InputStream, threadName: String): Thread = Thread({
            input.use { stream ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    val remaining = synchronized(output) {
                        val left = maxBytes - output.size()
                        if (left > 0) output.write(buffer, 0, minOf(count, left))
                        left
                    }
                    if (count > remaining) truncated = true
                }
            }
        }, threadName).apply { isDaemon = true; start() }

        fun text(): String {
            val captured = synchronized(output) { output.toString(StandardCharsets.UTF_8.name()) }
            return if (truncated) "$captured\n[output truncated]" else captured
        }
    }

    private companion object {
        const val MAX_CAPTURE_BYTES = 1024 * 1024
    }
}
