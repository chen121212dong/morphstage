package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceGitManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun setup(): Triple<StoragePartitionManager, DiagnosticsLogger, WorkspaceGitManager> {
        val pm = StoragePartitionManager(tmp.newFolder("root"))
        pm.ensureAllDirectories()
        val logger = DiagnosticsLogger(pm.diagnostics)
        return Triple(pm, logger, WorkspaceGitManager(pm, logger))
    }

    @Test fun autoCommitAndRollbackRestoreManagedWorkspace() {
        val (pm, _, git) = setup()
        git.ensureInitialized()
        val plugin = File(pm.plugins, "demo/plugin.js").apply { parentFile!!.mkdirs(); writeText("v1") }
        val shell = File(pm.shell, "index.html").apply { parentFile!!.mkdirs(); writeText("<h1>v1</h1>") }
        val first = git.autoCommit("snapshot v1")
        assertTrue(first.committed)

        plugin.writeText("v2-broken")
        shell.writeText("<h1>v2</h1>")
        File(pm.plugins, "untracked.js").writeText("new file")
        git.autoCommit("snapshot v2")

        val rollback = git.rollback()
        assertTrue(rollback.rolledBack)
        assertEquals("v1", plugin.readText())
        assertEquals("<h1>v1</h1>", shell.readText())
        assertFalse(File(pm.plugins, "untracked.js").exists())
        assertEquals(first.hash, rollback.currentCommit)
    }

    @Test fun rollbackNeverTouchesDataOrHomeUser() {
        val (pm, _, git) = setup()
        git.ensureInitialized()
        File(pm.plugins, "p.js").writeText("v1")
        git.autoCommit("v1")
        val chat = File(pm.data, "chat.json").apply { writeText("{\"messages\":[1,2,3]}") }
        val save = File(pm.data, "games/save.dat").apply { parentFile!!.mkdirs(); writeText("save") }
        val oauth = File(pm.homeUser, ".config/claude/oauth.json").apply { parentFile!!.mkdirs(); writeText("{\"refresh\":\"secret\"}") }
        val npmrc = File(pm.homeUser, ".npmrc").apply { writeText("//registry/:_authToken=secret") }
        File(pm.plugins, "p.js").writeText("v2")
        git.autoCommit("v2")

        git.rollback()

        assertEquals("{\"messages\":[1,2,3]}", chat.readText())
        assertEquals("save", save.readText())
        assertEquals("{\"refresh\":\"secret\"}", oauth.readText())
        assertEquals("//registry/:_authToken=secret", npmrc.readText())
        assertEquals("v1", File(pm.plugins, "p.js").readText())
    }

    @Test fun gitStatusReportsChangedFilesAndCleanAfterCommit() {
        val (pm, _, git) = setup()
        git.ensureInitialized()
        File(pm.shell, "app.js").writeText("console.log(1)")
        val dirty = git.status()
        assertFalse(dirty.clean)
        assertTrue(dirty.changedFiles.any { it.contains("app.js") })
        git.autoCommit("add app")
        assertTrue(git.status().clean)
    }

    @Test fun gitStatusTreatsTrackedModificationAndStagedChangeAsDirty() {
        val (pm, _, git) = setup()
        git.ensureInitialized()
        File(pm.plugins, "a.js").writeText("v1")
        File(pm.plugins, "b.js").writeText("v1")
        File(pm.shell, "c.js").writeText("v1")
        git.autoCommit("v1")

        File(pm.plugins, "a.js").writeText("v2")
        assertFalse("unstaged tracked modification must be dirty", git.status().clean)
        git.autoCommit("v2")
        assertTrue(git.status().clean)

        File(pm.plugins, "b.js").writeText("v2")
        assertEquals(0, git.runGit(listOf("add", "--", "plugins/b.js")).exitCode)
        assertFalse("staged tracked modification must be dirty", git.status().clean)
        git.autoCommit("v3")
        assertTrue(git.status().clean)

        File(pm.shell, "c.js").delete()
        assertFalse("tracked deletion must be dirty", git.status().clean)
    }

    @Test fun guardRejectsPathsOutsideManagedWorkspace() {
        val (pm, _, git) = setup()
        git.ensureInitialized()
        File(pm.plugins, "ok.js").writeText("ok")
        git.autoCommit("add")
        val top = File(git.runGit(listOf("rev-parse", "--show-toplevel")).stdout.trim())
        assertEquals(pm.workspace.absolutePath, top.absolutePath)
        assertFalse(StoragePartitionManager.isWithinOrEqual(pm.data, top))
        assertFalse(StoragePartitionManager.isWithinOrEqual(pm.homeUser, top))
        // A path escaping the managed roots is rejected by the safety gate.
        val bad = File(top, "../data/chat.json")
        assertFalse(StoragePartitionManager.isWithinOrEqual(bad, pm.plugins))
        assertFalse(StoragePartitionManager.isWithinOrEqual(bad, pm.shell))
    }

    @Test fun runGitDrainsBothPipesAndHonorsDeadline() {
        val (pm, logger, _) = setup()
        val noisyGit = File(tmp.root, "noisy-git.sh").apply {
            writeText("#!/bin/sh\nhead -c 2097152 /dev/zero >&2\n")
            setExecutable(true)
        }
        val noisy = WorkspaceGitManager(pm, logger, gitBinary = noisyGit.absolutePath, timeoutSeconds = 2)
            .runGit(emptyList())
        assertTrue("large stderr must be drained without blocking stdout collection", noisy.ok)
        assertTrue("captured output must be bounded", noisy.stderr.contains("output truncated"))

        val slowGit = File(tmp.root, "slow-git.sh").apply {
            writeText("#!/bin/sh\nsleep 5\n")
            setExecutable(true)
        }
        val timed = WorkspaceGitManager(pm, logger, gitBinary = slowGit.absolutePath, timeoutSeconds = 1)
            .runGit(emptyList())
        assertEquals(-1, timed.exitCode)
        assertEquals("git timed out", timed.stderr)
    }
}
