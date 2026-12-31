package me.rerere.rikkahub.data.acp

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AcpProfilesTest {
    private val dir=Files.createTempDirectory("acp-profiles").toFile().canonicalFile
    private val profiles=AcpProfiles(dir)
    private val root=dir.resolve("linux").apply {mkdir()}
    @Test fun emptyStatusDoesNotCreateAnAccount() {
        assertNull(profiles.active());assertFalse(dir.resolve("profiles").exists())
    }
    @Test fun previousUuidIsRecognizedWithoutRewriting() {
        val id="336801ed-4a0b-44ce-a702-18def331e330"
        val home=dir.resolve("profiles/$id/home").apply {mkdirs()};val active=dir.resolve("active-profile");active.writeText(id)
        assertEquals(home.parentFile,profiles.active());assertEquals(id,active.readText())
    }
    @Test fun newSettingsAndHomeAreSeparate() {
        val a=profiles.prepare();val b=profiles.prepare(); assertNotEquals(a,b)
        assertEquals(acpAgentSettings(),a.resolve("home/.gemini/antigravity-cli/settings.json").readText())
        assertNull(profiles.active())
    }
    @Test fun restartKeepsTheSelectedProfile() {
        val a=profiles.prepare(); profiles.activate(a);assertEquals(a,AcpProfiles(dir).active())
        profiles.detach();assertNull(AcpProfiles(dir).active());assertTrue(a.isDirectory)
    }
    @Test fun wrongProfilePathCannotBecomeActive() {
        val real=profiles.prepare();profiles.activate(real)
        assertThrows(IllegalStateException::class.java){profiles.activate(dir)}
        assertEquals(real,profiles.active())
    }
    @Test fun redirectedMarkerIsNotFollowed() {
        val elsewhere=dir.resolve("other").apply { writeText("signed-out") }
        Files.createSymbolicLink(dir.resolve("active-profile").toPath(),elsewhere.toPath())
        assertThrows(IllegalStateException::class.java){profiles.active()}
    }
    @Test fun redirectedProfilesAreRejectedBeforeCreation() {
        val other=dir.resolve("other").apply {mkdir()}
        Files.createSymbolicLink(dir.resolve("profiles").toPath(),other.toPath())
        assertThrows(IllegalStateException::class.java){profiles.prepare()}
        assertTrue(other.list()!!.isEmpty())
    }
    @Test fun oldComponentStillSelectedBeforeUpgrade() {
        val old=root.resolve("agy").apply {writeText("old")}; root.resolve("partial").writeText("bad")
        assertEquals(old,acpProgram(root))
    }
    @Test fun changedArchiveNeverReplacesOldExecutableOrAccount() {
        val a=profiles.prepare(); profiles.activate(a);val old=root.resolve("agy").apply {writeText("old")}
        val next=dir.resolve(ACP_CLI_FILE).apply {writeText("invalid")}
        assertThrows(IllegalStateException::class.java){activateAcpUpdate(root,next)}
        assertEquals(old,acpProgram(root));assertEquals("old",old.readText());assertEquals(a,profiles.active())
    }
    @Test fun linkedUpdateIsRejectedRatherThanExecuted() {
        root.resolve("agy").writeText("old");val elsewhere=dir.resolve("test").apply {writeText("other")}
        Files.createSymbolicLink(root.resolve(ACP_CLI_FILE).toPath(),elsewhere.toPath())
        assertThrows(IllegalStateException::class.java){verifyAgy(acpProgram(root))}
    }
}
