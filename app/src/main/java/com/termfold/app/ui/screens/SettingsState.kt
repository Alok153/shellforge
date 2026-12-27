package com.termfold.app.ui.screens

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termfold.app.adb.AdbUiState
import com.termfold.app.core.CatalogSnapshot
import com.termfold.app.core.MarketplaceSnapshot
import com.termfold.app.core.ParsedSkill
import com.termfold.app.core.ProjectSkill
import com.termfold.app.core.SkillCandidate

/** The settings screens that push on top of the compact main page. */
enum class SettingsPage {
    Main,
    DefaultSessions,
    FreeHub,
    Skills,
    Adb,
    AndroidTesting,
    Sandbox,
    DevTools,
    LinuxEnvironment,
    Updates,
    LocalModels,
    Providers,
    CloudTools,
}

/**
 * State that must outlive the Settings tab.
 *
 * The bottom bar swaps the whole tab content, so state kept inside the screen would be thrown away
 * when the user looks at a project and comes back. Catalogs, installed lists, scroll offsets and
 * expanded groups therefore live here, owned by the activity-long composition.
 */
class SettingsUiState {
    var page by mutableStateOf(SettingsPage.Main)

    val mainScroll = LazyListState()
    val defaultSessionsScroll = LazyListState()
    val freeHubScroll = LazyListState()
    val skillsScroll = LazyListState()
    val adbScroll = LazyListState()
    val androidTestingScroll = LazyListState()
    val localModelsScroll = LazyListState()

    // ADB Test Device: mode, discovery results, last target and the current connection survive
    // a trip to another tab just like the other sub-screens.
    var adb by mutableStateOf(AdbUiState())

    // Android Testing & Debug: the zero-ADB bridge state and the crash count are shown on the
    // main page too, so both are retained here.
    var androidBridgeEnabled by mutableStateOf<Boolean?>(null)
    var crashCount by mutableIntStateOf(0)

    // Free AI Hub, retained so returning to the tab never shows an empty catalog again.
    var catalog by mutableStateOf<CatalogSnapshot?>(null)
    var installedAgents by mutableStateOf<Set<String>>(emptySet())
    var expandedProviders by mutableStateOf<Set<String>>(emptySet())
    var expandedAgentIds by mutableStateOf<Set<String>>(emptySet())
    var addedAgentIds by mutableStateOf<Set<String>>(emptySet())
    var freeHubTab by mutableIntStateOf(0)
    /** 0 = OpenRouter/free tracker rows, 1 = NVIDIA NIM build.nvidia.com rows. */
    var freeHubModelSource by mutableIntStateOf(0)
    var freeHubHelpDismissed by mutableStateOf(false)
    /** Incremented when a screen wants the main page to reveal and scroll to API keys. */
    var apiKeysRevealRequest by mutableIntStateOf(0)

    // Skills Marketplace, retained for the same reason.
    var skills by mutableStateOf<List<ProjectSkill>?>(null)
    var marketplace by mutableStateOf<MarketplaceSnapshot?>(null)
    var skillsQuery by mutableStateOf("")
    var skillSearchResults by mutableStateOf<List<SkillCandidate>?>(null)
    var expandedSkillGroups by mutableStateOf<Set<String>>(emptySet())
    var expandedSkillGroupsShowAll by mutableStateOf<Set<String>>(emptySet())
    val skillDescriptions = mutableStateMapOf<String, ParsedSkill>()

    // Inline accordions on the main page.
    var updatesExpanded by mutableStateOf(false)
    var apiKeysExpanded by mutableStateOf(false)
    var backupExpanded by mutableStateOf(false)
    var storageExpanded by mutableStateOf(false)
    var envValues by mutableStateOf<Map<String, String>?>(null)
    var customProviderCount by mutableIntStateOf(0)
}
