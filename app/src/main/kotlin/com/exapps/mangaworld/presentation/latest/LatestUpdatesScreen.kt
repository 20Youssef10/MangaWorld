package com.exapps.mangaworld.presentation.latest
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.domain.model.LatestChapterItem
import com.exapps.mangaworld.presentation.components.EmptyState
import com.exapps.mangaworld.presentation.components.GradientButton
import com.exapps.mangaworld.presentation.components.MangaCover
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.LocalizedText
import com.exapps.mangaworld.presentation.detail.relativeAmount
import com.exapps.mangaworld.presentation.detail.relativeTimeLabel
import kotlinx.coroutines.flow.update
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue

@Stable
data class LatestUpdatesUiState(
    val isLoading: Boolean = true,
    val allItems: List<LatestChapterItem> = emptyList(),
    val items: List<LatestChapterItem> = emptyList(),
    val readStates: Map<String, Boolean> = emptyMap(),
    val availableSources: List<com.exapps.mangaworld.core.source.plugins.SourceUiEntry> = emptyList(),
    val selectedSource: com.exapps.mangaworld.core.source.plugins.SourceId? = null,
    val unreadOnly: Boolean = false,
    val error: String? = null
)

@Composable
fun LatestUpdatesScreen(
    onBack: () -> Unit,
    onOpenChapter: (sourceId: String, mangaId: String, chapterUrl: String) -> Unit,
    viewModel: LatestUpdatesViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MangaColors.Background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.xl),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = MangaColors.OnSurface)
            }
            Text(
                text = stringResource(R.string.shortcut_latest_short),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MangaColors.OnSurface
            )
            IconButton(onClick = viewModel::refresh) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.update), tint = MangaColors.OnSurface)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.xl),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = state.selectedSource == null,
                onClick = { viewModel.setSource(null) },
                label = { Text(stringResource(R.string.browse_all)) }
            )
            state.availableSources.forEach { src ->
                FilterChip(
                    selected = state.selectedSource?.value == src.id,
                    onClick = { viewModel.setSource(src.id) },
                    label = { Text(src.name) }
                )
            }
            FilterChip(
                selected = state.unreadOnly,
                onClick = { viewModel.setUnreadOnly(!state.unreadOnly) },
                label = { Text(stringResource(R.string.unread)) }
            )
        }

        when {
            state.isLoading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.CircularProgressIndicator(color = MangaColors.Primary)
            }
            state.items.isEmpty() && state.error != null -> EmptyState(
                icon = Icons.Filled.ErrorOutline,
                title = stringResource(R.string.error_retry_hint),
                subtitle = state.error ?: stringResource(R.string.try_later),
                action = {
                    GradientButton(text = stringResource(R.string.retry), onClick = viewModel::refresh)
                },
                modifier = Modifier.fillMaxSize()
            )
            state.items.isEmpty() -> EmptyState(
                icon = Icons.Filled.Refresh,
                title = stringResource(R.string.no_updates_yet),
                subtitle = stringResource(R.string.try_later),
                action = {
                    GradientButton(text = stringResource(R.string.update), onClick = viewModel::refresh)
                },
                modifier = Modifier.fillMaxSize()
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            ) {
                items(state.items, key = { "${it.source.value}_${it.chapterUrl}" }) { item ->
                    // v8 glass row.
                    com.exapps.mangaworld.presentation.components.GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChapter(item.source.value, item.mangaId, item.chapterUrl) },
                        glowColors = listOf(MangaColors.Cyan, MangaColors.Primary),
                        glowIntensity = 0.5f
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MangaCover(
                                url = item.coverUrl,
                                contentDescription = item.mangaTitle,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(MangaCorner.md))
                                    .width(60.dp)
                                    .height(84.dp)
                            )
                            Column(modifier = Modifier.padding(end = Spacing.sm)) {
                                Text(
                                    text = item.mangaTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MangaColors.OnSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.fmt_059, if (item.chapterNumber == item.chapterNumber.toInt().toFloat()) item.chapterNumber.toInt() else item.chapterNumber),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MangaColors.PrimaryLight
                                )
                                // Wave 2: epoch-preferred Arabic relative time;
                                // English guest strings parsed as fallback, else
                                // verbatim via LocalizedText isolate.
                                val latestAmount = relativeAmount(
                                    item.publishedAt,
                                    item.timeAgo.takeIf { it.isNotBlank() },
                                    System.currentTimeMillis()
                                )
                                val latestLabel = if (latestAmount != null) {
                                    relativeTimeLabel(latestAmount)
                                } else {
                                    item.timeAgo.takeIf { it.isNotBlank() }
                                }
                                if (latestLabel != null) {
                                    Spacer(Modifier.height(2.dp))
                                    LocalizedText(
                                        text = latestLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MangaColors.Muted
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
