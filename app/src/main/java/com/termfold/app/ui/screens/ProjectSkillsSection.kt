package com.termfold.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.core.MarketplaceSnapshot
import com.termfold.app.core.ParsedSkill
import com.termfold.app.core.ProjectSkill
import com.termfold.app.core.ProjectSkills
import com.termfold.app.core.SkillCandidate
import com.termfold.app.core.SkillsMarketplace
import com.termfold.app.shell.Projects
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Motion
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > Skills Marketplace.
 *
 * Installed packages are ordinary `SKILL.md` directories. The marketplace indexes community
 * repositories through GitHub, previews the full Markdown before installing, and copies the whole
 * skill directory so references and assets travel with it.
 */
@Composable
fun ProjectSkillsScreen(
    reloadKey: Int = 0,
    uiState: SettingsUiState,
    onBack: () -> Unit,
    wide: Boolean = false,
) {
    SettingsSubScreen(title = stringResource(R.string.skills_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = uiState.skillsScroll,
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 24.dp,
            ),
        ) {
            item { ProjectSkillsCard(reloadKey = reloadKey, uiState = uiState) }
        }
    }
}

@Composable
private fun ProjectSkillsCard(reloadKey: Int, uiState: SettingsUiState) {
    val context = LocalContext.current
    val rootfs = remember { ShellPaths.rootfsDir(context) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<SkillCandidate?>(null) }
    var importing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ProjectSkill?>(null) }
    val descriptions = uiState.skillDescriptions

    suspend fun reload() {
        val skills = withContext(Dispatchers.IO) { runCatching { ProjectSkills.load(rootfs) }.getOrDefault(emptyList()) }
        uiState.skills = skills
    }

    suspend fun syncProjects(): Int = withContext(Dispatchers.IO) {
        val projects = Projects.dir(context)
            .listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            .orEmpty()
        ProjectSkills.syncAll(projects, rootfs)
    }

    fun syncMessage(count: Int) {
        message = context.getString(R.string.skills_synced, count)
    }

    LaunchedEffect(refresh, reloadKey) {
        reload()
        val cached = withContext(Dispatchers.IO) { SkillsMarketplace.load(context) }
        uiState.marketplace = cached
        if (SkillsMarketplace.isStale(context)) {
            busy = context.getString(R.string.skills_refreshing)
            SkillsMarketplace.autoRefresh(context)
                ?.onSuccess { uiState.marketplace = it }
                ?.onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = null
        }
    }

    fun refreshIndex() {
        if (busy != null) return
        busy = context.getString(R.string.skills_refreshing)
        error = null
        scope.launch {
            SkillsMarketplace.refresh(context)
                .onSuccess { uiState.marketplace = it }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = null
        }
    }

    fun runSearch() {
        val text = uiState.skillsQuery.trim()
        if (text.isEmpty()) {
            uiState.skillSearchResults = null
            return
        }
        if (busy != null) return
        busy = context.getString(R.string.skills_searching)
        error = null
        scope.launch {
            SkillsMarketplace.search(context, text)
                .onSuccess { uiState.skillSearchResults = it }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = null
        }
    }

    fun install(candidate: SkillCandidate, useNpx: Boolean) {
        if (busy != null) return
        busy = context.getString(R.string.skills_installing, candidate.title)
        error = null
        scope.launch {
            SkillsMarketplace.install(context, rootfs, candidate, useNpx)
                .onSuccess { skill ->
                    preview = null
                    message = context.getString(R.string.skills_installed, skill.title)
                    reload()
                    syncMessage(syncProjects())
                }
                .onFailure { error = context.getString(R.string.skills_install_failed, it.message ?: "unknown error") }
            busy = null
        }
    }

    fun update(skill: ProjectSkill) {
        if (busy != null) return
        busy = context.getString(R.string.skills_updating, skill.title)
        error = null
        scope.launch {
            SkillsMarketplace.update(context, rootfs, skill)
                .onSuccess {
                    message = context.getString(R.string.skills_updated, it.title)
                    preview = null
                    reload()
                    syncMessage(syncProjects())
                }
                .onFailure { error = context.getString(R.string.skills_update_failed, it.message ?: "unknown error") }
            busy = null
        }
    }

    fun toggle(skill: ProjectSkill, enabled: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { ProjectSkills.setEnabled(rootfs, skill.name, enabled) }
            reload()
            syncMessage(syncProjects())
        }
    }

    fun uninstall(skill: ProjectSkill) {
        scope.launch {
            withContext(Dispatchers.IO) { SkillsMarketplace.uninstall(rootfs, skill) }
            deleting = null
            message = context.getString(R.string.skills_uninstalled, skill.title)
            reload()
            syncMessage(syncProjects())
        }
    }

    fun importSource(input: String) {
        if (busy != null) return
        busy = context.getString(R.string.skills_importing)
        error = null
        scope.launch {
            SkillsMarketplace.importSource(context, input)
                .onSuccess { imported ->
                    importing = false
                    uiState.skillSearchResults = imported
                    uiState.skillsQuery = ""
                    if (imported.size == 1) preview = imported.single()
                    message = context.getString(R.string.skills_import_found, imported.size)
                }
                .onFailure { error = context.getString(R.string.skills_import_failed, it.message ?: "unknown error") }
            busy = null
        }
    }

    val installed = uiState.skills
    val snapshot = uiState.marketplace
    val query = uiState.skillsQuery
    val searchResults = uiState.skillSearchResults
    val expandedGroups = uiState.expandedSkillGroups
    val showAllGroups = uiState.expandedSkillGroupsShowAll
    val skills = installed.orEmpty()
    val installedKeys = skills
        .filter { it.repo.isNotBlank() }
        .map { it.repo to it.sourcePath }
        .toSet()
    fun isInstalled(candidate: SkillCandidate): Boolean =
        (candidate.repo to candidate.path) in installedKeys

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Text(
            text = stringResource(R.string.skills_body),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )
        Spacer(Modifier.height(8.dp))
        val available = snapshot?.candidates?.size ?: 0
        Text(
            text = stringResource(
                R.string.skills_source_line,
                skills.size,
                available,
                formatTime(snapshot?.updatedAt ?: 0L),
            ),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
            color = Palette.TextFaint,
        )
        Spacer(Modifier.height(10.dp))
        SearchField(
            query = query,
            onQueryChange = {
                uiState.skillsQuery = it
                if (it.isBlank()) uiState.skillSearchResults = null
            },
            placeholder = stringResource(R.string.skills_search_hint),
        )
        Spacer(Modifier.height(8.dp))
        ActionRow(
            items = listOf(
                stringResource(R.string.skills_search) to { runSearch() },
                stringResource(R.string.skills_import) to { importing = true },
            ),
        )
        Spacer(Modifier.height(8.dp))
        ActionRow(
            items = listOf(
                stringResource(R.string.skills_refresh) to { refreshIndex() },
                stringResource(R.string.skills_sync) to {
                    scope.launch { syncMessage(syncProjects()) }
                },
            ),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.skills_sync_hint),
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
        )

        val candidateSource = (searchResults ?: snapshot?.candidates).orEmpty()
            .filterNot(::isInstalled)
        val candidatesByRepo = candidateSource.groupBy { it.repo }
        val installedByRepo = skills.groupBy { it.repo }
        val repoKeys = LinkedHashSet<String>().apply {
            addAll(candidatesByRepo.keys)
            if (searchResults == null) addAll(installedByRepo.keys)
        }
        val groups = repoKeys.map { repo ->
            val available = candidatesByRepo[repo].orEmpty()
                .sortedBy { it.title.lowercase(Locale.US) }
            val installedHere = installedByRepo[repo].orEmpty()
                .sortedBy { it.title.lowercase(Locale.US) }
            val author = available.firstOrNull { it.author.isNotBlank() }?.author
                ?: installedHere.firstOrNull { it.author.isNotBlank() }?.author
                ?: repo.substringBefore('/')
            val stars = maxOf(
                available.maxOfOrNull { it.stars } ?: 0,
                installedHere.maxOfOrNull { it.stars } ?: 0,
            )
            SkillGroup(
                key = if (repo.isBlank()) "local" else repo.lowercase(Locale.US),
                repo = repo,
                author = author,
                stars = stars,
                installed = installedHere,
                candidates = available,
            )
        }.filter { it.total > 0 }
            .sortedWith(
                compareByDescending<SkillGroup> { it.installed.isNotEmpty() }
                    .thenByDescending { it.stars }
                    .thenBy { it.repo.lowercase(Locale.US) },
            )

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (searchResults != null) {
                    stringResource(R.string.skills_search_results)
                } else {
                    stringResource(R.string.skills_groups_title)
                },
                style = MaterialTheme.typography.labelLarge,
                color = Palette.TextDim,
                modifier = Modifier.weight(1f),
            )
            if (searchResults != null) {
                Text(
                    text = stringResource(R.string.skills_clear),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            uiState.skillSearchResults = null
                            uiState.skillsQuery = ""
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }

        when {
            installed == null -> {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.skills_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextFaint,
                )
            }
            groups.isEmpty() -> {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        if (searchResults != null) R.string.skills_search_empty else R.string.skills_marketplace_empty,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextFaint,
                )
            }
            else -> {
                groups.forEachIndexed { index, group ->
                    if (index > 0) Spacer(Modifier.height(2.dp))
                    SkillGroupBlock(
                        group = group,
                        expanded = group.key in expandedGroups,
                        showAll = group.key in showAllGroups,
                        descriptions = descriptions,
                        onToggle = {
                            uiState.expandedSkillGroups = if (group.key in uiState.expandedSkillGroups) {
                                uiState.expandedSkillGroups - group.key
                            } else {
                                uiState.expandedSkillGroups + group.key
                            }
                        },
                        onShowAll = {
                            uiState.expandedSkillGroupsShowAll = if (group.key in uiState.expandedSkillGroupsShowAll) {
                                uiState.expandedSkillGroupsShowAll - group.key
                            } else {
                                uiState.expandedSkillGroupsShowAll + group.key
                            }
                        },
                        onDescribe = { loaded ->
                            loaded.forEach { (id, parsed) -> descriptions[id] = parsed }
                        },
                        onOpenInstalled = { skill ->
                            preview = SkillCandidate(
                                name = skill.name,
                                title = skill.title,
                                description = skill.description,
                                repo = skill.repo,
                                path = skill.sourcePath,
                                stars = skill.stars,
                                author = skill.author,
                                updated = skill.updated,
                                body = skill.body,
                            )
                        },
                        onOpenCandidate = { candidate -> preview = candidate },
                        onInstallCandidate = { candidate -> install(candidate, useNpx = false) },
                    )
                }
            }
        }

        busy?.let {
            Spacer(Modifier.height(8.dp))
            Text(it + "…", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
        }
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Pink)
        }
        message?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
        }
    }

    preview?.let { candidate ->
        val installedSkill = skills.firstOrNull {
            if (candidate.repo.isBlank()) {
                it.repo.isBlank() && it.name == candidate.name
            } else {
                it.repo == candidate.repo && it.sourcePath == candidate.path
            }
        }
        SkillPreviewDialog(
            candidate = candidate,
            installed = installedSkill,
            onDismiss = { preview = null },
            onInstall = { useNpx -> install(candidate, useNpx) },
            onUpdate = { installedSkill?.let(::update) },
            onToggle = { enabled -> installedSkill?.let { toggle(it, enabled) } },
            onUninstall = {
                installedSkill?.let {
                    preview = null
                    deleting = it
                }
            },
        )
    }

    if (importing) {
        ImportSkillDialog(
            onDismiss = { importing = false },
            onImport = ::importSource,
        )
    }

    deleting?.let { skill ->
        ConfirmDialog(
            title = stringResource(R.string.skills_uninstall_title, skill.title),
            body = stringResource(R.string.skills_uninstall_body),
            confirmLabel = stringResource(R.string.skills_uninstall),
            onConfirm = { uninstall(skill) },
            onDismiss = { deleting = null },
        )
    }
}

private data class SkillGroup(
    val key: String,
    val repo: String,
    val author: String,
    val stars: Int,
    val installed: List<ProjectSkill>,
    val candidates: List<SkillCandidate>,
) {
    val total: Int get() = installed.size + candidates.size
}

/**
 * One repository's skills: a compact header, then installed packages and installable candidates.
 * Candidate descriptions come from their own SKILL.md, fetched only when the group opens.
 */
@Composable
private fun SkillGroupBlock(
    group: SkillGroup,
    expanded: Boolean,
    showAll: Boolean,
    descriptions: Map<String, ParsedSkill>,
    onToggle: () -> Unit,
    onShowAll: () -> Unit,
    onDescribe: (Map<String, ParsedSkill>) -> Unit,
    onOpenInstalled: (ProjectSkill) -> Unit,
    onOpenCandidate: (SkillCandidate) -> Unit,
    onInstallCandidate: (SkillCandidate) -> Unit,
) {
    val context = LocalContext.current
    val visibleCandidates = if (showAll) group.candidates else group.candidates.take(8)

    LaunchedEffect(expanded, showAll, group.key) {
        if (!expanded) return@LaunchedEffect
        val pending = visibleCandidates.filter { it.id !in descriptions }
        if (pending.isEmpty()) return@LaunchedEffect
        pending.chunked(4).forEach { chunk ->
            val loaded = withContext(Dispatchers.IO) {
                chunk.mapNotNull { candidate ->
                    SkillsMarketplace.describe(context, candidate)?.let { candidate.id to it }
                }.toMap()
            }
            if (loaded.isNotEmpty()) onDescribe(loaded)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = group.repo.ifBlank { stringResource(R.string.skills_local_group) },
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = group.author.ifBlank {
                        if (group.repo.isBlank()) stringResource(R.string.skills_local_author) else group.repo.substringBefore('/')
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (group.stars > 0) {
                    Text(
                        text = " · ★ ${starsLabel(group.stars)}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.Yellow,
                        maxLines = 1,
                    )
                }
            }
        }
        Text(
            text = "${group.installed.size}/${group.total}",
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
            color = if (group.installed.isNotEmpty()) Palette.Accent else Palette.TextFaint,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (group.installed.isNotEmpty()) Palette.AccentSoft else Palette.Field)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        Spacer(Modifier.width(6.dp))
        val rotation by animateFloatAsState(
            targetValue = if (expanded) 180f else 0f,
            animationSpec = Motion.quick(),
            label = "skillGroupChevron",
        )
        Icon(
            TermFoldIcons.ChevronDown,
            contentDescription = null,
            tint = Palette.TextFaint,
            modifier = Modifier.size(16.dp).rotate(rotation),
        )
    }

    AnimatedVisibility(
        visible = expanded,
        enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
        exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 4.dp),
        ) {
            group.installed.forEach { skill ->
                CompactSkillRow(
                    title = skill.title,
                    description = skill.description,
                    dimmed = !skill.enabled,
                    installed = true,
                    onOpen = { onOpenInstalled(skill) },
                    onAction = { onOpenInstalled(skill) },
                )
            }
            visibleCandidates.forEach { candidate ->
                val parsed = descriptions[candidate.id]
                CompactSkillRow(
                    title = parsed?.title?.ifBlank { candidate.title } ?: candidate.title,
                    description = parsed?.description.orEmpty(),
                    dimmed = false,
                    installed = false,
                    onOpen = { onOpenCandidate(candidate) },
                    onAction = { onInstallCandidate(candidate) },
                )
            }
            if (group.candidates.size > 8) {
                Text(
                    text = stringResource(if (showAll) R.string.free_hub_show_less else R.string.free_hub_show_all),
                    style = MaterialTheme.typography.labelLarge,
                    color = Palette.Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onShowAll)
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactSkillRow(
    title: String,
    description: String,
    dimmed: Boolean,
    installed: Boolean,
    onOpen: () -> Unit,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onOpen)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (dimmed) Palette.TextDim else Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (description.isNotBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        BareIconButton(
            icon = if (installed) TermFoldIcons.CheckCircle else TermFoldIcons.Download,
            contentDescription = stringResource(
                if (installed) R.string.skills_installed_title else R.string.skills_install,
            ),
            onClick = onAction,
            tint = if (installed) {
                if (dimmed) Palette.TextFaint else Palette.Green
            } else {
                Palette.Accent
            },
            size = 32,
        )
    }
}

@Composable
private fun SkillPreviewDialog(
    candidate: SkillCandidate,
    installed: ProjectSkill?,
    onDismiss: () -> Unit,
    onInstall: (Boolean) -> Unit,
    onUpdate: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    var body by remember(candidate.id) {
        mutableStateOf(candidate.body.takeIf { it.isNotBlank() } ?: installed?.body.orEmpty())
    }
    var description by remember(candidate.id) { mutableStateOf(candidate.description) }
    var title by remember(candidate.id) { mutableStateOf(candidate.title) }
    var loading by remember(candidate.id) { mutableStateOf(false) }
    var previewError by remember(candidate.id) { mutableStateOf<String?>(null) }
    var useNpx by remember(candidate.id) { mutableStateOf(false) }
    var enabled by remember(installed?.name) { mutableStateOf(installed?.enabled ?: true) }

    LaunchedEffect(candidate.id) {
        if (body.isNotBlank() || candidate.repo.isBlank()) return@LaunchedEffect
        loading = true
        SkillsMarketplace.preview(context, candidate)
            .onSuccess {
                title = it.title
                description = it.description
                body = it.body
            }
            .onFailure { previewError = it.message ?: it.javaClass.simpleName }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Palette.Text)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (description.isNotBlank()) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    text = sourceLabel(candidate.repo, candidate.stars, candidate.author),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextFaint,
                )
                if (candidate.updated.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.skills_updated_on, candidate.updated),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
                Spacer(Modifier.height(10.dp))
                HairlineDivider()
                Spacer(Modifier.height(10.dp))
                when {
                    body.isNotBlank() -> {
                        SelectionContainer {
                            Text(
                                text = body,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = Mono,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                ),
                                color = Palette.Text,
                            )
                        }
                    }
                    loading -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = Palette.Accent)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.skills_loading_preview),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                    }
                    previewError != null -> {
                        Text(
                            stringResource(R.string.skills_preview_failed, previewError.orEmpty()),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Pink,
                        )
                    }
                }
                if (installed == null && candidate.repo.isNotBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = useNpx,
                            onCheckedChange = { useNpx = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Palette.OnAccent,
                                checkedTrackColor = Palette.Accent,
                                checkedBorderColor = Palette.Accent,
                                uncheckedThumbColor = Palette.TextDim,
                                uncheckedTrackColor = Palette.Bg,
                                uncheckedBorderColor = Palette.Border,
                            ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                stringResource(R.string.skills_use_npx),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                            Text(
                                stringResource(R.string.skills_use_npx_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextFaint,
                            )
                        }
                    }
                }
                if (installed != null) {
                    Spacer(Modifier.height(10.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                onToggle(it)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Palette.OnAccent,
                                checkedTrackColor = Palette.Accent,
                                checkedBorderColor = Palette.Accent,
                                uncheckedThumbColor = Palette.TextDim,
                                uncheckedTrackColor = Palette.Bg,
                                uncheckedBorderColor = Palette.Border,
                            ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.skills_global),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (enabled) Palette.TextDim else Palette.TextFaint,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (installed == null) {
                TextButton(onClick = { onInstall(useNpx) }, enabled = body.isNotBlank()) {
                    Text(
                        stringResource(R.string.skills_install),
                        color = if (body.isNotBlank()) Palette.Accent else Palette.TextFaint,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else if (installed.repo.isNotBlank()) {
                TextButton(onClick = onUpdate) {
                    Text(
                        stringResource(R.string.skills_update),
                        color = Palette.Accent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (installed != null) {
                    TextButton(onClick = onUninstall) {
                        Text(
                            stringResource(R.string.skills_uninstall),
                            color = Palette.Pink,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(
                        stringResource(R.string.action_cancel),
                        color = Palette.TextDim,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
    )
}

@Composable
private fun ImportSkillDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit,
) {
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                stringResource(R.string.skills_import_title),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.skills_import_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextDim,
                )
                SearchField(
                    query = value,
                    onQueryChange = { value = it },
                    placeholder = "owner/repo or https://github.com/…",
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (value.isNotBlank()) onImport(value.trim()) },
                enabled = value.isNotBlank(),
            ) {
                Text(
                    stringResource(R.string.skills_import),
                    color = if (value.isNotBlank()) Palette.Accent else Palette.TextFaint,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    stringResource(R.string.action_cancel),
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
    )
}

private fun sourceLabel(repo: String, stars: Int, author: String): String {
    val owner = author.ifBlank { repo.substringBefore('/') }
    val star = if (stars > 0) " · ★ ${starsLabel(stars)}" else ""
    return when {
        repo.isNotBlank() -> "$repo · $owner$star"
        else -> "Local import"
    }
}

private fun starsLabel(stars: Int): String = when {
    stars >= 1_000_000 -> String.format(Locale.US, "%.1fM", stars / 1_000_000f)
    stars >= 1_000 -> String.format(Locale.US, "%.1fk", stars / 1_000f)
    else -> stars.toString()
}

private fun formatTime(millis: Long): String {
    if (millis <= 0L) return "not yet"
    return runCatching {
        SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(millis))
    }.getOrDefault("recently")
}
