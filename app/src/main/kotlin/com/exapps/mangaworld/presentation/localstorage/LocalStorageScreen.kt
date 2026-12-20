package com.exapps.mangaworld.presentation.localstorage
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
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
import com.exapps.mangaworld.core.firebase.withFirebaseTrace
import com.exapps.mangaworld.presentation.components.GradientDivider
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import kotlinx.coroutines.flow.*

@Composable
fun LocalStorageScreen(
    onMangaClick: (sourceId: String, slug: String) -> Unit,
    onImportManga: () -> Unit = {},
    viewModel: LocalStorageViewModel = hiltViewModel()
) {
    val mangas by viewModel.downloadedMangas.collectAsStateWithLifecycle()
    val confirmDelete by viewModel.confirmDelete.collectAsStateWithLifecycle()
    val autoTags by viewModel.autoTags.collectAsStateWithLifecycle()
    val sourceNames by viewModel.sourceNames.collectAsStateWithLifecycle()
    val chapterCounts by viewModel.chapterCounts.collectAsStateWithLifecycle()

    Box(Modifier.fillMaxSize().background(MangaColors.Background)) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.xl),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.FolderOpen, null,
                    tint = MangaColors.Primary, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.local_storage_alt), style = MaterialTheme.typography.titleLarge,
                    color = MangaColors.OnSurface, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onImportManga) {
                    Icon(Icons.Filled.FileUpload, stringResource(R.string.import_label), tint = MangaColors.Cyan)
                }
                if (mangas.isNotEmpty()) {
                    Text(stringResource(R.string.fmt_034, mangas.size), style = MaterialTheme.typography.bodySmall,
                        color = MangaColors.Muted)
                }
            }
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))

            if (mangas.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.padding(Spacing.huge)) {
                        Icon(Icons.Filled.FolderOff, null,
                            modifier = Modifier.size(72.dp), tint = MangaColors.Muted)
                        Text(stringResource(R.string.no_manga_loaded), style = MaterialTheme.typography.titleMedium,
                            color = MangaColors.Muted)
                        Text(stringResource(R.string.downloads_empty_hint),
                            style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = onImportManga,
                            colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan)
                        ) {
                            Icon(Icons.Filled.FileUpload, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.import_external_manga))
                        }
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(mangas, key = { it.mangaId }) { manga ->
                        LocalMangaCard(
                            sourceNames = sourceNames,
                            title = manga.title,
                            coverPath = manga.localCoverPath,
                            coverUrl = manga.coverUrl,
                            sourceId = manga.sourceId,
                            totalChapters = manga.totalChapters,
                            autoTags = autoTags[manga.mangaId].orEmpty(),
                            downloadedChapters = chapterCounts[manga.mangaId] ?: manga.downloadedChapters,
                            onClick = {
                                // All manga (imported + downloaded) go through the regular detail screen
                                // which has local-disk loading support
                                onMangaClick(manga.sourceId, manga.slug)
                            },
                            onDelete = { viewModel.promptDelete(manga.mangaId, manga.title) }
                        )
                    }
                    item { Spacer(Modifier.height(80.dp)) }
                }
            }
        }

        if (confirmDelete != null) {
            AlertDialog(
                onDismissRequest = viewModel::dismissDelete,
                containerColor = MangaColors.Surface,
                icon = {
                    Icon(Icons.Filled.DeleteForever, null,
                        tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(32.dp))
                },
                title = { Text(stringResource(R.string.settings_delete_account_empty), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                text = {
                    Text(stringResource(R.string.str_297, confirmDelete!!.title) + stringResource(R.string.str_003),
                        color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                },
                confirmButton = {
                    Button(onClick = viewModel::confirmDeleteManga,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) { Text(stringResource(R.string.delete)) }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::dismissDelete) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) }
                }
            )
        }
    }
}

@Composable
private fun LocalMangaCard(
    title: String,
    coverPath: String?,
    coverUrl: String,
    sourceId: String,
    totalChapters: Int,
    sourceNames: Map<String, String>,
    autoTags: List<String>,
    downloadedChapters: Int,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val ctx = LocalContext.current
    // v8 (#3) redesigned: glass surface, scrollable tag row (no overflow),
    // quiet overflow-menu delete instead of a permanent red button.
    var showActions by remember { mutableStateOf(false) }
    com.exapps.mangaworld.presentation.components.GlassCard(
        modifier = Modifier.fillMaxWidth(),
        glowColors = MangaColors.GradientPurpleCyan,
        onClick = onClick,
        glowIntensity = 0.5f
    ) {
        Row(Modifier.padding(Spacing.lg), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AsyncImage(
                model = ImageRequest.Builder(ctx).data(coverPath ?: coverUrl)
                    .crossfade(true)
                    .withFirebaseTrace("local_cover")
                    .build(),
                imageLoader = ctx.imageLoader,
                contentDescription = title, contentScale = ContentScale.Crop,
                modifier = Modifier.size(72.dp, 100.dp).clip(RoundedCornerShape(MangaCorner.lg))
                    .background(MangaColors.SurfaceContainer)
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Imported titles have no online source and are often English —
                // align by content so Latin stays left in the RTL layout.
                com.exapps.mangaworld.presentation.theme.LocalizedText(
                    title, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold, color = MangaColors.OnSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )

                // Scrollable tag row — long genre lists previously pushed the
                // layout wide and crushed the rest of the column.
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val sourceLabel = if (com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isLocal(sourceId)) {
                        stringResource(R.string.source_imported)
                    } else {
                        sourceNames[sourceId] ?: stringResource(R.string.unknown)
                    }
                    TagChip(sourceLabel, highlighted = true)
                    autoTags.forEach { tag -> TagChip(tag) }
                }

                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Filled.DownloadDone, null,
                        modifier = Modifier.size(14.dp), tint = MangaColors.Primary)
                    Text(
                        if (totalChapters > 0)
                            stringResource(R.string.fmt_009, downloadedChapters, totalChapters)
                        else stringResource(R.string.fmt_010, downloadedChapters),
                        style = MaterialTheme.typography.bodySmall,
                        color = MangaColors.OnSurfaceVariant
                    )
                }

                if (totalChapters > 0 && downloadedChapters > 0) {
                    LinearProgressIndicator(
                        progress = { (downloadedChapters.toFloat() / totalChapters).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                        color = MangaColors.Primary, trackColor = MangaColors.SurfaceContainer
                    )
                }
            }

            Box {
                IconButton(
                    onClick = { showActions = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.options), modifier = Modifier.size(18.dp),
                        tint = MangaColors.MutedLight)
                }
                DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                        },
                        onClick = { showActions = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun TagChip(label: String, highlighted: Boolean = false) {
    Box(
        Modifier
            .background(
                if (highlighted) MangaColors.Cyan.copy(alpha = 0.14f) else MangaColors.SurfaceContainer,
                RoundedCornerShape(MangaCorner.pill)
            )
            .padding(horizontal = Spacing.md, vertical = 3.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) MangaColors.Cyan else MangaColors.OnSurfaceVariant,
            maxLines = 1
        )
    }
}
