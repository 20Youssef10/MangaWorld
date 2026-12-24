package com.exapps.mangaworld.presentation.suggestions
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SentimentDissatisfied
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuggestionsScreen(
    onBack: () -> Unit,
    onMangaClick: (sourceId: String, slug: String) -> Unit,
    viewModel: SuggestionsViewModel = hiltViewModel()
) {
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()
    val sourceNames by viewModel.sourceNames.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.str_116), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.loadSuggestions() }) {
                        Icon(Icons.Filled.Refresh, stringResource(R.string.update), tint = MangaColors.Cyan)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                isLoading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = MangaColors.Primary
                    )
                }
                errorMessage != null -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(Spacing.huge),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Filled.SentimentDissatisfied,
                            null,
                            modifier = Modifier.size(64.dp),
                            tint = MangaColors.OutlineVariant
                        )
                        errorMessage?.let { Text(it, color = MangaColors.OnSurfaceVariant) }
                        Button(
                            onClick = { viewModel.loadSuggestions() },
                            colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Primary)
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
                suggestions.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(Spacing.huge),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Filled.Inbox,
                            null,
                            modifier = Modifier.size(64.dp),
                            tint = MangaColors.OutlineVariant
                        )
                        Text(stringResource(R.string.no_suggestions_yet), color = MangaColors.OnSurfaceVariant)
                        Text(stringResource(R.string.str_224), color = MangaColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Text(
                                stringResource(R.string.based_on_reading_taste),
                                style = MaterialTheme.typography.titleSmall,
                                color = MangaColors.OnSurfaceVariant
                            )
                        }
                        items(suggestions) { manga ->
                            SuggestionCard(
                                manga = manga,
                                sourceNames = sourceNames
                            ) {
                                onMangaClick(manga.source.value, manga.slug)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionCard(
    manga: MangaItem,
    sourceNames: Map<String, String>,
    onClick: () -> Unit
) {
    // v8 glass with a warm suggestion glow.
    com.exapps.mangaworld.presentation.components.GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        glowColors = listOf(MangaColors.Yellow, MangaColors.Primary),
        onClick = onClick,
        glowIntensity = 0.5f
    ) {
        Row(
            modifier = Modifier.padding(Spacing.lg),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(manga.coverUrl)
                    .crossfade(true)
                    .build(),
                imageLoader = LocalContext.current.imageLoader,
                contentDescription = manga.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(80.dp, 110.dp)
                    .clip(RoundedCornerShape(MangaCorner.lg))
                    .background(MangaColors.SurfaceContainer)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    manga.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MangaColors.OnSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (manga.genres.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        manga.genres.take(3).forEach { genre ->
                            Text(
                                genre,
                                style = MaterialTheme.typography.labelSmall,
                                color = MangaColors.Cyan,
                                modifier = Modifier
                                    .background(MangaColors.Cyan.copy(alpha = 0.1f), RoundedCornerShape(MangaCorner.xs))
                                    .padding(horizontal = 6.dp, vertical = Spacing.xs)
                            )
                        }
                    }
                }
                manga.rating?.let { rating ->
                    Text(
                        "⭐ ${String.format("%.1f", rating)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MangaColors.Yellow
                    )
                }
                Text(
                    sourceNames[manga.source.value] ?: stringResource(R.string.unknown),
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Muted
                )
            }
        }
    }
}
