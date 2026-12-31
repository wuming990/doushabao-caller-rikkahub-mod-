package me.rerere.workspace

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceCleanupIsolationTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun linkedWorkspaceRootIsNotFollowedDuringStartup() {
        val targets = files.newFolder("outside")
        val photo = File(targets, "tmp/keep").apply { parentFile!!.mkdirs(); writeText("test") }
        val base = files.newFolder("work")
        Files.createSymbolicLink(File(base, "demo").toPath(), targets.toPath())
        WorkspaceManager(base).cleanupAllTempDirs()
        assertTrue(photo.isFile)
    }

    @Test fun linkedLinuxParentIsSkippedEvenWhenTmpIsReal() {
        val targets = files.newFolder("outside")
        val photo = File(targets, "tmp/keep").apply { parentFile!!.mkdirs(); writeText("test") }
        val parent = files.newFolder("work")
        val base = File(parent, "demo").apply { mkdir() }
        Files.createSymbolicLink(File(base, "linux").toPath(), targets.toPath())
        WorkspaceManager(parent).cleanupAllTempDirs()
        assertTrue(photo.isFile)
    }
    @Test fun deletingAnInternalAliasNeverRemovesTheTarget() {
        val root = files.newFolder("storage")
        val actual = File(root, "original").apply { mkdir() }
        val data = File(actual, "keep.txt").apply { writeText("safe") }
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), actual.toPath())
        assertTrue(WorkspaceFileSystem().delete(root, "alias", true))
        assertTrue(data.isFile)
        assertFalse(Files.isSymbolicLink(alias.toPath()))
    }
    @Test fun movingOverALinkDoesNotOverwriteTheOtherDirectory() {
        val root = files.newFolder("storage")
        val actual = File(root, "original").apply { mkdir() }
        val data = File(actual, "keep.txt").apply { writeText("safe") }
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), actual.toPath())
        File(root,"new").writeText("new")
        WorkspaceFileSystem().move(root, "new", "alias", true)
        assertTrue(data.isFile)
        assertFalse(Files.isSymbolicLink(alias.toPath()))
        assertEquals("new",alias.readText())
    }
    @Test fun normalizedWorkspaceRootIsNeverAChild() {
        val root = files.newFolder("storage")
        val data = File(root, "keep.txt").apply { writeText("safe") }
        runCatching { WorkspaceFileSystem().delete(root, "./", true) }
        assertTrue(data.isFile)
    }

    @Test fun linkedParentDoesNotMakeExternalFilesWorkspaceChildren() {
        val root = files.newFolder("workspace")
        val real = files.newFolder("outside")
        val data = File(real, "files/keep").apply { parentFile!!.mkdirs(); writeText("safe") }
        Files.createSymbolicLink(File(root,"alias").toPath(), real.toPath())
        runCatching { WorkspaceManager(root).deleteFile("alias", "keep", true) }
        assertTrue(data.isFile)
    }
    @Test fun exactFileNameNotTrimmedOrSplitAtBackslash() {
        val root = files.newFolder("storage")
        for ((name,other) in listOf("x " to "x", "a\\b" to "a/b")) {
            val sibling = File(root,other).apply { parentFile!!.mkdirs(); writeText("safe") }
            val entry = File(root,name).apply { writeText("target") }
            assertTrue(WorkspaceFileSystem().delete(root, name, true))
            assertTrue(sibling.isFile)
            assertFalse(entry.exists())
        }
    }

    @Test fun rootfsInstallCannotCleanThroughALinkedTempParent() {
        val base = files.newFolder("work")
        val location = File(base,"demo").apply { mkdir() }
        val real = files.newFolder("outside")
        val data = File(real, "rootfs-staging/photo").apply { parentFile!!.mkdirs(); writeText("safe") }
        Files.createSymbolicLink(File(location,"tmp").toPath(), real.toPath())
        val installer = RootfsInstaller(WorkspaceManager(base))
        assertTrue(runCatching { installer.install("demo", "invalid://local/no-network.tar.gz") }.isFailure)
        assertTrue(data.isFile)
    }

}
