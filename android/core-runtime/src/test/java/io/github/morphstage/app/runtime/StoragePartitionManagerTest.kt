package io.github.morphstage.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoragePartitionManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun createsPhysicallySeparatedPartitions() {
        val root = tmp.newFolder("root")
        val pm = StoragePartitionManager(root)
        pm.ensureAllDirectories()
        for (d in listOf(pm.rootfsBase, pm.downloads, pm.workspace, pm.plugins, pm.shell, pm.data, pm.homeUser, pm.diagnostics)) {
            assertTrue("${d.name} must exist", d.isDirectory)
        }
        assertTrue(pm.plugins.absolutePath.startsWith(pm.workspace.absolutePath + File.separator))
        assertTrue(pm.shell.absolutePath.startsWith(pm.workspace.absolutePath + File.separator))
        assertFalse(pm.data.absolutePath.startsWith(pm.workspace.absolutePath))
        assertFalse(pm.homeUser.absolutePath.startsWith(pm.workspace.absolutePath))
        assertFalse(pm.data.absolutePath.startsWith(pm.rootfsBase.absolutePath))
    }

    @Test fun replacingRootfsPreservesDataAndHomeUserAndKeepsPreviousBase() {
        val pm = StoragePartitionManager(tmp.newFolder("root2"))
        pm.ensureAllDirectories()
        File(pm.rootfsBase, "old-marker").writeText("old")
        File(pm.data, "chat.json").writeText("{\"msg\":\"persisted\"}")
        File(pm.homeUser, "oauth.json").writeText("{\"token\":\"secret\"}")

        val staged = File(pm.downloads, "staged-new")
        staged.mkdirs()
        File(staged, "new-marker").writeText("new")
        val result = pm.replaceRootfsBase(staged)

        assertTrue(File(pm.rootfsBase, "new-marker").exists())
        assertTrue(File(pm.rootfsPrev, "old-marker").exists())
        assertEquals("{\"msg\":\"persisted\"}", File(pm.data, "chat.json").readText())
        assertEquals("{\"token\":\"secret\"}", File(pm.homeUser, "oauth.json").readText())
        assertTrue(result.preservedData)
        assertTrue(result.preservedHomeUser)
    }

    @Test fun sensitiveAuthPathsUnderHomeUserAreDetected() {
        val pm = StoragePartitionManager(tmp.newFolder("root3"))
        assertTrue(pm.isSensitiveAuthPath(File(pm.homeUser, ".ssh/id_ed25519")))
        assertTrue(pm.isSensitiveAuthPath(File(pm.homeUser, ".config/claude/oauth.json")))
        assertFalse(pm.isSensitiveAuthPath(File(pm.homeUser, "projects/readme.md")))
        assertFalse(pm.isSensitiveAuthPath(File(pm.data, "chat.json")))
    }

    @Test fun rejectsOverlappingPartitionLayout() {
        // data under workspace must be rejected by construction.
        val bad = StoragePartitionManager(tmp.newFolder("root4"))
        // (No alternate constructor is exposed; assert the invariant helper directly.)
        assertTrue(StoragePartitionManager.isWithinOrEqual(File(bad.workspace, "data"), bad.workspace))
        assertFalse(StoragePartitionManager.isWithinOrEqual(bad.data, bad.workspace))
    }

    @Test fun deleteRecursivelyRemovesDanglingSymlinkAndNeverFollowsDirectorySymlink() {
        val dir = tmp.newFolder("del-symlink-dir")
        val outside = tmp.newFolder("outside-protected-data")
        val protectedFile = File(outside, "keep.txt").apply { writeText("precious") }
        File(dir, "normal.txt").writeText("bye")
        java.nio.file.Files.createSymbolicLink(File(dir, "link-to-outside").toPath(), outside.toPath())
        java.nio.file.Files.createSymbolicLink(
            File(dir, "dangling-link").toPath(),
            File(tmp.root, "nonexistent-target").toPath(),
        )

        StoragePartitionManager.deleteRecursively(dir)

        assertFalse(java.nio.file.Files.exists(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue("deleteRecursively must never follow symlink into outside dir", protectedFile.exists())
        assertEquals("precious", protectedFile.readText())
    }
}
