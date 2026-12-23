package com.exapps.mangaworld.presentation.collections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource
import com.exapps.mangaworld.core.firebase.withFirebaseTrace
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.presentation.reader.slugOf
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CollectionDetailScreen(
    collectionId: String,
    onBack: () -> Unit,
    onMangaClick: (sourceId: String, slug: String) -> Unit,
    viewModel: CollectionDetailViewModel = hiltViewModel()
) {
    LaunchedEffect(collectionId) { viewModel.loadCollection(collectionId) }
    val collection by viewModel.collection.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(collection?.name ?: stringResource(R.string.list), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        val mangaIds = collection?.mangaIds ?: emptyList()

        if (mangaIds.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.list_empty), style = MaterialTheme.typography.bodyLarge, color = MangaColors.OnSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.add_manga_from_details), style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 104.dp),
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                items(mangaIds, key = { it }) { mangaId ->
                    CollectionMangaCard(
                        mangaId = mangaId,
                        onMangaClick = { onMangaClick(it.first, it.second) },
                        onRemove = { viewModel.removeMangaFromCollection(collectionId, mangaId) },
                        viewModel = viewModel
                    )
                }
            }
        }
    }
}

@Composable
private fun CollectionMangaCard(
    mangaId: String,
    onMangaClick: (Pair<String, String>) -> Unit,
    onRemove: () -> Unit,
    viewModel: CollectionDetailViewModel
) {
    var cached by remember { mutableStateOf<com.exapps.mangaworld.core.data.local.entity.MangaCacheEntity?>(null) }
    var showRemoveConfirm by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    LaunchedEffect(mangaId) {
        cached = viewModel.getCachedManga(mangaId)
    }

    // FE-01: never split on the first underscore — a source id may legally
    // contain `_`. The cached row's sourceId wins; otherwise resolve by
    // KNOWN legacy prefix (longest match); if the source is genuinely
    // unknown here, keep the FULL mangaId (the slug fallback below does the
    // same) instead of truncating at the first underscore.
    val knownSourceId = cached?.sourceId
        ?: BuiltinSourceIds.ALL
            .filter { known -> mangaId.startsWith("${known}_") }
            .maxByOrNull { it.length }
    val resolvedSlug = cached?.slug
        ?: knownSourceId?.let { slugOf(mangaId, it) }
        ?: mangaId
    val title = cached?.title ?: resolvedSlug
    val coverUrl = cached?.coverUrl ?: ""
    val sourceId = cached?.sourceId ?: knownSourceId ?: mangaId

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                onMangaClick(sourceId to resolvedSlug)
            },
        shape = RoundedCornerShape(MangaCorner.xl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface)
    ) {
        Column(
            modifier = Modifier.padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.7f)
                    .clip(RoundedCornerShape(MangaCorner.md))
                    .background(MangaColors.SurfaceContainer),
                contentAlignment = Alignment.Center
            ) {
                if (coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(ctx).data(coverUrl).crossfade(true).withFirebaseTrace("collection_cover").build(),
                        imageLoader = ctx.imageLoader,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(title.take(2), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                title,
                style = MaterialTheme.typography.labelSmall,
                color = MangaColors.OnSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    if (showRemoveConfirm) {
        AlertDialog(
            onDismissRequest = { showRemoveConfirm = false },
            containerColor = MangaColors.Surface,
            title = { Text(stringResource(R.string.remove_from_list), color = MangaColors.OnSurface) },
            text = { Text(stringResource(R.string.str_049, title) + stringResource(R.string.str_004), color = MangaColors.OnSurfaceVariant) },
            confirmButton = {
                Button(
                    onClick = { showRemoveConfirm = false; onRemove() },
                    colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Error)
                ) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) }
            }
        )
    }
}
