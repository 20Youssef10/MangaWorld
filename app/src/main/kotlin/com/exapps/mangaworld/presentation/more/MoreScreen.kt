package com.exapps.mangaworld.presentation.more
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.presentation.theme.MangaColors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class MoreViewModel @Inject constructor(
    communityRepository: CommunityRepository
) : ViewModel() {
    val role = kotlinx.coroutines.flow.flow { emit(communityRepository.getCurrentProfile()?.role ?: "viewer") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "viewer")
}

private data class MoreGridItem(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val color: androidx.compose.ui.graphics.Color,
    val onClick: () -> Unit
)

/** One labelled section of the More grid. [titleRes] is null when no suitable
 *  existing string exists for the group (header is then omitted, tiles still show). */
private data class MoreGroup(
    val titleRes: Int?,
    val items: List<MoreGridItem>
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreScreen(
    onOpenDownloads: () -> Unit,
    onOpenLocalStorage: () -> Unit,
    onOpenReadingStats: () -> Unit,
    onOpenGoals: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenCloudSync: () -> Unit,
    onOpenSuggestions: () -> Unit = {},
    onOpenProfile: () -> Unit = {},
    onOpenModeration: () -> Unit = {},
    isSignedIn: Boolean,
    viewModel: MoreViewModel = hiltViewModel()
) {
    val role by viewModel.role.collectAsStateWithLifecycle()
    val canModerate = role in setOf("moderator", "super-admin")

    // UX-04: the flat tile list is grouped into labelled sections. Every tile,
    // icon, colour, subtitle, handler and visibility condition is unchanged —
    // only the grouping (and Moderation moving into the App group) changed.
    // Group titles reuse existing strings only: library_section_title is the sole
    // suitable existing section title, so the Services/App titles stay null until
    // dedicated strings are added (see report) rather than inventing R.string refs.
    val libraryItems = listOf(
        MoreGridItem(Icons.Filled.Download, stringResource(R.string.more_downloads), stringResource(R.string.downloaded_chapters), MangaColors.Cyan, onOpenDownloads),
        MoreGridItem(Icons.Filled.FolderOpen, stringResource(R.string.more_local), stringResource(R.string.more_local_subtitle), MangaColors.GlowPurple, onOpenLocalStorage),
        MoreGridItem(Icons.Filled.AutoAwesome, stringResource(R.string.more_suggestions), stringResource(R.string.manga_you_may_like), MangaColors.Yellow, onOpenSuggestions),
        MoreGridItem(Icons.Filled.BarChart, stringResource(R.string.more_stats), stringResource(R.string.reading_time), MangaColors.Pink, onOpenReadingStats),
        MoreGridItem(Icons.Filled.EmojiEvents, stringResource(R.string.more_goals), stringResource(R.string.track_progress), MangaColors.Yellow, onOpenGoals)
    )
    val serviceItems = buildList {
        if (isSignedIn) {
            add(MoreGridItem(Icons.Filled.Cloud, stringResource(R.string.more_sync), stringResource(R.string.cloud_data), MangaColors.Cyan, onOpenCloudSync))
        }
        add(MoreGridItem(Icons.Filled.Tune, stringResource(R.string.more_sources), stringResource(R.string.str_046), MangaColors.Green, onOpenSources))
    }
    val appItems = buildList {
        if (isSignedIn) {
            add(MoreGridItem(Icons.Filled.Person, stringResource(R.string.more_profile), stringResource(R.string.account_data), MangaColors.Cyan, onOpenProfile))
        }
        add(MoreGridItem(Icons.Filled.Settings, stringResource(R.string.more_settings), stringResource(R.string.customize_app), MangaColors.Muted, onOpenSettings))
        add(MoreGridItem(Icons.Filled.BugReport, stringResource(R.string.more_diagnostics), stringResource(R.string.technical_info), MangaColors.Orange, onOpenDiagnostics))
        if (canModerate) {
            add(MoreGridItem(Icons.Filled.Shield, stringResource(R.string.moderation_title), stringResource(R.string.more_moderation_subtitle), MangaColors.Yellow, onOpenModeration))
        }
    }
    val gridGroups = listOf(
        MoreGroup(titleRes = R.string.library_section_title, items = libraryItems),
        MoreGroup(titleRes = R.string.more_section_services, items = serviceItems),
        MoreGroup(titleRes = R.string.more_section_app, items = appItems)
    )

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.more_title), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 150.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            gridGroups.forEach { group ->
                val titleRes = group.titleRes
                if (titleRes != null && group.items.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = stringResource(titleRes),
                            style = MaterialTheme.typography.titleMedium,
                            color = MangaColors.OnSurface,
                            modifier = Modifier
                                .semantics { heading() }
                                .padding(top = 16.dp, bottom = 4.dp)
                        )
                    }
                }
                items(group.items) { item ->
                    MoreGridCard(item)
                }
            }
        }
    }
}

@Composable
private fun MoreGridCard(item: MoreGridItem) {
    // v8 glass: each entry glows in its own accent color.
    com.exapps.mangaworld.presentation.components.GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f),
        cornerRadius = 20.dp,
        glowColors = listOf(item.color, item.color),
        glowIntensity = 0.5f
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable { item.onClick() }
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(item.color.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    item.icon,
                    contentDescription = null,
                    tint = item.color,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                item.title,
                style = MaterialTheme.typography.titleSmall,
                color = MangaColors.OnSurface,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(4.dp))
            Text(
                item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MangaColors.OnSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = 16.sp
            )
        }
    }
}
