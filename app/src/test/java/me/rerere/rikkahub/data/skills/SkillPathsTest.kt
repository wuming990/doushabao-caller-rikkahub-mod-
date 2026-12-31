package me.rerere.rikkahub.data.skills

import me.rerere.workspace.deleteRecursivelyNoFollow
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SkillPathsTest {
    @Test
    fun `parse supports CRLF frontmatter`() {
        val content = "---\r\nname: test-skill\r\ndescription: test\r\n---\r\n\r\nbody"

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals("test-skill", frontmatter["name"])
        assertEquals("test", frontmatter["description"])
        assertEquals("body", SkillFrontmatterParser.extractBody(content))
    }

    @Test
    fun `parse supports YAML syntax`() {
        val content = """
            ---
            name: test-skill
            description: |
              A multiline description
              with a colon: supported
            metadata:
              author: tester
            ---
            body
        """.trimIndent()

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals("test-skill", frontmatter["name"])
        assertEquals(
            "A multiline description\nwith a colon: supported\n",
            frontmatter["description"],
        )
    }

    @Test
    fun `parse returns empty frontmatter for malformed YAML`() {
        val content = "---\nname: [invalid\n---\nbody"

        val frontmatter = SkillFrontmatterParser.parse(content)

        assertNull(frontmatter["name"])
        assertEquals("body", SkillFrontmatterParser.extractBody(content))
    }

    @Test
    fun `resolve skill dir rejects traversal and nested names`() {
        val skillsRoot = Files.createTempDirectory("skills-root").toFile()

        try {
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "../upload"))
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "foo/bar"))
            assertNull(SkillPaths.resolveSkillDir(skillsRoot, "foo\\bar"))
            assertNotNull(SkillPaths.resolveSkillDir(skillsRoot, "valid-skill"))
        } finally {
            skillsRoot.deleteRecursively()
        }
    }

    @Test
    fun `resolve skill file rejects sibling prefix escape`() {
        val skillsRoot = Files.createTempDirectory("skills-root").toFile()
        val skillDir = File(skillsRoot, "foo").apply { mkdirs() }
        File(skillsRoot, "foobar").apply { mkdirs() }

        try {
            val safeFile = SkillPaths.resolveSkillFile(skillDir, "notes.md")
            val escapedFile = SkillPaths.resolveSkillFile(skillDir, "../foobar/secret.md")

            assertEquals(File(skillDir, "notes.md").canonicalFile, safeFile)
            assertNull(escapedFile)
        } finally {
            skillsRoot.deleteRecursively()
        }
    }

    @Test fun linkedSkillDoesNotAllowReplacingItsSiblingOrDeletingSiblingFiles() {
        val dir = Files.createTempDirectory("skill-alias-test").toFile()
        val safe = File(dir,"skills/b").apply { mkdirs() }
        val target = File(safe,"SKILL.md").apply { writeText("old") }
        val file = File(safe,"note.txt").apply { writeText("note") }
        Files.createSymbolicLink(File(safe.parentFile,"a").toPath(),safe.toPath())
        Files.createSymbolicLink(File(safe,"alias").toPath(),file.toPath())
        val memory = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val manager = SkillManager(object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
        },memory.allocateInstance(me.rerere.rikkahub.data.datastore.SettingsStore::class.java) as me.rerere.rikkahub.data.datastore.SettingsStore)
        try {
            manager.saveSkillFileBytesAtomically("a",mapOf("SKILL.md" to "new".toByteArray()))
            assertEquals("old",target.readText())
            manager.deleteSkillFile("b","alias")
            assertEquals("note",file.readText())
        } finally { dir.deleteRecursivelyNoFollow() }
    }

}
