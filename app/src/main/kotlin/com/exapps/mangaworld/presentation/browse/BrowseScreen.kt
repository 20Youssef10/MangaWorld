package com.exapps.mangaworld.presentation.browse
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.presentation.components.*
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.LocalizedText
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner

@Composable
fun BrowseScreen(
    onMangaClick: (sourceId: String, slug: String) -> Unit,
    viewModel: BrowseViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val pagingItems = viewModel.mangaFlow.collectAsLazyPagingItems()
    val keyboard = LocalSoftwareKeyboardController.current
    var showFilterSheet by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(MangaColors.Background)) {
        // In-place browse search: a real field bound to the VM query, which
        // already feeds the paging filters (debounced at BrowseViewModel) —
        // typing searches the selected source (or all enabled sources when
        // the "all sources" chip is selected) without leaving Browse. The
        // Search tab remains the global search with history/advanced filters.
        // No auto-focus on entry (Search precedent); IME Search just hides
        // the keyboard — history belongs to the Search tab.
        OutlinedTextField(
            value = uiState.query,
            onValueChange = viewModel::setQuery,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.xl, vertical = 10.dp),
            placeholder = { Text(stringResource(R.string.search_manga_hint), color = MangaColors.Muted) },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = MangaColors.Primary) },
            trailingIcon = {
                if (uiState.query.isNotEmpty())
                    IconButton(onClick = { viewModel.setQuery(""); keyboard?.show() }) {
                        Icon(Icons.Filled.Clear, stringResource(R.string.cd_clear_query), tint = MangaColors.Muted)
                    }
            },
            shape = RoundedCornerShape(24.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MangaColors.Primary,
                unfocusedBorderColor = MangaColors.OutlineVariant,
                focusedContainerColor = MangaColors.SurfaceContainer,
                unfocusedContainerColor = MangaColors.SurfaceContainer,
                cursorColor = MangaColors.Primary,
                focusedTextColor = MangaColors.OnSurface,
                unfocusedTextColor = MangaColors.OnSurface
            ),
            singleLine = true,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                imeAction = androidx.compose.ui.text.input.ImeAction.Search
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                onSearch = { keyboard?.hide() }
            )
        )

        // Genre chips
        androidx.compose.foundation.lazy.LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(uiState.genres.size, key = { uiState.genres[it] }) { i ->
                val genre = uiState.genres[i]
                val isAll = genre == stringResource(R.string.browse_all)
                val isSelected = if (isAll) uiState.selectedGenre == null
                                 else uiState.selectedGenre == genre
                GenreChip(
                    label = genre,
                    selected = isSelected,
                    onClick = {
                        viewModel.setGenre(if (isAll) null else genre)
                    }
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        androidx.compose.foundation.lazy.LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = uiState.selectedSource == null,
                    onClick = { viewModel.setSource(null) },
                    label = { Text(stringResource(R.string.search_all_sources)) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MangaColors.Primary,
                        selectedLabelColor = Color.White,
                        containerColor = MangaColors.SurfaceHigh,
                        labelColor = MangaColors.MutedLight
                    )
                )
            }
            items(uiState.sourceEntries.size, key = { uiState.sourceEntries[it].id }) { index ->
                val src = uiState.sourceEntries[index]
                FilterChip(
                    selected = uiState.selectedSource?.value == src.id,
                    onClick = { viewModel.setSource(src.id) },
                    label = { Text(src.name) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MangaColors.Primary,
                        selectedLabelColor = Color.White,
                        containerColor = MangaColors.SurfaceHigh,
                        labelColor = MangaColors.MutedLight
                    )
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        androidx.compose.foundation.lazy.LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(SortBy.entries.size, key = { SortBy.entries[it].name }) { i ->
                val sort = SortBy.entries[i]
                FilterChip(
                    selected = uiState.sortBy == sort,
                    onClick = { viewModel.setSortBy(sort) },
                    label = { Text(stringResource(sort.labelRes)) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MangaColors.Primary,
                        selectedLabelColor = Color.White,
                        containerColor = MangaColors.SurfaceHigh,
                        labelColor = MangaColors.MutedLight
                    )
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        // Filter/Sort row
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { showFilterSheet = true }) {
                Icon(Icons.Filled.FilterList, null,
                    tint = MangaColors.Cyan, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.filter), color = MangaColors.Cyan,
                    style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.fmt_037, pagingItems.itemCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.Muted
                )
                Spacer(Modifier.width(8.dp))
                IconButton(onClick = viewModel::toggleView) {
                    Icon(
                        if (uiState.isGridView) Icons.Filled.ViewList else Icons.Filled.GridView,
                        stringResource(R.string.cd_toggle_view), tint = MangaColors.PrimaryLight
                    )
                }
            }
        }

        // Grid
        when {
            pagingItems.loadState.refresh is LoadState.Error -> EmptyState(
                icon = Icons.Filled.ErrorOutline,
                title = stringResource(R.string.error_retry_hint),
                subtitle = stringResource(R.string.try_later),
                action = {
                    GradientButton(
                        text = stringResource(R.string.retry),
                        onClick = { pagingItems.retry() }
                    )
                },
                modifier = Modifier.fillMaxSize()
            )
            pagingItems.itemCount == 0 &&
                pagingItems.loadState.refresh is LoadState.NotLoading &&
                pagingItems.loadState.append is LoadState.NotLoading -> EmptyState(
                icon = Icons.Filled.SearchOff,
                title = stringResource(R.string.search_empty),
                subtitle = stringResource(R.string.try_different_keywords),
                action = {
                    GradientButton(
                        text = stringResource(R.string.browse_filter_reset),
                        onClick = {
                            viewModel.setQuery("")
                            viewModel.setGenre(null)
                            viewModel.setSource(null)
                            viewModel.setStatus(null)
                            viewModel.setType(null)
                            viewModel.setSortBy(SortBy.entries.first())
                        }
                    )
                },
                modifier = Modifier.fillMaxSize(),
                illustrationRes = R.drawable.ic_empty_moon
            )
            else -> LazyVerticalGrid(
                columns = if (uiState.isGridView) GridCells.Adaptive(minSize = 140.dp) else GridCells.Fixed(1),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Composite key with the positional index: the same manga (same
                // source + slug) can legitimately appear twice in one page window
                // while filters refresh, and duplicate keys crash Lazy grids.
                items(pagingItems.itemCount, key = { i -> pagingItems.peek(i)?.let { "${it.source.value}_${it.slug}_$i" } ?: "item_$i" }) { index ->
                    val manga = pagingItems[index] ?: return@items
                    if (uiState.isGridView) {
                        MangaCard(
                            manga = manga,
                            onClick = { onMangaClick(manga.source.value, manga.slug) }
                        )
                    } else {
                        BrowseListItem(
                            manga = manga,
                            onClick = { onMangaClick(manga.source.value, manga.slug) }
                        )
                    }
                }

                // Loading footer
                pagingItems.apply {
                    when {
                        loadState.append is LoadState.Loading -> {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                MangaLoadingIndicator(Modifier.padding(Spacing.xl))
                            }
                        }
                        loadState.append is LoadState.Error -> {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                TextButton(onClick = { retry() },
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.reload), color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        loadState.refresh is LoadState.Loading && itemCount == 0 -> {
                            items(6, span = { GridItemSpan(1) }) {
                                ShimmerBox(
                                    Modifier.fillMaxWidth().height(220.dp),
                                    RoundedCornerShape(MangaCorner.xl)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Filter bottom sheet
    if (showFilterSheet) {
        FilterBottomSheet(
            currentStatus = uiState.selectedStatus,
            currentType = uiState.selectedType,
            onDismiss = { showFilterSheet = false },
            onApply = { status, type ->
                viewModel.setStatus(status)
                viewModel.setType(type)
                showFilterSheet = false
            }
        )
    }
}

@Composable
private fun BrowseListItem(
    manga: com.exapps.mangaworld.domain.model.MangaItem,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .background(MangaColors.CardBg, RoundedCornerShape(MangaCorner.xl))
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MangaCover(
            url = manga.coverUrl,
            contentDescription = manga.title,
            modifier = Modifier.size(70.dp, 98.dp).clip(RoundedCornerShape(MangaCorner.md))
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            LocalizedText(manga.title, style = MaterialTheme.typography.bodyMedium,
                color = MangaColors.OnSurface, maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (manga.type != com.exapps.mangaworld.domain.model.MangaType.UNKNOWN)
                    TypeBadge(manga.type)
                StatusBadge(manga.status)
            }
            Spacer(Modifier.height(4.dp))
            if (manga.latestChapter != null)
                Text(stringResource(R.string.fmt_059, manga.latestChapter), style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.PrimaryLight)
        }
        if (manga.rating != null)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Filled.Star,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MangaColors.Yellow
                )
                Text(stringResource(R.string.rating_value_format, manga.rating), style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Muted)
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterBottomSheet(
    currentStatus: com.exapps.mangaworld.domain.model.MangaStatus?,
    currentType: com.exapps.mangaworld.domain.model.MangaType?,
    onDismiss: () -> Unit,
    onApply: (com.exapps.mangaworld.domain.model.MangaStatus?, com.exapps.mangaworld.domain.model.MangaType?) -> Unit
) {
    var selectedStatus by remember { mutableStateOf(currentStatus) }
    var selectedType by remember { mutableStateOf(currentType) }

    com.exapps.mangaworld.presentation.components.GlassBottomSheet(
        onDismissRequest = onDismiss
    ) {
        Column(Modifier.padding(horizontal = Spacing.xxl).padding(bottom = Spacing.huge)) {
            Text(stringResource(R.string.filter_results), style = MaterialTheme.typography.titleMedium,
                color = MangaColors.OnSurface, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            Spacer(Modifier.height(16.dp))

            Text(stringResource(R.string.browse_filter_status), style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to stringResource(R.string.browse_all),
                    com.exapps.mangaworld.domain.model.MangaStatus.ONGOING to stringResource(R.string.ongoing),
                    com.exapps.mangaworld.domain.model.MangaStatus.COMPLETED to stringResource(R.string.completed_alt)
                ).forEach { (status, label) ->
                    FilterChip(
                        selected = selectedStatus == status,
                        onClick = { selectedStatus = status },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MangaColors.Primary,
                            selectedLabelColor = Color.White,
                            containerColor = MangaColors.SurfaceHigh,
                            labelColor = MangaColors.MutedLight
                        )
                    )
                }
            }
            Spacer(Modifier.height(16.dp))

            Text(stringResource(R.string.type_category), style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to stringResource(R.string.browse_all),
                    com.exapps.mangaworld.domain.model.MangaType.MANGA to stringResource(R.string.manga),
                    com.exapps.mangaworld.domain.model.MangaType.MANHWA to stringResource(R.string.manhwa)
                ).forEach { (type, label) ->
                    FilterChip(
                        selected = selectedType == type,
                        onClick = { selectedType = type },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MangaColors.Primary,
                            selectedLabelColor = Color.White,
                            containerColor = MangaColors.SurfaceHigh,
                            labelColor = MangaColors.MutedLight
                        )
                    )
                }
            }
            Spacer(Modifier.height(24.dp))

            GradientButton(
                text = stringResource(R.string.browse_filter_apply),
                onClick = { onApply(selectedStatus, selectedType) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { onApply(null, null) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MangaColors.Muted),
                border = BorderStroke(1.dp, MangaColors.OutlineVariant)
            ) {
                Text(stringResource(R.string.browse_filter_reset))
            }
        }
    }
}
