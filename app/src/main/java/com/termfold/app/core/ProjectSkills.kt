package com.termfold.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One installed skill package.
 *
 * `~/.shellforge/skills/<name>/SKILL.md` is the source of truth, together with any files that sit
 * beside it. The manifest only stores what cannot be read from the package itself: the global
 * toggle and where the package came from.
 */
data class ProjectSkill(
    /** Directory name under `~/.shellforge/skills/`; stable and unique. */
    val name: String,
    val title: String,
    val description: String,
    /** Full SKILL.md, including frontmatter, exactly as installed. */
    val body: String,
    val enabled: Boolean = true,
    val repo: String = "",
    val sourcePath: String = "",
    val sourceUrl: String = "",
    val stars: Int = 0,
    val author: String = "",
    val updated: String = "",
) {
    /** Guest path of the skill file, used in AGENTS.md and previews. */
    val guestPath: String get() = "$ProjectSkills.GUEST_DIR/$name/SKILL.md"
}

/** Where an installed package came from; empty for a local import. */
data class SkillSource(
    val repo: String = "",
    val path: String = "",
    val url: String = "",
    val stars: Int = 0,
    val author: String = "",
    val updated: String = "",
)

/** Title and description extracted from SKILL.md frontmatter or its first lines. */
data class ParsedSkill(
    val title: String,
    val description: String,
)

/**
 * The global skills library, in the directory-package format every agent already understands.
 *
 * Enabled packages are copied into each project's `.agents/skills/`, `.opencode/skills/` and
 * `.claude/skills/` directories and listed in a managed section of `AGENTS.md`. A per-target
 * manifest records what ShellForge copied, so disabling or uninstalling a skill removes its
 * copies without touching anything the user wrote.
 */
object ProjectSkills {

    const val GUEST_DIR = "/root/.shellforge/skills"
    const val SKILL_FILE = "SKILL.md"

    private const val MANIFEST = ".manifest.json"
    private const val MANAGED = ".shellforge-managed.json"
    private const val AGENTS_START = "<!-- shellforge-skills:start -->"
    private const val AGENTS_END = "<!-- shellforge-skills:end -->"

    /** Every directory an agent reads. The first one is also the canonical project copy. */
    val PROJECT_TARGETS = listOf(".agents/skills", ".opencode/skills", ".claude/skills")

    fun skillsDir(rootfs: File): File = File(rootfs, GUEST_DIR.trimStart('/')).apply { mkdirs() }

    /** Migrates the old flat `.md` library in place; safe to call on every load. */
    fun migrate(rootfs: File) {
        val dir = skillsDir(rootfs)
        val manifestFile = File(dir, MANIFEST)
        val legacy = readLegacyManifest(manifestFile)
        val flat = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) }
            .orEmpty()
        val manifestIsV2 = runCatching {
            val root = JSONObject(manifestFile.readText())
            root.optInt("version", 1) >= 2 && !root.has("legacy")
        }.getOrDefault(false)
        if (flat.isEmpty() && manifestIsV2) return

        val metas = readManifest(dir).associateBy { it.dir }.toMutableMap()
        flat.forEach { file ->
            val base = sanitizeDirName(file.nameWithoutExtension)
            val name = uniqueDirName(dir, base)
            val target = File(dir, name).apply { mkdirs() }
            val body = runCatching { file.readText() }.getOrDefault("")
            val parsed = parseSkill(body, name)
            file.copyTo(File(target, SKILL_FILE), overwrite = true)
            file.delete()
            val old = legacy.firstOrNull {
                it.dir == file.name || it.dir == base || it.dir == file.nameWithoutExtension
            }
            metas[name] = Meta(
                dir = name,
                title = old?.title?.takeIf { it.isNotBlank() } ?: parsed.title,
                description = old?.description?.takeIf { it.isNotBlank() } ?: parsed.description,
                enabled = old?.enabled ?: true,
            )
        }
        writeManifest(dir, metas.values.toList())
    }

    /** Reads every installed package and registers directories added from a shell. */
    fun load(rootfs: File): List<ProjectSkill> {
        val dir = skillsDir(rootfs)
        migrate(rootfs)
        val metas = readManifest(dir).associateBy { it.dir }.toMutableMap()
        var changed = false
        val packageDirs = dir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()

        packageDirs.forEach { packageDir ->
            val file = File(packageDir, SKILL_FILE)
            if (!file.isFile) return@forEach
            val text = runCatching { file.readText() }.getOrDefault("")
            val parsed = parseSkill(text, packageDir.name)
            val current = metas[packageDir.name]
            if (current == null) {
                metas[packageDir.name] = Meta(
                    dir = packageDir.name,
                    title = parsed.title,
                    description = parsed.description,
                    enabled = true,
                )
                changed = true
            } else if (current.title.isBlank() || current.description.isBlank()) {
                metas[packageDir.name] = current.copy(
                    title = current.title.ifBlank { parsed.title },
                    description = current.description.ifBlank { parsed.description },
                )
                changed = true
            }
        }
        val existing = packageDirs.map { it.name }.toSet()
        if (metas.keys.any { it !in existing }) {
            metas.keys.filter { it !in existing }.forEach { metas.remove(it) }
            changed = true
        }
        if (changed) writeManifest(dir, metas.values.toList())

        return packageDirs.mapNotNull { packageDir ->
            val file = File(packageDir, SKILL_FILE)
            if (!file.isFile) return@mapNotNull null
            val text = runCatching { file.readText() }.getOrDefault("")
            val parsed = parseSkill(text, packageDir.name)
            val meta = metas[packageDir.name]
            ProjectSkill(
                name = packageDir.name,
                title = parsed.title.ifBlank { meta?.title ?: packageDir.name },
                description = parsed.description.ifBlank { meta?.description.orEmpty() },
                body = text,
                enabled = meta?.enabled ?: true,
                repo = meta?.repo.orEmpty(),
                sourcePath = meta?.sourcePath.orEmpty(),
                sourceUrl = meta?.sourceUrl.orEmpty(),
                stars = meta?.stars ?: 0,
                author = meta?.author.orEmpty(),
                updated = meta?.updated.orEmpty(),
            )
        }.sortedBy { it.title.lowercase() }
    }

    /** Installs a package from bytes; returns the package that is now on disk. */
    fun installPackage(
        rootfs: File,
        dirName: String,
        files: Map<String, ByteArray>,
        source: SkillSource = SkillSource(),
        replaceName: String? = null,
    ): ProjectSkill {
        require(files.keys.any { it == SKILL_FILE }) { "The package has no SKILL.md" }
        require(files[SKILL_FILE]?.isNotEmpty() == true) { "SKILL.md is empty" }
        val dir = skillsDir(rootfs)
        val name = replaceName ?: uniqueDirName(dir, sanitizeDirName(dirName))
        val target = File(dir, name)
        val temp = File(dir, ".install-${System.nanoTime()}")
        temp.mkdirs()
        try {
            files.forEach { (rawPath, bytes) ->
                val relative = safeRelative(rawPath) ?: return@forEach
                val out = File(temp, relative)
                require(out.canonicalPath.startsWith(temp.canonicalPath + File.separator)) {
                    "Unsafe file path: $rawPath"
                }
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
            require(File(temp, SKILL_FILE).isFile) { "The package has no SKILL.md" }
            if (target.exists()) target.deleteRecursively()
            if (!temp.renameTo(target)) {
                copyDirectory(temp, target)
                temp.deleteRecursively()
            }
        } catch (error: Throwable) {
            temp.deleteRecursively()
            throw error
        }
        val text = File(target, SKILL_FILE).readText()
        val parsed = parseSkill(text, name)
        val previousEnabled = readManifest(dir).firstOrNull { it.dir == name }?.enabled ?: true
        val meta = Meta(
            dir = name,
            title = parsed.title,
            description = parsed.description,
            enabled = previousEnabled,
            repo = source.repo,
            sourcePath = source.path,
            sourceUrl = source.url,
            stars = source.stars,
            author = source.author,
            updated = source.updated,
        )
        writeManifest(dir, readManifest(dir).filterNot { it.dir == name } + meta)
        return ProjectSkill(
            name = name,
            title = meta.title,
            description = meta.description,
            body = text,
            enabled = meta.enabled,
            repo = meta.repo,
            sourcePath = meta.sourcePath,
            sourceUrl = meta.sourceUrl,
            stars = meta.stars,
            author = meta.author,
            updated = meta.updated,
        )
    }

    /** Imports a single Markdown file as a directory package. */
    fun importMarkdown(rootfs: File, nameHint: String, markdown: String): ProjectSkill {
        val hint = nameHint.substringAfterLast('/').substringAfterLast('\\')
            .removeSuffix(".md").removeSuffix(".markdown")
            .ifBlank { parseSkill(markdown, "skill").title }
        return installPackage(
            rootfs = rootfs,
            dirName = hint,
            files = mapOf(SKILL_FILE to markdown.toByteArray()),
        )
    }

    fun setEnabled(rootfs: File, name: String, enabled: Boolean) {
        val dir = skillsDir(rootfs)
        val metas = readManifest(dir).map {
            if (it.dir == name) it.copy(enabled = enabled) else it
        }
        writeManifest(dir, metas)
    }

    fun delete(rootfs: File, name: String) {
        val dir = skillsDir(rootfs)
        File(dir, name).deleteRecursively()
        writeManifest(dir, readManifest(dir).filterNot { it.dir == name })
    }

    /** Copies enabled packages into [project] and refreshes the managed AGENTS.md section. */
    fun syncProject(project: File, rootfs: File): Int =
        syncProject(project, load(rootfs).filter { it.enabled }, rootfs)

    /** Syncs every project and returns how many projects were updated. */
    fun syncAll(projects: List<File>, rootfs: File): Int {
        val skills = load(rootfs).filter { it.enabled }
        return projects.count { project ->
            project.isDirectory && syncProject(project, skills, rootfs) >= 0
        }
    }

    private fun syncProject(project: File, skills: List<ProjectSkill>, rootfs: File): Int {
        if (!project.isDirectory) return 0
        val sourceRoot = skillsDir(rootfs)
        PROJECT_TARGETS.forEach { relative ->
            val target = File(project, relative).apply { mkdirs() }
            val managedFile = File(target, MANAGED)
            val previous = readManaged(managedFile)
            val current = skills.map { it.name }.toSet()
            previous.filterNot { it in current }.forEach { old ->
                // Old versions copied flat files; remove those as well as directory packages.
                File(target, old).delete()
                File(target, old).deleteRecursively()
            }
            skills.forEach { skill ->
                val source = File(sourceRoot, skill.name)
                if (source.isDirectory) syncDirectory(source, File(target, skill.name))
            }
            writeManaged(managedFile, current.sorted())
        }
        updateAgentsFile(project, skills)
        return skills.size
    }

    private fun syncDirectory(source: File, target: File) {
        target.mkdirs()
        val sourceFiles = source.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(source).invariantSeparatorsPath to it }
            .toMap()
        val targetFiles = target.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(target).invariantSeparatorsPath to it }
            .toMap()
        targetFiles.keys.filter { it !in sourceFiles }.forEach { stale ->
            File(target, stale).delete()
        }
        sourceFiles.forEach { (relative, file) ->
            val out = File(target, relative)
            val bytes = file.readBytes()
            if (!out.isFile || !out.readBytes().contentEquals(bytes)) {
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
        }
        // Remove empty directories left behind by a removed file.
        target.walkBottomUp()
            .filter { it.isDirectory && it != target && it.listFiles().orEmpty().isEmpty() }
            .forEach { it.delete() }
    }

    private fun updateAgentsFile(project: File, skills: List<ProjectSkill>) {
        val file = File(project, "AGENTS.md")
        val current = if (file.isFile) file.readText() else ""
        val section = if (skills.isEmpty()) {
            ""
        } else {
            buildString {
                append(AGENTS_START).append('\n')
                append("## AKN Foundry project skills\n\n")
                append("Reusable agent skills managed by AKN Foundry. Edit them in Settings > Skills Marketplace.\n\n")
                skills.forEach { skill ->
                    append("- **").append(skill.title).append("**")
                    if (skill.description.isNotBlank()) append(" — ").append(skill.description)
                    append(" (`").append(PROJECT_TARGETS.first()).append('/')
                        .append(skill.name).append('/').append(SKILL_FILE).append("`)\n")
                }
                append(AGENTS_END)
            }
        }
        val updated = when {
            current.contains(AGENTS_START) && current.contains(AGENTS_END) -> {
                val before = current.substringBefore(AGENTS_START).trimEnd()
                val after = current.substringAfter(AGENTS_END).trimStart()
                buildString {
                    if (before.isNotEmpty()) append(before).append("\n\n")
                    if (section.isNotEmpty()) append(section).append('\n')
                    if (after.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(after)
                    }
                }
            }
            section.isEmpty() -> current
            current.isBlank() -> section + "\n"
            else -> current.trimEnd() + "\n\n" + section + "\n"
        }
        writeIfChanged(file, updated)
    }

    // ---- names and parsing ------------------------------------------------------------------

    /** Reads YAML-ish frontmatter without pulling in a YAML parser. */
    fun parseSkill(markdown: String, nameHint: String): ParsedSkill {
        val lines = markdown.lines()
        val front = LinkedHashMap<String, String>()
        var bodyStart = 0
        if (lines.firstOrNull()?.trim() == "---") {
            var index = 1
            while (index < lines.size) {
                val line = lines[index]
                if (line.trim() == "---") {
                    bodyStart = index + 1
                    break
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim().trim('"', '\'')
                    if (key.isNotEmpty() && value.isNotEmpty()) front[key] = value
                }
                index++
            }
        }
        val title = front["name"]?.takeIf { it.isNotBlank() }
            ?: lines.drop(bodyStart).firstOrNull { it.trimStart().startsWith("# ") }
                ?.trimStart()?.removePrefix("# ")?.trim()?.takeIf { it.isNotEmpty() }
            ?: nameHint.replace('-', ' ').replace('_', ' ').trim()
                .replaceFirstChar { it.uppercase() }
                .ifBlank { "Skill" }
        val description = front["description"]?.takeIf { it.isNotBlank() }
            ?: lines.drop(bodyStart).asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("```") }
                .firstOrNull()
                .orEmpty()
        return ParsedSkill(title, description.take(240))
    }

    override fun toString(): String = "ProjectSkills"

    private data class Meta(
        val dir: String,
        val title: String,
        val description: String,
        val enabled: Boolean,
        val repo: String = "",
        val sourcePath: String = "",
        val sourceUrl: String = "",
        val stars: Int = 0,
        val author: String = "",
        val updated: String = "",
    )

    private fun readManifest(dir: File): List<Meta> = runCatching {
        val root = JSONObject(File(dir, MANIFEST).readText())
        val array = root.optJSONArray("skills") ?: JSONArray()
        (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val name = obj.optString("dir").trim()
                .ifEmpty { obj.optString("file").trim().removeSuffix(".md") }
            if (name.isEmpty()) return@mapNotNull null
            Meta(
                dir = name,
                title = obj.optString("title"),
                description = obj.optString("description"),
                enabled = obj.optBoolean("enabled", true),
                repo = obj.optString("repo"),
                sourcePath = obj.optString("path"),
                sourceUrl = obj.optString("url"),
                stars = obj.optInt("stars", 0),
                author = obj.optString("author"),
                updated = obj.optString("updated"),
            )
        }
    }.getOrDefault(emptyList())

    private fun readLegacyManifest(file: File): List<Meta> = runCatching {
        val root = JSONObject(file.readText())
        if (root.optInt("version", 1) >= 2) return emptyList()
        val array = root.optJSONArray("skills") ?: JSONArray()
        (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val legacyName = obj.optString("file").ifEmpty { obj.optString("fileName") }
            if (legacyName.isEmpty()) return@mapNotNull null
            Meta(
                dir = legacyName,
                title = obj.optString("title"),
                description = obj.optString("description"),
                enabled = obj.optBoolean("enabled", true),
            )
        }
    }.getOrDefault(emptyList())

    private fun writeManifest(dir: File, metas: List<Meta>) {
        dir.mkdirs()
        val array = JSONArray()
        metas.distinctBy { it.dir }.sortedBy { it.dir }.forEach { meta ->
            array.put(
                JSONObject()
                    .put("dir", meta.dir)
                    .put("title", meta.title)
                    .put("description", meta.description)
                    .put("enabled", meta.enabled)
                    .put("repo", meta.repo)
                    .put("path", meta.sourcePath)
                    .put("url", meta.sourceUrl)
                    .put("stars", meta.stars)
                    .put("author", meta.author)
                    .put("updated", meta.updated)
            )
        }
        val json = JSONObject().put("version", 2).put("skills", array).toString(2)
        writeIfChanged(File(dir, MANIFEST), json)
    }

    private fun readManaged(file: File): List<String> = runCatching {
        val array = JSONArray(file.readText())
        List(array.length()) { array.optString(it) }
    }.getOrDefault(emptyList())

    private fun writeManaged(file: File, names: List<String>) {
        val array = JSONArray()
        names.forEach { array.put(it) }
        writeIfChanged(file, array.toString())
    }

    private fun sanitizeDirName(title: String): String {
        val base = title.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-', '.')
            .ifEmpty { "skill" }
            .take(64)
        return base
    }

    private fun uniqueDirName(dir: File, name: String): String {
        val base = name.ifEmpty { "skill" }
        var candidate = base
        var n = 2
        while (File(dir, candidate).exists()) candidate = "$base-${n++}"
        return candidate
    }

    private fun safeRelative(path: String): String? {
        val normalized = path.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return null
        val parts = normalized.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return normalized
    }

    private fun copyDirectory(source: File, target: File) {
        source.walkTopDown().forEach { file ->
            val relative = file.relativeTo(source)
            val out = File(target, relative.path)
            if (file.isDirectory) out.mkdirs() else {
                out.parentFile?.mkdirs()
                file.copyTo(out, overwrite = true)
            }
        }
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}
