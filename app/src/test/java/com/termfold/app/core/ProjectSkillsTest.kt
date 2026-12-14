package com.termfold.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectSkillsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rootfs(): File = temp.newFolder("rootfs").also {
        File(it, "root").mkdirs()
    }

    private fun skillMarkdown(
        name: String,
        description: String,
        heading: String = name,
        body: String = "Do the thing.",
    ) = """
        ---
        name: $name
        description: $description
        ---
        # $heading

        $body
    """.trimIndent()

    @Test
    fun `migrates the old flat markdown library without losing edits`() {
        val rootfs = rootfs()
        val dir = ProjectSkills.skillsDir(rootfs)
        File(dir, "old-skill.md").writeText("# My Old Skill\n\nKeep this body.\n")
        File(dir, ".manifest.json").writeText(
            """
            {"version":1,"skills":[{"file":"old-skill.md","title":"Old Skill","description":"Imported before packages","enabled":false}]}
            """.trimIndent(),
        )

        ProjectSkills.migrate(rootfs)

        assertFalse(File(dir, "old-skill.md").exists())
        val migrated = File(dir, "old-skill/SKILL.md")
        assertTrue(migrated.isFile)
        assertTrue(migrated.readText().contains("Keep this body."))
        val loaded = ProjectSkills.load(rootfs).single()
        assertEquals("old-skill", loaded.name)
        assertEquals("My Old Skill", loaded.title)
        assertFalse(loaded.enabled)
    }

    @Test
    fun `installs a whole directory with frontmatter and companion files`() {
        val rootfs = rootfs()
        val installed = ProjectSkills.installPackage(
            rootfs = rootfs,
            dirName = "PDF Tools",
            files = mapOf(
                "SKILL.md" to skillMarkdown("pdf-tools", "Fill and inspect PDF forms.").toByteArray(),
                "scripts/fill.sh" to "#!/bin/sh\necho fill\n".toByteArray(),
                "references/forms.md" to "Form notes".toByteArray(),
            ),
            source = SkillSource(repo = "acme/skills", path = "skills/pdf-tools", stars = 1200),
        )

        assertEquals("pdf-tools", installed.name)
        assertEquals("pdf-tools", installed.title)
        assertEquals("Fill and inspect PDF forms.", installed.description)
        assertEquals("acme/skills", installed.repo)
        assertTrue(File(ProjectSkills.skillsDir(rootfs), "pdf-tools/scripts/fill.sh").isFile)
        assertTrue(File(ProjectSkills.skillsDir(rootfs), "pdf-tools/references/forms.md").isFile)

        val loaded = ProjectSkills.load(rootfs).single()
        assertEquals(installed.name, loaded.name)
        assertEquals(1200, loaded.stars)
        assertTrue(loaded.body.contains("name: pdf-tools"))
    }

    @Test
    fun `toggle and uninstall remove the package`() {
        val rootfs = rootfs()
        ProjectSkills.installPackage(
            rootfs,
            "room-db",
            mapOf("SKILL.md" to "# Room\n\nUse DAOs.".toByteArray()),
        )

        ProjectSkills.setEnabled(rootfs, "room-db", false)
        assertFalse(ProjectSkills.load(rootfs).single().enabled)

        ProjectSkills.setEnabled(rootfs, "room-db", true)
        assertTrue(ProjectSkills.load(rootfs).single().enabled)

        ProjectSkills.delete(rootfs, "room-db")
        assertTrue(ProjectSkills.load(rootfs).isEmpty())
        assertFalse(File(ProjectSkills.skillsDir(rootfs), "room-db").exists())
    }

    @Test
    fun `sync copies packages into all three agent directories`() {
        val rootfs = rootfs()
        val project = temp.newFolder("project")
        File(project, "AGENTS.md").writeText("# My instructions\n\nDo not delete this line.\n")
        ProjectSkills.installPackage(
            rootfs,
            "review",
            mapOf(
                "SKILL.md" to skillMarkdown("review", "Review pull requests.").toByteArray(),
                "checklist.md" to "- tests\n- docs\n".toByteArray(),
            ),
        )
        ProjectSkills.installPackage(
            rootfs,
            "quiet",
            mapOf("SKILL.md" to skillMarkdown("quiet", "Should not be copied.").toByteArray()),
        )
        ProjectSkills.setEnabled(rootfs, "quiet", false)

        val count = ProjectSkills.syncProject(project, rootfs)

        assertEquals(1, count)
        ProjectSkills.PROJECT_TARGETS.forEach { target ->
            assertTrue(File(project, "$target/review/SKILL.md").isFile)
            assertTrue(File(project, "$target/review/checklist.md").isFile)
            assertFalse(File(project, "$target/quiet").exists())
        }
        val agents = File(project, "AGENTS.md").readText()
        assertTrue(agents.contains("Do not delete this line."))
        assertTrue(agents.contains("<!-- shellforge-skills:start -->"))
        assertTrue(agents.contains("Review pull requests."))
        assertFalse(agents.contains("Should not be copied."))

        // Disabling the package later removes its copies on the next sync.
        ProjectSkills.setEnabled(rootfs, "review", false)
        ProjectSkills.syncProject(project, rootfs)
        ProjectSkills.PROJECT_TARGETS.forEach { target ->
            assertFalse(File(project, "$target/review").exists())
        }
        assertFalse(File(project, "AGENTS.md").readText().contains("Review pull requests."))
        assertTrue(File(project, "AGENTS.md").readText().contains("Do not delete this line."))
    }

    @Test
    fun `importMarkdown derives a title and keeps a unique directory`() {
        val rootfs = rootfs()

        val imported = ProjectSkills.importMarkdown(
            rootfs,
            "github-skill.md",
            "# GitHub Reviews\n\nHow to review a pull request.\n",
        )

        assertEquals("github-skill", imported.name)
        assertEquals("GitHub Reviews", imported.title)
        assertEquals("How to review a pull request.", imported.description)

        val again = ProjectSkills.importMarkdown(rootfs, "github-skill.md", "# Another\n")
        assertEquals("github-skill-2", again.name)
    }

    @Test
    fun `syncAll reports every project it touched`() {
        val rootfs = rootfs()
        ProjectSkills.installPackage(
            rootfs,
            "universal",
            mapOf("SKILL.md" to skillMarkdown("universal", "Works everywhere.").toByteArray()),
        )
        val projects = listOf(temp.newFolder("a"), temp.newFolder("b"))

        assertEquals(2, ProjectSkills.syncAll(projects, rootfs))
        assertTrue(File(projects[0], ".agents/skills/universal/SKILL.md").isFile)
        assertTrue(File(projects[1], "AGENTS.md").isFile)
        assertTrue(File(projects[1], ".claude/skills/universal/SKILL.md").isFile)
    }
}
