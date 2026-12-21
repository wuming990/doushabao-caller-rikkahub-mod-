package me.rerere.rikkahub.data.acp

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AcpInstallPathTest {
    private val dir = Files.createTempDirectory("acp-layout").toFile().canonicalFile
    private val expected = "hello".toByteArray()
    private val digest = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
    private fun link(file: File, target: File) = Files.createSymbolicLink(file.toPath(), target.toPath()).toFile()
    private fun verify(file: File) = checkAcpProgram(file, expected.size.toLong(), digest)

    @Test fun trustedSystemAliasResolvesToOriginalInstallForEveryLaunchDirectory() {
        val app = dir.resolve("data-data").apply { mkdir() }
        val noBackup = app.resolve("no_backup").apply { mkdir() }
        val alias = link(dir.resolve("data-user-0"), app).resolve("no_backup")
        val real = noBackup.resolve("antigravity-acp/runtime-1.6.0")
        val launch = acpRuntimeBase(alias)
        assertEquals(real, launch)
        listOf("linux/projects/account", "profiles/id/home", "profiles/id/temp-account").forEach {
            real.resolve(it).mkdirs()
            assertEquals(real.resolve(it).canonicalFile, launch.resolve(it).absoluteFile)
        }
        real.resolve("linux/agy").writeBytes(expected)
        verify(launch.resolve("linux/agy"))
        assertEquals(real, acpRuntimeBase(noBackup))
    }

    @Test fun directDirectoryMappingDoesNotCreateOrReplaceAnInstallation() {
        val install = acpRuntimeBase(dir)
        assertEquals(dir.resolve("antigravity-acp/runtime-1.6.0"), install)
        assertFalse(install.exists())
    }

    @Test fun redirectInsideTheAppIsNotAPlatformAlias() {
        val other = dir.resolve("unexpected").apply { mkdir() }
        link(dir.resolve("antigravity-acp"), other)
        val program = acpRuntimeBase(dir).resolve("linux/agy")
        program.parentFile!!.mkdirs(); program.writeBytes(expected)
        assertThrows(IllegalStateException::class.java) { verify(program) }
        assertThrows(IllegalStateException::class.java) { checkAcpLocation(acpRuntimeBase(dir)) }
    }

    @Test fun aliasBelowTheSystemAppRootCannotRedirectTheBackupFolder() {
        val other = dir.resolve("elsewhere").apply { mkdir() }
        val privateRoot = link(dir.resolve("no_backup"), other)
        assertThrows(IllegalStateException::class.java) { checkAcpLocation(acpRuntimeBase(privateRoot)) }
    }

    @Test fun componentLinkEvenWithTheCorrectContentsIsRejected() {
        val target = dir.resolve("original").apply { writeBytes(expected) }
        val program = link(dir.resolve("agy"), target)
        assertThrows(IllegalStateException::class.java) { verify(program) }
    }

    @Test fun sameLengthTamperingIsStillRejected() {
        val file = dir.resolve("agy").apply { writeText("hello") }; verify(file)
        file.writeText("hallo")
        assertThrows(IllegalStateException::class.java) { verify(file) }
    }

    @Test fun missingAndShortAndInvalidContentAreDistinctWithoutPrivatePaths() {
        val file = dir.resolve("agy")
        fun reason(): String = assertThrows(IllegalStateException::class.java) { verify(file) }.message!!
        val missing = reason(); file.writeText("x"); val short = reason(); file.writeText("wrong")
        val reasons = setOf(missing, short, reason())
        assertEquals(3, reasons.size)
        assertTrue(reasons.none { it.contains(dir.path) })
    }
}
