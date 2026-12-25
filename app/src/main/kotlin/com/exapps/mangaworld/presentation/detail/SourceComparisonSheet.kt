package com.exapps.mangaworld.presentation.detail

import androidx.annotation.StringRes
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.core.source.plugins.SourceUiEntry
import com.exapps.mangaworld.presentation.theme.MangaColors

/**
 * Wave 2: per-row comparison outcome. [Found] with a null count means the
 * title matched but the detail fetch failed — the work is available and
 * openable, only its chapter count is unknown (never rendered as "0 فصل").
 */
sealed interface SourceComparisonState {
    data object Loading : SourceComparisonState
    data class Found(val chapterCount: Int?, val slug: String?) : SourceComparisonState
    data object NoMatch : SourceComparisonState
    data class Failed(@StringRes val reasonRes: Int) : SourceComparisonState
}

data class SourceComparison(
    val source: SourceUiEntry,
    val match: MangaItem?,
    val state: SourceComparisonState = SourceComparisonState.Loading
)

@Composable
fun SourceComparisonSheet(
    currentSource: SourceUiEntry?,
    currentChapterCount: Int?,
    otherSources: List<SourceComparison>,
    onSourceSelected: (String, String) -> Unit,
    onRetrySource: (String) -> Unit,
    onDismiss: () -> Unit
) {
    com.exapps.mangaworld.presentation.components.GlassBottomSheet(
        onDismissRequest = onDismiss
    ) {
        // Wave 2: scrollable LazyColumn (the old plain Column clipped every
        // row past the sheet height — 11 rows guaranteed overflow) with the
        // navigation-bar inset reserved so the last row clears the gesture
        // bar in edge-to-edge layout.
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.compare_sources),
                        style = MaterialTheme.typography.titleLarge,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.Bold
                    )
                    Icon(
                        Icons.Filled.CompareArrows,
                        contentDescription = null,
                        tint = MangaColors.Cyan
                    )
                }
            }

            item(key = "subtitle") {
                Text(
                    stringResource(R.string.choose_source_to_read),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MangaColors.OnSurfaceVariant
                )
            }

            // Current source: already loaded by the detail screen — Found
            // with the known chapter count, never re-searched (VM excludes
            // it) and never rendered as unavailable.
            currentSource?.let { entry ->
                item(key = "current") {
                    SourceCard(
                        source = entry,
                        isCurrentSource = true,
                        state = SourceComparisonState.Found(currentChapterCount, slug = null),
                        onClick = null,
                        onRetry = null
                    )
                }
            }

            items(otherSources, key = { it.source.id }) { comparison ->
                SourceCard(
                    source = comparison.source,
                    isCurrentSource = false,
                    state = comparison.state,
                    onClick = comparison.match?.let { match ->
                        { onSourceSelected(comparison.source.id, match.slug) }
                    },
                    onRetry = { onRetrySource(comparison.source.id) }
                )
            }
        }
    }
}

@Composable
private fun SourceCard(
    source: SourceUiEntry,
    isCurrentSource: Boolean,
    state: SourceComparisonState,
    onClick: (() -> Unit)?,
    onRetry: (() -> Unit)?
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clickable(onClick = onClick)
                else Modifier
            ),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrentSource) MangaColors.Cyan.copy(alpha = 0.1f)
            else MangaColors.SurfaceContainer
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        source.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.Bold
                    )
                    if (isCurrentSource) {
                        Text(
                            stringResource(R.string.str_005),
                            style = MaterialTheme.typography.labelSmall,
                            color = MangaColors.Cyan
                        )
                    }
                }
                Text(
                    source.hostHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.OnSurfaceVariant
                )
            }

            when (state) {
                SourceComparisonState.Loading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = MangaColors.Cyan,
                        strokeWidth = 2.dp
                    )
                }
                is SourceComparisonState.Found -> {
                    Column(horizontalAlignment = Alignment.End) {
                        if (state.chapterCount != null) {
                            Text(
                                stringResource(R.string.fmt_017, state.chapterCount),
                                style = MaterialTheme.typography.labelMedium,
                                color = MangaColors.Cyan,
                                fontWeight = FontWeight.Bold
                            )
                        } else {
                            Text(
                                stringResource(R.string.available),
                                style = MaterialTheme.typography.labelMedium,
                                color = MangaColors.Cyan,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (onClick != null) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = stringResource(R.string.select),
                                tint = MangaColors.Cyan,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
                SourceComparisonState.NoMatch -> {
                    Text(
                        stringResource(R.string.source_compare_no_match),
                        style = MaterialTheme.typography.labelSmall,
                        color = MangaColors.Muted
                    )
                }
                is SourceComparisonState.Failed -> {
                    Column(horizontalAlignment = Alignment.End) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Warning,
                                contentDescription = null,
                                tint = MangaColors.Error,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                stringResource(state.reasonRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MangaColors.Error
                            )
                        }
                        if (onRetry != null) {
                            TextButton(onClick = onRetry) {
                                Text(stringResource(R.string.retry), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
