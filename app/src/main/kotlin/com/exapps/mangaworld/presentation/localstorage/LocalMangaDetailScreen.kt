package com.exapps.mangaworld.presentation.localstorage
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import com.exapps.mangaworld.core.data.download.DownloadStorage
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.LocalizedText
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class LocalMangaDetailViewModel @Inject constructor(
    private val downloadedMangaDao: DownloadedMangaDao
) : ViewModel() {
    var manga by mutableStateOf<DownloadedMangaEntity?>(null)
        private set
    var chapters by mutableStateOf<List<Pair<String, File>>>(emptyList())
        private set

    fun load(mangaId: String, externalFilesDir: File?) {
        viewModelScope.launch {
            val entity = downloadedMangaDao.get(mangaId)
            manga = entity
            // DB-04: never build a path from the raw mangaId (`../` escapes
            // the downloads root; the plain name also misses canonical
            // hashed dirs). Resolve through DownloadStorage's descent-
            // checked roots instead.
            // DB-09: enumerate the UNION of manga roots (canonical + plain
            // + title legacy) so chapters living in a not-yet-migrated
            // legacy root stay listed beside a canonical dir.
            // DB-10: each listed child must be a chapter directory under
            // one of those roots (title root included).
            val downloadsRoot = File(externalFilesDir, "downloads")
            val roots = DownloadStorage.existingMangaDirectories(downloadsRoot, mangaId, entity?.title)
            chapters = roots.flatMap { root ->
                root.listFiles()
                    ?.filter { dir ->
                        dir.isDirectory && !dir.name.startsWith(".") &&
                            DownloadStorage.isChapterDirectory(downloadsRoot, mangaId, dir, entity?.title)
                    }
                    .orEmpty()
            }
                .sortedBy { it.name?.replace("[^0-9.]".toRegex(), "")?.toFloatOrNull() ?: 0f }
                .mapNotNull { dir -> dir.name?.let { it to dir } }
        }
    }
}

/**
 * Simple detail screen for imported/downloaded manga.
 * Shows available chapters and allows reading them locally.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalMangaDetailScreen(
    mangaId: String,
    onBack: () -> Unit,
    onReadChapter: (mangaId: String, chapterUrl: String) -> Unit = { _, _ -> },
    viewModel: LocalMangaDetailViewModel = hiltViewModel()
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(mangaId) {
        val externalFilesDir = (context.applicationContext as android.app.Application).getExternalFilesDir(null)
        viewModel.load(mangaId, externalFilesDir)
    }

    val manga = viewModel.manga
    val chapters = viewModel.chapters

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(manga?.title ?: stringResource(R.string.local_manga), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        if (manga == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MangaColors.Cyan)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Cover + info
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        manga.localCoverPath?.let { path ->
                            // U-15: exists() is disk IO — hoist out of the
                            // recomposition path (was re-checked every frame).
                            val coverFile = remember(path) { File(path) }
                            if (remember(coverFile) { coverFile.exists() }) {
                                AsyncImage(
                                    model = coverFile,
                                    contentDescription = manga.title,
                                    modifier = Modifier.size(120.dp, 180.dp)
                                        .clip(RoundedCornerShape(MangaCorner.xl)),
                                    contentScale = ContentScale.Crop
                                )
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            LocalizedText(
                                manga.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = MangaColors.OnSurface,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(R.string.fmt_033, manga.downloadedChapters),
                                style = MaterialTheme.typography.bodySmall,
                                color = MangaColors.Cyan
                            )
                            if (manga.description.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                LocalizedText(
                                    manga.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MangaColors.OnSurfaceVariant
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    HorizontalDivider(color = MangaColors.SurfaceHigh)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.chapters),
                        style = MaterialTheme.typography.titleSmall,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (chapters.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.downloads_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MangaColors.Muted,
                            modifier = Modifier.padding(Spacing.xl)
                        )
                    }
                } else {
                    items(chapters, key = { it.first }) { (name, dir) ->
                        val pageCount = dir.listFiles()?.filter {
                            it.isFile && it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp")
                        }?.size ?: 0

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer),
                            shape = RoundedCornerShape(MangaCorner.xl)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().clickable { onReadChapter(mangaId, name) }
                                    .padding(Spacing.lg),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Filled.Article, null, tint = MangaColors.Primary)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    LocalizedText(
                                        name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MangaColors.OnSurface
                                    )
                                    Text(
                                        stringResource(R.string.fmt_043, pageCount),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MangaColors.Muted
                                    )
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MangaColors.Muted)
                            }
                        }
                    }
                }
            }
        }
    }
}
