package com.termfold.app.core

import android.content.Context
import com.termfold.app.shell.GuestProcess
import com.termfold.app.shell.ShellPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * A skill directory found in a GitHub repository. [path] is the directory that holds SKILL.md
 * (empty when the file sits at the repository root).
 */
data class SkillCandidate(
    val name: String,
    val title: String,
    val description: String,
    val repo: String,
    val path: String,
    val branch: String = "main",
    val stars: Int = 0,
    val author: String = "",
    val updated: String = "",
    /** Full SKILL.md, loaded only when the preview opens. */
    val body: String = "",
    /** True when this candidate came from live GitHub search rather than the index. */
    val transient: Boolean = false,
) {
    val id: String get() = "$repo:$path"
    val sourceUrl: String
        get() = if (path.isBlank()) {
            "https://github.com/$repo"
        } else {
            "https://github.com/$repo/tree/$branch/$path"
        }
}

/** Cached marketplace index. */
data class MarketplaceSnapshot(
    val candidates: List<SkillCandidate>,
    val updatedAt: Long = 0L,
    val repos: List<String> = emptyList(),
)

/**
 * The community skills marketplace.
 *
 * Real repositories are indexed with GitHub's Trees API; nothing here contains hand-written skill
 * text. The built-in list is only a set of repositories to look in. Users can add any other
 * repository with `owner/repo` or a GitHub URL, and search asks GitHub for further repositories
 * that contain SKILL.md files. Installed packages keep their full directory, not a flattened
 * Markdown body.
 */
object SkillsMarketplace {

    private const val CACHE_NAME = "skills-marketplace-cache.json"
    private const val CACHE_TTL_MS = 12L * 60 * 60 * 1000
    private const val PREFS = "shellforge_skills_marketplace"
    private const val REPOS_KEY = "repos"
    private const val MAX_PER_REPO = 24
    private const val MAX_FILE_BYTES = 3 * 1024 * 1024
    private const val MAX_PACKAGE_BYTES = 25 * 1024 * 1024
    private const val MAX_PACKAGE_FILES = 120

    /** Community repositories that are known to publish skill packages. */
    val builtInRepos = listOf(
        "anthropics/skills",
        "obra/superpowers",
        "vercel-labs/agent-skills",
        "wshobson/agents",
    )

    fun cacheFile(context: Context): File = File(context.filesDir, CACHE_NAME)

    fun load(context: Context): MarketplaceSnapshot {
        val cache = cacheFile(context)
        if (!cache.isFile) return MarketplaceSnapshot(emptyList(), repos = allRepos(context))
        return runCatching { parseSnapshot(cache.readText(), cache.lastModified()) }
            .getOrElse { MarketplaceSnapshot(emptyList(), repos = allRepos(context)) }
    }

    fun isStale(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val cache = cacheFile(context)
        if (!cache.isFile) return true
        return now - cache.lastModified() > CACHE_TTL_MS
    }

    /** Refreshes an old index without blocking the UI; null when the cache is fresh. */
    suspend fun autoRefresh(context: Context): Result<MarketplaceSnapshot>? {
        if (!isStale(context)) return null
        return refresh(context)
    }

    /** Re-indexes the built-in and user-added repositories. */
    suspend fun refresh(context: Context): Result<MarketplaceSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val token = token(context)
            val repos = allRepos(context)
            val result = coroutineScope {
                repos.map { repo ->
                    async(Dispatchers.IO) { runCatching { candidatesForRepo(repo, token) }.getOrDefault(emptyList()) }
                }.map { it.await() }
            }
            val merged = merge(result.flatten())
                .filterNot { it.body.isNotBlank() }
            require(merged.isNotEmpty()) {
                "GitHub did not return any SKILL.md files. Check the connection and try again."
            }
            val snapshot = MarketplaceSnapshot(
                candidates = merged,
                updatedAt = System.currentTimeMillis(),
                repos = repos,
            )
            writeCache(context, snapshot)
            snapshot
        }
    }

    /**
     * Filters the cached index, then asks GitHub for more repositories matching [query]. The live
     * part is deliberately capped: one search request plus a tree request per repository.
     */
    suspend fun search(context: Context, query: String): Result<List<SkillCandidate>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val text = query.trim()
                if (text.length < 2) return@runCatching load(context).candidates
                val token = token(context)
                val local = load(context).candidates.filter { it.matches(text) }
                val knownRepos = allRepos(context).map { it.lowercase() }.toSet()
                val found = runCatching {
                    searchRepos(text, token).take(4)
                }.getOrDefault(emptyList())
                val live = found
                    .filterNot { it.repo.lowercase() in knownRepos }
                    .flatMap { info ->
                        runCatching {
                            candidatesForRepo(info.repo, token, cap = 12, info = info)
                                .map { it.copy(transient = true) }
                        }.getOrDefault(emptyList())
                    }
                merge(local + live).filter { it.matches(text) || it.transient }
            }
        }

    /** Parses `owner/repo`, a GitHub URL, or a raw SKILL.md URL and indexes its skill packages. */
    suspend fun importSource(context: Context, input: String): Result<List<SkillCandidate>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val source = parseSource(input) ?: error("Use owner/repo or a GitHub URL")
                val token = token(context)
                val info = repoInfo(source.repo, token)
                val branch = source.branch?.takeIf { it.isNotBlank() } ?: info.branch
                val found = candidatesForRepo(
                    repo = source.repo,
                    token = token,
                    cap = 60,
                    info = info.copy(branch = branch),
                    filter = source.path,
                )
                require(found.isNotEmpty()) {
                    "No SKILL.md was found in ${source.repo}${source.path?.let { "/$it" }.orEmpty()}"
                }
                addCustomRepo(context, source.repo)
                found
            }
        }

    private val descriptions = java.util.concurrent.ConcurrentHashMap<String, ParsedSkill>()

    /**
     * Reads one SKILL.md for its own title and description, so grouping by repository never
     * repeats the repository blurb on every row. Raw GitHub requests do not spend API quota, and
     * the result is memoized for the session. A failure quietly keeps the index metadata.
     */
    suspend fun describe(context: Context, candidate: SkillCandidate): ParsedSkill? =
        withContext(Dispatchers.IO) {
            if (candidate.body.isNotBlank()) {
                return@withContext ProjectSkills.parseSkill(candidate.body, candidate.name)
            }
            descriptions[candidate.id]?.let { return@withContext it }
            runCatching {
                val markdown = readSkillFile(candidate, token(context))
                ProjectSkills.parseSkill(markdown, candidate.name)
            }.onSuccess { descriptions[candidate.id] = it }.getOrNull()
        }

    /** Loads the full SKILL.md and frontmatter for the preview dialog. */
    suspend fun preview(context: Context, candidate: SkillCandidate): Result<SkillCandidate> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (candidate.body.isNotBlank()) return@runCatching candidate
                val markdown = readSkillFile(candidate, token(context))
                val parsed = ProjectSkills.parseSkill(markdown, candidate.name)
                candidate.copy(
                    title = parsed.title.ifBlank { candidate.title },
                    description = parsed.description.ifBlank { candidate.description },
                    body = markdown,
                )
            }
        }

    /**
     * Copies the whole skill directory into `~/.shellforge/skills/<name>/`.
     *
     * [useNpx] first tries the public `npx skills add` CLI, which is optional: if it is not
     * available, or the CLI's layout differs, the direct GitHub Contents download is used.
     */
    suspend fun install(
        context: Context,
        rootfs: File,
        candidate: SkillCandidate,
        useNpx: Boolean = false,
    ): Result<ProjectSkill> = withContext(Dispatchers.IO) {
        runCatching {
            if (useNpx) {
                runCatching { installWithNpx(context, rootfs, candidate) }
                    .getOrNull()
                    ?.let { return@runCatching it }
            }
            val files = downloadPackage(candidate, token(context))
            ProjectSkills.installPackage(
                rootfs = rootfs,
                dirName = candidate.name,
                files = files,
                source = candidate.toSource(),
            )
        }
    }

    /** Re-downloads an installed package, keeping its global toggle and directory name. */
    suspend fun update(
        context: Context,
        rootfs: File,
        skill: ProjectSkill,
    ): Result<ProjectSkill> = withContext(Dispatchers.IO) {
        runCatching {
            require(skill.repo.isNotBlank()) { "This skill was imported from a file, so it has no source" }
            val token = token(context)
            val info = runCatching { repoInfo(skill.repo, token) }.getOrNull()
            val candidate = SkillCandidate(
                name = skill.name,
                title = skill.title,
                description = skill.description,
                repo = skill.repo,
                path = skill.sourcePath,
                branch = info?.branch ?: "main",
                stars = info?.stars ?: skill.stars,
                author = info?.author ?: skill.author,
                updated = info?.updated ?: skill.updated,
            )
            val files = downloadPackage(candidate, token)
            ProjectSkills.installPackage(
                rootfs = rootfs,
                dirName = skill.name,
                files = files,
                source = candidate.toSource(),
                replaceName = skill.name,
            )
        }
    }

    fun setEnabled(rootfs: File, skill: ProjectSkill, enabled: Boolean) {
        ProjectSkills.setEnabled(rootfs, skill.name, enabled)
    }

    fun uninstall(rootfs: File, skill: ProjectSkill) {
        ProjectSkills.delete(rootfs, skill.name)
    }

    // ---- GitHub ------------------------------------------------------------------------------

    private data class RepoInfo(
        val repo: String,
        val branch: String,
        val stars: Int,
        val author: String,
        val updated: String,
        val description: String,
    )

    private data class SourceRef(
        val repo: String,
        val branch: String? = null,
        val path: String? = null,
    )

    private fun candidatesForRepo(
        repo: String,
        token: String?,
        cap: Int = MAX_PER_REPO,
        info: RepoInfo? = null,
        filter: String? = null,
    ): List<SkillCandidate> {
        val meta = info ?: repoInfo(repo, token)
        val raw = get(
            "https://api.github.com/repos/$repo/git/trees/${encodePath(meta.branch)}?recursive=1",
            token,
            "application/vnd.github+json",
        )
        val tree = JSONObject(raw).optJSONArray("tree") ?: return emptyList()
        val wanted = filter?.trim('/')?.takeIf { it.isNotBlank() }
        val out = ArrayList<SkillCandidate>()
        for (i in 0 until tree.length()) {
            val entry = tree.optJSONObject(i) ?: continue
            if (entry.optString("type") != "blob") continue
            val path = entry.optString("path").trim()
            if (!path.equals("SKILL.md", ignoreCase = true) &&
                !path.endsWith("/SKILL.md", ignoreCase = true)
            ) {
                continue
            }
            val root = path.substringBeforeLast('/', missingDelimiterValue = "")
            if (wanted != null) {
                val under = root == wanted || root.startsWith("$wanted/") ||
                    path == wanted || path.startsWith("$wanted/")
                if (!under) continue
            }
            val name = if (root.isBlank()) repo.substringAfterLast('/') else root.substringAfterLast('/')
            out += SkillCandidate(
                name = name,
                title = name.replace('-', ' ').replace('_', ' ')
                    .replaceFirstChar { it.uppercase() },
                description = meta.description,
                repo = repo,
                path = root,
                branch = meta.branch,
                stars = meta.stars,
                author = meta.author,
                updated = meta.updated,
            )
            if (out.size >= cap) break
        }
        return out
    }

    private fun repoInfo(repo: String, token: String?): RepoInfo {
        val raw = get(
            "https://api.github.com/repos/$repo",
            token,
            "application/vnd.github+json",
        )
        val obj = JSONObject(raw)
        val owner = obj.optJSONObject("owner")?.optString("login").orEmpty()
        return RepoInfo(
            repo = obj.optString("full_name").ifBlank { repo },
            branch = obj.optString("default_branch").ifBlank { "main" },
            stars = obj.optInt("stargazers_count", 0),
            author = owner.ifBlank { repo.substringBefore('/') },
            updated = obj.optString("pushed_at").take(10),
            description = obj.optString("description").trim(),
        )
    }

    private fun searchRepos(query: String, token: String?): List<RepoInfo> {
        val raw = get(
            "https://api.github.com/search/repositories?q=" +
                URLEncoder.encode("$query skill in:name,description,readme", "UTF-8") +
                "&sort=stars&order=desc&per_page=5",
            token,
            "application/vnd.github+json",
        )
        val items = JSONObject(raw).optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { index ->
            val obj = items.optJSONObject(index) ?: return@mapNotNull null
            val full = obj.optString("full_name").trim()
            if (full.isEmpty()) return@mapNotNull null
            RepoInfo(
                repo = full,
                branch = obj.optString("default_branch").ifBlank { "main" },
                stars = obj.optInt("stargazers_count", 0),
                author = obj.optJSONObject("owner")?.optString("login").orEmpty()
                    .ifBlank { full.substringBefore('/') },
                updated = obj.optString("pushed_at").take(10),
                description = obj.optString("description").trim(),
            )
        }
    }

    // ---- downloads ---------------------------------------------------------------------------

    private fun downloadPackage(candidate: SkillCandidate, token: String?): Map<String, ByteArray> {
        val root = candidate.path.trim('/')
        val files = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var count = 0

        fun walk(path: String) {
            if (count >= MAX_PACKAGE_FILES || total >= MAX_PACKAGE_BYTES) return
            val suffix = if (path.isBlank()) "" else "/" + encodePath(path)
            val url = "https://api.github.com/repos/${candidate.repo}/contents" +
                suffix + "?ref=${encodePath(candidate.branch)}"
            val raw = get(url, token, "application/vnd.github+json")
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return
            // Files first: a skill directory that also contains large subdirectories must never
            // lose its own SKILL.md, references or scripts to the package size caps.
            for (pass in 0..1) {
                for (i in 0 until array.length()) {
                    if (count >= MAX_PACKAGE_FILES || total >= MAX_PACKAGE_BYTES) return
                    val obj = array.optJSONObject(i) ?: continue
                    val fullPath = obj.optString("path").trim()
                    val name = obj.optString("name").trim()
                    if (name.isEmpty() || name == ".git") continue
                    val type = obj.optString("type")
                    if ((pass == 0) != (type == "file")) continue
                    when (type) {
                        "dir" -> walk(fullPath)
                        "file" -> {
                            val size = obj.optLong("size", 0L)
                            if (size > MAX_FILE_BYTES || total + size > MAX_PACKAGE_BYTES) continue
                            val download = obj.optString("download_url").trim()
                            if (download.isEmpty()) continue
                            val bytes = getBytes(download, token)
                            if (bytes.isEmpty()) continue
                            val relative = fullPath.removePrefix(root).trimStart('/')
                                .ifEmpty { name }
                            files[relative] = bytes
                            total += bytes.size
                            count += 1
                        }
                    }
                }
            }
        }

        walk(root)
        // A root-level SKILL.md in a very large repository can fall outside the caps above.
        // Fetching it directly still produces a valid package instead of a confusing failure.
        if (files.keys.none { it == ProjectSkills.SKILL_FILE }) {
            val markdown = runCatching { readSkillFile(candidate, token) }.getOrNull()
            if (!markdown.isNullOrBlank() && markdown.toByteArray().size <= MAX_FILE_BYTES) {
                files[ProjectSkills.SKILL_FILE] = markdown.toByteArray()
            }
        }
        require(files.keys.any { it == ProjectSkills.SKILL_FILE }) {
            "The package did not contain a SKILL.md"
        }
        return files
    }

    /** Reads SKILL.md through raw.githubusercontent, falling back to the Contents API. */
    private fun readSkillFile(candidate: SkillCandidate, token: String?): String {
        val path = (candidate.path.trim('/') + "/SKILL.md").trimStart('/')
        val rawUrl = "https://raw.githubusercontent.com/${candidate.repo}/" +
            "${encodePath(candidate.branch)}/${encodePath(path)}"
        val raw = runCatching { get(rawUrl, token, "text/plain") }.getOrNull()
        if (!raw.isNullOrBlank()) return raw
        return get(
            "https://api.github.com/repos/${candidate.repo}/contents/" +
                encodePath(path) + "?ref=${encodePath(candidate.branch)}",
            token,
            "application/vnd.github.raw+json",
        )
    }

    /** Optional `npx skills add`, which installs into the same library directory. */
    private fun installWithNpx(
        context: Context,
        rootfs: File,
        candidate: SkillCandidate,
    ): ProjectSkill? {
        val skill = candidate.path.substringAfterLast('/').ifBlank { candidate.name }
        val command = "npx -y skills add ${candidate.repo} --skill $skill " +
            "--dir ${ProjectSkills.GUEST_DIR} --yes"
        val (code, _) = GuestProcess.run(context, command, timeoutSeconds = 300)
        if (code != 0) return null
        return ProjectSkills.load(rootfs).firstOrNull {
            it.repo == candidate.repo ||
                it.name == candidate.name ||
                it.title.equals(candidate.title, ignoreCase = true)
        }
    }

    // ---- sources and cache -------------------------------------------------------------------

    private fun allRepos(context: Context): List<String> =
        (builtInRepos + customRepos(context)).distinctBy { it.lowercase() }

    private fun customRepos(context: Context): List<String> = runCatching {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(REPOS_KEY, "[]").orEmpty()
        val array = JSONArray(raw)
        List(array.length()) { array.optString(it) }
    }.getOrDefault(emptyList())

    private fun addCustomRepo(context: Context, repo: String) {
        val clean = repo.trim().trim('/').removeSuffix(".git")
        if (clean.isEmpty()) return
        val values = (customRepos(context) + clean)
            .distinctBy { it.lowercase() }
            .take(20)
        val array = JSONArray()
        values.forEach { array.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(REPOS_KEY, array.toString())
            .apply()
    }

    private fun parseSnapshot(raw: String, updatedAt: Long): MarketplaceSnapshot {
        val root = JSONObject(raw)
        val repos = root.optJSONArray("repos")?.let { array ->
            List(array.length()) { array.optString(it) }
        }.orEmpty()
        val candidates = root.optJSONArray("skills")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                val repo = obj.optString("repo").trim()
                if (repo.isEmpty()) return@mapNotNull null
                SkillCandidate(
                    name = obj.optString("name").trim(),
                    title = obj.optString("title").trim(),
                    description = obj.optString("description").trim(),
                    repo = repo,
                    path = obj.optString("path").trim(),
                    branch = obj.optString("branch").trim().ifBlank { "main" },
                    stars = obj.optInt("stars", 0),
                    author = obj.optString("author").trim(),
                    updated = obj.optString("updated").trim(),
                )
            }
        }.orEmpty()
        return MarketplaceSnapshot(candidates, updatedAt, repos)
    }

    private fun writeCache(context: Context, snapshot: MarketplaceSnapshot) {
        val skills = JSONArray()
        snapshot.candidates.forEach { candidate ->
            skills.put(
                JSONObject()
                    .put("name", candidate.name)
                    .put("title", candidate.title)
                    .put("description", candidate.description)
                    .put("repo", candidate.repo)
                    .put("path", candidate.path)
                    .put("branch", candidate.branch)
                    .put("stars", candidate.stars)
                    .put("author", candidate.author)
                    .put("updated", candidate.updated)
            )
        }
        val repos = JSONArray()
        snapshot.repos.forEach { repos.put(it) }
        val raw = JSONObject()
            .put("version", 1)
            .put("updatedAt", snapshot.updatedAt)
            .put("repos", repos)
            .put("skills", skills)
            .toString(2)
        val cache = cacheFile(context)
        val temp = File(cache.parentFile, "${cache.name}.tmp")
        temp.writeText(raw)
        if (!temp.renameTo(cache)) {
            cache.writeText(raw)
            temp.delete()
        }
    }

    private fun merge(values: List<SkillCandidate>): List<SkillCandidate> =
        values.distinctBy { it.id }
            .sortedWith(
                compareByDescending<SkillCandidate> { it.stars }
                    .thenBy { it.title.lowercase(Locale.US) },
            )

    private fun SkillCandidate.matches(query: String): Boolean {
        val needle = query.lowercase(Locale.US)
        return title.lowercase(Locale.US).contains(needle) ||
            name.lowercase(Locale.US).contains(needle) ||
            repo.lowercase(Locale.US).contains(needle) ||
            path.lowercase(Locale.US).contains(needle) ||
            description.lowercase(Locale.US).contains(needle)
    }

    private fun SkillCandidate.toSource() = SkillSource(
        repo = repo,
        path = path,
        url = sourceUrl,
        stars = stars,
        author = author,
        updated = updated,
    )

    private fun token(context: Context): String? = runCatching {
        EnvVault.load(ShellPaths.rootfsDir(context))["GITHUB_TOKEN"]
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun parseSource(raw: String): SourceRef? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val input = if (
            trimmed.startsWith("github.com/", ignoreCase = true) ||
            trimmed.startsWith("www.github.com/", ignoreCase = true)
        ) {
            "https://$trimmed"
        } else {
            trimmed
        }
        Regex("^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$")
            .find(input)?.let { match ->
                val path = match.groupValues[4]
                    .let { if (it.endsWith("SKILL.md", ignoreCase = true)) it.substringBeforeLast('/') else it }
                return SourceRef(
                    repo = "${match.groupValues[1]}/${match.groupValues[2]}",
                    branch = match.groupValues[3],
                    path = path,
                )
            }
        Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)(?:/(tree|blob)/([^/]+)(?:/(.*))?)?$")
            .find(input)?.let { match ->
                val repo = "${match.groupValues[1]}/${match.groupValues[2].removeSuffix(".git")}"
                val branch = match.groupValues[4].takeIf { it.isNotBlank() }
                var path = match.groupValues[5].takeIf { it.isNotBlank() }
                if (path != null && (path.endsWith("SKILL.md", ignoreCase = true) || match.groupValues[3] == "blob")) {
                    path = path.substringBeforeLast('/', missingDelimiterValue = "")
                        .takeIf { it.isNotBlank() }
                }
                return SourceRef(repo, branch, path)
            }
        val parts = input.removePrefix("github.com/").split('/')
        if (parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            return SourceRef("${parts[0]}/${parts[1]}", path = parts.drop(2).joinToString("/").takeIf { it.isNotBlank() })
        }
        return null
    }

    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private fun get(url: String, token: String?, accept: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "ShellForge-Skills")
            setRequestProperty("Accept", accept)
            if (url.startsWith("https://api.github.com/")) {
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes().decodeToString() }.orEmpty()
            if (code == 403 || code == 429) {
                val remaining = connection.getHeaderField("X-RateLimit-Remaining")
                if (url.startsWith("https://api.github.com/") && remaining == "0") {
                    throw IOException(
                        "GitHub rate limit reached. Add GITHUB_TOKEN in Settings > API keys, then retry.",
                    )
                }
            }
            if (code !in 200..299) throw IOException("HTTP $code from ${url.substringBefore('?')}")
            if (body.length > 4_000_000) throw IOException("Response is too large")
            return body
        } finally {
            connection.disconnect()
        }
    }

    private fun getBytes(url: String, token: String?): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "ShellForge-Skills")
            setRequestProperty("Accept", "*/*")
            if (url.startsWith("https://api.github.com/") && !token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code while downloading a skill file")
            val length = connection.contentLengthLong
            if (length > MAX_FILE_BYTES) throw IOException("Skill file is too large")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }
}
