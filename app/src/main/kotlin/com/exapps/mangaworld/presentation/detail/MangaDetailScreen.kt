package com.exapps.mangaworld.presentation.detail
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.lifecycle.compose.LifecycleResumeEffect

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.presentation.components.*
import com.exapps.mangaworld.presentation.theme.rememberDominantColor
import com.exapps.mangaworld.presentation.webview.WebViewSolverActivity
import com.exapps.mangaworld.presentation.theme.LocalizedText
import com.exapps.mangaworld.presentation.theme.MangaColors

@Composable
fun MangaDetailScreen(
    source: SourceId,
    slug: String,
    rawSourceId: String = source.value,
    onChapterClick: (chapterUrl: String, mangaId: String) -> Unit,
    onOpenCommunity: (mangaId: String) -> Unit,
    onOpenChapterCommunity: (mangaId: String, chapterUrl: String) -> Unit,
    onOpenOtherSource: (sourceId: String, slug: String) -> Unit,
    onBack: () -> Unit,
    viewModel: MangaDetailViewModel = hiltViewModel()
) {
    LaunchedEffect(slug, source) { viewModel.load(slug, source, rawSourceId) }
    // Wave 2: foreground-return recovery — reload only when nothing loaded
    // and no load is in flight (latched first load after process death).
    LifecycleResumeEffect(Unit) {
        viewModel.ensureDetailLoaded()
        onPauseOrDispose { }
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val communityEnabled = !BuiltinSourceIds.isLocal(rawSourceId) && !slug.startsWith("imported_")

    // Cache sorted chapters to avoid recomputation on every recomposition
    val sortedChapters = remember(state.manga, state.readChapters, state.readingProgress, state.downloadedChapters, state.chaptersReversed) {
        viewModel.sortedChapters()
    }

    // Memoized filtered list — getFilteredChapters() re-sorts + re-filters the
    // whole chapter list, so it must never run bare during recomposition.
    val filteredChapters = remember(
        state.manga, state.readChapters, state.readingProgress,
        state.downloadedChapters, state.chaptersReversed, state.chapterSearchQuery
    ) { viewModel.getFilteredChapters() }

    // Launcher for Cloudflare WebView solver
    val cfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val cookies = result.data?.getStringExtra(WebViewSolverActivity.RESULT_COOKIES).orEmpty()
            val domain  = result.data?.getStringExtra(WebViewSolverActivity.EXTRA_DOMAIN).orEmpty()
            if (cookies.isNotBlank() && domain.isNotBlank()) {
                viewModel.onCloudflareSolved(domain, cookies)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(MangaColors.Background)) {
        when {
            state.isLoading && state.manga == null -> DetailShimmer()
            state.cloudflareUrl != null && state.manga == null -> CloudflareRequired(
                onSolve = {
                    cfLauncher.launch(
                        android.content.Intent(ctx, WebViewSolverActivity::class.java).apply {
                            putExtra(WebViewSolverActivity.EXTRA_URL, state.cloudflareUrl)
                            putExtra(WebViewSolverActivity.EXTRA_DOMAIN, state.cloudflareDomain ?: "")
                        }
                    )
                }
            )
            state.error != null && state.manga == null -> DetailError(
                state.error!!, onRetry = { viewModel.retry() }
            )
            state.manga != null -> DetailContent(
                manga = state.manga!!,
                isFavorite = state.isFavorite,
                readingStatus = state.readingStatus,
                readChapters = state.readChapters,
                chaptersReversed = state.chaptersReversed,
                sortedChapters = sortedChapters,
                filteredChapters = filteredChapters,
                chapterSearchQuery = state.chapterSearchQuery,
                downloadingChapters = state.downloadingChapters,
                isCachedFallback = state.isCachedFallback,
                cacheAgeDays = state.cacheAgeDays,
                showCommunity = communityEnabled,
                isLocalManga = communityEnabled.not(),
                onToggleFav = viewModel::toggleFavorite,
                onSetReadingStatus = viewModel::setReadingStatus,
                onToggleOrder = viewModel::toggleChaptersOrder,
                onDownloadChapter = viewModel::downloadChapter,
                onShowDownloadDialog = viewModel::showDownloadDialog,
                // Local mangaId IS the slug (imported_xxx) — prefixing with the
                // placeholder AZORA id would corrupt it (azora_imported_xxx).
                onOpenCommunity = { onOpenCommunity(if (communityEnabled.not()) slug else "${source.value}_$slug") },
                sourceNames = remember(state.sourceEntry) {
                    state.sourceEntry?.let { mapOf(it.id to it.name) }.orEmpty()
                },
                onOpenChapterCommunity = onOpenChapterCommunity,
                onOpenOtherSource = onOpenOtherSource,
                onShowAddToList = viewModel::showAddToListDialog,
                onShowComparison = viewModel::showSourceComparison,
                onChapterClick = { ch -> onChapterClick(ch.url, ch.mangaId) },
                onChapterSearch = viewModel::updateChapterSearchQuery,
                onToggleChapterRead = viewModel::toggleChapterReadStatus,
                onMarkAllRead = viewModel::markAllChaptersAsRead,
                onMarkAllUnread = viewModel::markAllChaptersAsUnread
            )
        }

        // Back button
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .padding(top = 12.dp, start = 8.dp)
                .align(Alignment.TopStart)
                .background(Color(0x99000000), CircleShape)
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White)
        }
    }

    // Download options dialog
    if (state.showDownloadDialog) {
        DownloadOptionsDialog(
            unreadCount = sortedChapters.count { !it.isRead && !it.isDownloaded },
            allCount = sortedChapters.count { !it.isDownloaded },
            onDownloadAll = viewModel::downloadAllChapters,
            onDownloadUnread = viewModel::downloadUnreadChapters,
            onDismiss = viewModel::hideDownloadDialog
        )
    }

    if (state.showAddToListDialog) {
        AppDialog(
            onDismissRequest = viewModel::hideAddToListDialog,
            title = stringResource(R.string.add_to_list),
            confirmText = stringResource(R.string.close),
            onConfirm = viewModel::hideAddToListDialog,
            confirmColor = MangaColors.Cyan
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // v8 (#9): explicit confirmation / failure feedback.
                    if (state.lastAddedListName.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                null,
                                tint = MangaColors.Green,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                stringResource(R.string.list_add_confirmation, state.lastAddedListName),
                                color = MangaColors.Green,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    if (state.listAddFailed) {
                        Text(
                            stringResource(R.string.list_add_failed),
                            color = MangaColors.Error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (state.userLists.isEmpty()) {
                        Text(
                            stringResource(R.string.create_list_first),
                            color = MangaColors.OnSurfaceVariant
                        )
                    } else {
                        state.userLists.forEach { list ->
                            val alreadyIn = list.id in state.listIdsContainingManga
                            OutlinedButton(
                                onClick = { viewModel.addCurrentMangaToList(list.id) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = MangaColors.SurfaceContainer),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                if (list.coverUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(LocalContext.current)
                                            .data(list.coverUrl)
                                            .crossfade(true)
                                            .build(),
                                        imageLoader = LocalContext.current.imageLoader,
                                        contentDescription = list.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                    )
                                    Spacer(Modifier.width(12.dp))
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        list.name,
                                        color = MangaColors.OnSurface,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (list.description.isNotBlank()) {
                                        Text(
                                            list.description,
                                            color = MangaColors.OnSurfaceVariant,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (alreadyIn) {
                                    // v8 (#9): visible "in list" marker per row.
                                    Icon(
                                        Icons.Filled.CheckCircle,
                                        stringResource(R.string.list_item_added),
                                        tint = MangaColors.Green,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        stringResource(R.string.list_item_added),
                                        color = MangaColors.Green,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
    }

    // Source comparison sheet
    if (state.showSourceComparison) {
        SourceComparisonSheet(
            currentSource = state.sourceEntry,
            currentChapterCount = state.manga?.let { it.totalChapters.coerceAtLeast(it.chapters.size) },
            otherSources = state.sourceComparisons,
            onSourceSelected = { selectedSource, slug -> viewModel.switchSource(selectedSource, slug) },
            onRetrySource = viewModel::retrySourceComparison,
            onDismiss = viewModel::hideSourceComparison
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailContent(
    manga: MangaDetail,
    isFavorite: Boolean,
    readingStatus: String?,
    readChapters: Set<Long>,
    chaptersReversed: Boolean,
    sortedChapters: List<Chapter>,
    filteredChapters: List<Chapter>,
    chapterSearchQuery: String,
    downloadingChapters: Set<Float>,
    showCommunity: Boolean,
    isLocalManga: Boolean = false,
    onToggleFav: () -> Unit,
    onSetReadingStatus: (String?) -> Unit,
    onToggleOrder: () -> Unit,
    onDownloadChapter: (Chapter) -> Unit,
    onShowDownloadDialog: () -> Unit,
    onOpenCommunity: () -> Unit,
    onOpenChapterCommunity: (mangaId: String, chapterUrl: String) -> Unit,
    onOpenOtherSource: (sourceId: String, slug: String) -> Unit,
    onShowAddToList: () -> Unit,
    onShowComparison: () -> Unit,
    onChapterClick: (Chapter) -> Unit,
    sourceNames: Map<String, String>,
    onChapterSearch: (String) -> Unit,
    onToggleChapterRead: (Chapter) -> Unit,
    onMarkAllRead: (List<Chapter>) -> Unit,
    onMarkAllUnread: (List<Chapter>) -> Unit,
    // DB-11 (Slice A2): cache-fallback surfacing (defaults keep previews/other
    // call sites compiling; only the network-load path sets them).
    isCachedFallback: Boolean = false,
    cacheAgeDays: Long = 0
) {
    val ctx = LocalContext.current
    var descExpanded by remember { mutableStateOf(false) }
    var showLibrarySheet by remember { mutableStateOf(false) }
    val dominantColor = rememberDominantColor(manga.coverUrl)
    // "Continue" resumes at the earliest unread chapter BY NUMBER (falls
    // back to chapter 1 when the series has no progress). Independent of
    // display order: sortedChapters is newest-first when chaptersReversed
    // is on (the default), so firstOrNull(unread) picked the
    // highest-numbered unread chapter instead. Previously the CTA always
    // opened the lowest-numbered chapter, ignoring where the reader was.
    val nextChapter = remember(sortedChapters, readChapters) {
        val unread = sortedChapters.filter { ch ->
            ChapterNumberMilli.fromFloat(ch.number)?.let { m -> readChapters.contains(m) } != true
        }
        unread.minByOrNull { it.number } ?: sortedChapters.minByOrNull { it.number }
    }
    val hasProgress = readChapters.isNotEmpty()

    // Replicates the in-lambda cleanPerson guard inside the LazyColumn below
    // (that local fun is scoped to the LazyListScope lambda, so it cannot be
    // reused here): blank / "null" / "{}" / "[]" / leading "{" / "Updating"
    // all count as absent. Needed to compute the scroll offset without
    // duplicating the item structure by eye.
    fun hasCleanPerson(v: String?): Boolean {
        val t = v?.trim().orEmpty()
        return !(t.isBlank() || t == "null" || t == "{}" || t == "[]" || t.startsWith("{") ||
            t.equals("Updating", true))
    }
    val showAdditionalInfo = hasCleanPerson(manga.authorName) ||
        hasCleanPerson(manga.artistName) || manga.alternativeTitles.isNotEmpty()

    val listState = rememberLazyListState()
    // Measured height of the sticky chapter header (px). The scroll below
    // offsets the target row by this much so it lands below the pinned
    // header instead of underneath it. 0 until the header is first composed
    // (it pins — and measures — once the initial jump scrolls past it); the
    // effect then re-runs and corrects the position.
    var stickyHeaderHeightPx by remember { mutableIntStateOf(0) }
    // On open (with reading progress), jump straight to the first-unread
    // chapter. The offset mirrors the LazyColumn item structure above the
    // chapter rows exactly: header (1) + actions LazyRow (1) + optional
    // genres / description / additional-info / related (1 each) + chapter
    // header/search (1). If items are added above the chapter list, this
    // offset MUST be updated to match or the scroll lands on the wrong row.
    // The sticky header is still one item in that count; its height is
    // compensated separately via scrollOffset below.
    LaunchedEffect(nextChapter?.url, hasProgress, stickyHeaderHeightPx) {
        if (!hasProgress || chapterSearchQuery.isNotEmpty()) return@LaunchedEffect
        val target = nextChapter ?: return@LaunchedEffect
        val chapterIndex = filteredChapters.indexOfFirst { it.url == target.url && it.number == target.number }
        if (chapterIndex < 0) return@LaunchedEffect
        var offset = 2
        if (manga.genres.isNotEmpty()) offset++
        if (manga.description.isNotEmpty()) offset++
        if (showAdditionalInfo) offset++
        if (manga.relatedManga.isNotEmpty()) offset++
        offset++ // chapter header/search item
        val targetIndex = offset + chapterIndex
        val totalItems = offset + filteredChapters.size + 1 // + trailing spacer item
        if (targetIndex in 0 until totalItems) {
            listState.scrollToItem(targetIndex, scrollOffset = stickyHeaderHeightPx)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        // ── Header ──────────────────────────────────────────────────────────
        item {
            // v8 (#3): the old fixed 356dp box left a large empty blur band above
            // the info panel. Wrap content instead — the panel defines the height,
            // the blurred cover backdrop still fills it edge to edge.
            Box(Modifier.fillMaxWidth()) {
                AsyncImage(
                    model = ImageRequest.Builder(ctx).data(manga.coverUrl).crossfade(true).withFirebaseTrace("detail_cover").build(),
                    imageLoader = ctx.imageLoader,
                    contentDescription = null, contentScale = ContentScale.Crop,
                    // matchParentSize: track the panel-defined box size WITHOUT
                    // participating in measurement — a fillMaxSize child inside
                    // a wrap-content Box would inflate it to the whole screen.
                    modifier = Modifier.matchParentSize().blur(28.dp)
                )
                Box(
                    Modifier.matchParentSize().background(
                        Brush.verticalGradient(
                            listOf(
                                (dominantColor ?: MangaColors.PrimaryDim).copy(alpha = 0.78f),
                                MangaColors.Background.copy(alpha = 0.74f),
                                MangaColors.Background
                            ),
                            startY = 0f, endY = Float.POSITIVE_INFINITY
                        )
                    )
                )
                NeonGlassPanel(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    shape = RoundedCornerShape(26.dp),
                    cornerRadius = 26.dp
                ) {
                    Row(
                        Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(ctx).data(manga.coverUrl).crossfade(true).withFirebaseTrace("detail_related_cover").build(),
                            imageLoader = ctx.imageLoader,
                            contentDescription = manga.title, contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(108.dp, 154.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .border(1.dp, MangaColors.OutlineVariant, RoundedCornerShape(18.dp))
                        )
                        Column(Modifier.weight(1f).padding(bottom = 2.dp)) {
                            com.exapps.mangaworld.presentation.theme.LocalizedText(
                                manga.title,
                                style = MaterialTheme.typography.titleLarge,
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TypeBadge(manga.type)
                                StatusBadge(manga.status)
                            }
                            Spacer(Modifier.height(8.dp))
                            if (isLocalManga) {
                                ImportedSourceBadge()
                            } else {
                                SourceBadge(sourceNames[manga.source.value] ?: stringResource(R.string.unknown))
                            }
                            // DB-11: stale-cache note, inside this header item
                            // (a separate LazyColumn item would shift the
                            // scroll-to-chapter offset computed above).
                            if (isCachedFallback) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    stringResource(R.string.detail_cached_fallback, cacheAgeDays),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MangaColors.OnSurfaceVariant
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                // v9.5.7 (audit B1): never show 0 when chapters are loaded
                                // (network path previously never coerced totalChapters).
                                StatItem(Icons.Filled.MenuBook, "${manga.totalChapters.coerceAtLeast(sortedChapters.size)}", stringResource(R.string.chapter))
                                if (manga.views != null) {
                                    StatItem(Icons.Filled.Visibility, manga.views, stringResource(R.string.watch))
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── Action buttons ───────────────────────────────────────────────────
        item {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (nextChapter != null) {
                    item {
                        GradientButton(
                            text = stringResource(
                                if (hasProgress) R.string.continue_reading_action else R.string.read_now
                            ),
                            onClick = { onChapterClick(nextChapter) },
                            modifier = Modifier.widthIn(min = 156.dp).height(52.dp)
                        )
                    }
                    if (hasProgress) {
                        sortedChapters.minByOrNull { it.number }?.let { firstChapter ->
                            item {
                                OutlinedButton(
                                    onClick = { onChapterClick(firstChapter) },
                                    modifier = Modifier.height(52.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MangaColors.OnSurface
                                    ),
                                    border = BorderStroke(1.dp, MangaColors.OutlineVariant)
                                ) {
                                    Text(stringResource(R.string.read_now))
                                }
                            }
                        }
                    }
                }
                item { DetailGlassAction(Icons.Filled.Download, stringResource(R.string.download), MangaColors.Cyan, onShowDownloadDialog) }
                item {
                    DetailGlassAction(
                        Icons.Filled.AutoStories,
                        stringResource(R.string.library_section_title),
                        if (isFavorite) Color.White else MangaColors.PrimaryLight,
                        onClick = { showLibrarySheet = true },
                        active = isFavorite
                    )
                }
                if (showCommunity) {
                    item {
                        DetailGlassAction(
                            Icons.Filled.Forum,
                            stringResource(R.string.community_title),
                            MangaColors.Cyan,
                            onOpenCommunity
                        )
                    }
                }
                // Custom lists live in Firestore — imported manga (disk-only, no
                // stable online identity) must not be added to them.
                if (!isLocalManga) {
                    item { DetailGlassAction(Icons.Filled.PlaylistAdd, stringResource(R.string.add_to_list), MangaColors.PrimaryLight, onShowAddToList) }
                }
                item { DetailGlassAction(Icons.Filled.CompareArrows, stringResource(R.string.compare_sources), MangaColors.Yellow, onShowComparison) }
            }
        }

        // ── Genres ──────────────────────────────────────────────────────────
        if (manga.genres.isNotEmpty()) {
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(bottom = 12.dp)
                ) {
                    items(manga.genres) { g -> GenreChip(label = g, selected = false) }
                }
            }
        }

        // ── Description ──────────────────────────────────────────────────────
        if (manga.description.isNotEmpty()) {
            item {
                NeonGlassPanel(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(18.dp),
                    cornerRadius = 18.dp,
                    glowIntensity = 0.5f
                ) {
                    Column(Modifier.padding(16.dp)) {
                    Text(
                        stringResource(R.string.story), style = MaterialTheme.typography.titleSmall,
                        color = MangaColors.PrimaryLight, fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    com.exapps.mangaworld.presentation.theme.LocalizedText(
                        manga.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MangaColors.OnSurfaceVariant,
                        maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (manga.description.length > 150) {
                        TextButton(onClick = { descExpanded = !descExpanded }) {
                            Text(
                                if (descExpanded) stringResource(R.string.show_less) else stringResource(R.string.view_more),
                                color = MangaColors.Cyan,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                }
            }
        }

        // Defensive (Finding 10): never render raw JSON / "null" / placeholders
        // as person names — scrapers must filter, but the UI never shows "{...}".
        fun cleanPerson(v: String?): String? {
            val t = v?.trim().orEmpty()
            if (t.isBlank() || t == "null" || t == "{}" || t == "[]" || t.startsWith("{") ||
                t.equals("Updating", true)) return null
            return t
        }
        val cleanAuthor = cleanPerson(manga.authorName)
        val cleanArtist = cleanPerson(manga.artistName)
        if (cleanAuthor != null || cleanArtist != null || manga.alternativeTitles.isNotEmpty()) {
            item {
                NeonGlassPanel(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(18.dp),
                    cornerRadius = 18.dp,
                    glowIntensity = 0.5f
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.additional_info), style = MaterialTheme.typography.titleSmall, color = MangaColors.PrimaryLight, fontWeight = FontWeight.Bold)
                        cleanAuthor?.let { InfoRow(stringResource(R.string.author), it) }
                        cleanArtist?.let { InfoRow(stringResource(R.string.artist), it) }
                        if (manga.alternativeTitles.isNotEmpty()) InfoRow(stringResource(R.string.alternative_names), manga.alternativeTitles.joinToString(" • "))
                    }
                }
            }
        }



        if (manga.relatedManga.isNotEmpty()) {
            item {
                GradientDivider(Modifier.padding(horizontal = 16.dp))
                Spacer(Modifier.height(12.dp))
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.similar_works), style = MaterialTheme.typography.titleSmall, color = MangaColors.PrimaryLight, fontWeight = FontWeight.Bold)
                    manga.relatedManga.take(8).forEach { item ->
                        Card(colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                MangaCover(
                                    url = item.coverUrl,
                                    contentDescription = item.title,
                                    modifier = Modifier.size(44.dp, 62.dp).clip(RoundedCornerShape(8.dp))
                                )
                                Column(Modifier.weight(1f)) {
                                    com.exapps.mangaworld.presentation.theme.LocalizedText(
                                        item.title,
                                        color = MangaColors.OnSurface,
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(sourceNames[item.source.value] ?: stringResource(R.string.unknown), color = MangaColors.OnSurfaceVariant)
                                }
                                OutlinedButton(onClick = { onOpenOtherSource(item.source.value, item.slug) }) {
                                    Text(stringResource(R.string.open))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // ── Chapter list header ───────────────────────────────────────────────
        stickyHeader {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MangaColors.Background)
                    .onGloballyPositioned { stickyHeaderHeightPx = it.size.height }
            ) {
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            // Wave 2: start padding reserves the floating back button's
            // footprint (8dp margin + 48dp button + 16dp leading space,
            // mirrored by `start` in RTL) so the docked header title never
            // renders under the circle. Horizontal-only: header height (the
            // measured scroll compensation) and item structure unchanged.
            Row(
                Modifier.fillMaxWidth().padding(PaddingValues(start = 64.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (chapterSearchQuery.isNotBlank()) {
                        stringResource(R.string.chapters_count_filtered_format, filteredChapters.size, sortedChapters.size)
                    } else {
                        stringResource(R.string.fmt_061, sortedChapters.size)
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MangaColors.OnSurface, fontWeight = FontWeight.Bold
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Download all button in header
                    if (sortedChapters.any { !it.isDownloaded }) {
                        TextButton(onClick = onShowDownloadDialog) {
                            Icon(
                                Icons.Filled.DownloadForOffline,
                                null, modifier = Modifier.size(16.dp),
                                tint = MangaColors.Cyan
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(R.string.download),
                                color = MangaColors.Cyan,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                    IconButton(onClick = onToggleOrder, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (chaptersReversed) Icons.Filled.KeyboardArrowDown
                            else Icons.Filled.KeyboardArrowUp,
                            stringResource(R.string.sort), tint = MangaColors.Cyan
                        )
                    }
                }
            }

            // Chapter search bar
            OutlinedTextField(
                value = chapterSearchQuery,
                onValueChange = onChapterSearch,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                placeholder = { Text(stringResource(R.string.search_chapters), style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(18.dp)) },
                trailingIcon = {
                    if (chapterSearchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { onChapterSearch("") },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.cd_clear_query),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MangaColors.Cyan,
                    unfocusedBorderColor = MangaColors.Muted.copy(alpha = 0.3f),
                    cursorColor = MangaColors.Cyan,
                    focusedTextColor = MangaColors.OnSurface,
                    unfocusedTextColor = MangaColors.OnSurface,
                    focusedContainerColor = MangaColors.Surface,
                    unfocusedContainerColor = MangaColors.Surface
                )
            )

            // Mark read/unread buttons. Wave 2 scope: the DISPLAYED chapters
            // (filtered while searching, full list otherwise); counts use the
            // same milli-membership read state as the rows. Both buttons stay
            // laid out and disable at zero (stable layout) instead of the
            // unread button appearing/disappearing.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val scopeChapters = if (chapterSearchQuery.isBlank()) sortedChapters else filteredChapters
                val readCount = scopeChapters.count { ch ->
                    ChapterNumberMilli.fromFloat(ch.number)?.let { readChapters.contains(it) } == true
                }
                val unreadCount = scopeChapters.size - readCount
                TextButton(onClick = { onMarkAllRead(scopeChapters) }, enabled = unreadCount > 0) {
                    Icon(Icons.Filled.DoneAll, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.fmt_066, unreadCount), style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { onMarkAllUnread(scopeChapters) }, enabled = readCount > 0) {
                    Icon(Icons.Filled.RemoveDone, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.fmt_046, readCount), style = MaterialTheme.typography.labelSmall)
                }
            }
            }
        }

        // ── Chapters ─────────────────────────────────────────────────────────
        // Composite key per project rule — blank url+id duplicates must not crash.
        items(filteredChapters, key = { "${manga.source.value}_${it.url.ifBlank { it.id }}_${it.number}" }) { chapter ->
            ChapterItem(
                chapter = chapter,
                isRead = ChapterNumberMilli.fromFloat(chapter.number)?.let { readChapters.contains(it) } == true,
                isDownloading = downloadingChapters.contains(chapter.number),
                onClick = { onChapterClick(chapter) },
                onLongClick = { onToggleChapterRead(chapter) },
                onDownload = { onDownloadChapter(chapter) },
                onOpenChapterComments = if (showCommunity) {
                    { onOpenChapterCommunity("${manga.source.value}_${manga.slug}", chapter.url) }
                } else {
                    null
                }
            )
        }
        item { Spacer(Modifier.height(80.dp)) }
    }

    // Library bottom sheet
    if (showLibrarySheet) {
        LibraryBottomSheet(
            isFavourite = isFavorite,
            currentStatus = readingStatus,
            onToggleFavourite = onToggleFav,
            onSetStatus = onSetReadingStatus,
            onDismiss = { showLibrarySheet = false }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChapterItem(
    chapter: Chapter,
    isRead: Boolean,
    isDownloading: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onDownload: () -> Unit,
    onOpenChapterComments: (() -> Unit)?
) {
    // combinedClickable (not pointerInput): the row must be a real semantic
    // Button so TalkBack/Switch Access can open a chapter, and the read state
    // must be spoken. Long-press stays as the mark-read shortcut.
    val readStateLabel = stringResource(
        if (isRead) R.string.reader_state_read else R.string.reader_state_unread
    )
    val openLabel = stringResource(R.string.cd_open_chapter)
    NeonGlassPanel(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics { stateDescription = readStateLabel }
            .combinedClickable(
                onClickLabel = openLabel,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick
            ),
        shape = RoundedCornerShape(16.dp),
        cornerRadius = 16.dp,
        glowIntensity = 0.4f,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isRead) Color(0x0AFFFFFF) else Color.Transparent)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                if (chapter.coverUrl.isNotBlank()) {
                    MangaCover(
                        url = chapter.coverUrl,
                        contentDescription = chapter.title ?: stringResource(R.string.chapter),
                        modifier = Modifier.size(56.dp, 72.dp).clip(RoundedCornerShape(10.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Box(
                    Modifier.size(8.dp).clip(CircleShape).background(
                        if (isRead) MangaColors.Muted else MangaColors.Primary
                    )
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        stringResource(R.string.fmt_059, chapter.displayNumber),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isRead) MangaColors.Muted else MangaColors.OnSurface,
                        fontWeight = FontWeight.Medium
                    )
                    if (!chapter.title.isNullOrEmpty()) {
                        com.exapps.mangaworld.presentation.theme.LocalizedText(
                            chapter.title, style = MaterialTheme.typography.bodySmall,
                            color = MangaColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val dateLabel = relativeChapterDateLabel(chapter.date, chapter.dateText)
                    if (dateLabel != null) {
                        LocalizedText(dateLabel, style = MaterialTheme.typography.labelSmall, color = MangaColors.Muted)
                    }
                    if (chapter.isPaid) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .background(Color(0x22FFD700), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Filled.Lock, null, modifier = Modifier.size(10.dp), tint = MangaColors.Yellow)
                            Spacer(Modifier.width(3.dp))
                            Text(stringResource(R.string.paid), style = MaterialTheme.typography.labelSmall, color = MangaColors.Yellow)
                        }
                    }
                }

                // Per-chapter download button
                when {
                    isDownloading -> CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = MangaColors.Cyan
                    )
                    chapter.isDownloaded -> Icon(
                        Icons.Filled.DownloadDone, null,
                        modifier = Modifier.size(24.dp), tint = MangaColors.Primary
                    )
                    else -> IconButton(
                        onClick = onDownload,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            Icons.Filled.Download, stringResource(R.string.download_chapter),
                            modifier = Modifier.size(20.dp), tint = MangaColors.Muted
                        )
                    }
                }
                onOpenChapterComments?.let { openComments ->
                    IconButton(onClick = openComments, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Filled.Forum, stringResource(R.string.str_230), modifier = Modifier.size(20.dp), tint = MangaColors.Muted)
                    }
                }
            }
        }
    }
}

// ─── Download options dialog ──────────────────────────────────────────────────

@Composable
private fun DownloadOptionsDialog(
    unreadCount: Int,
    allCount: Int,
    onDownloadAll: () -> Unit,
    onDownloadUnread: () -> Unit,
    onDismiss: () -> Unit
) {
    AppDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.download_options),
        buttons = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (allCount > 0) {
                    Button(
                        onClick = onDownloadAll,
                        colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Primary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.fmt_070, allCount))
                    }
                }
                if (unreadCount > 0) {
                    OutlinedButton(
                        onClick = onDownloadUnread,
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MangaColors.Cyan)
                    ) {
                        Icon(Icons.Filled.BookmarkAdd, null, modifier = Modifier.size(16.dp), tint = MangaColors.Cyan)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.fmt_071, unreadCount), color = MangaColors.Cyan)
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.cancel), color = MangaColors.Muted)
                }
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.choose_chapters_for_offline),
                style = MaterialTheme.typography.bodyMedium,
                color = MangaColors.OnSurfaceVariant
            )
            if (allCount == 0) {
                Text(
                    stringResource(R.string.all_chapters_downloaded),
                    style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.Primary
                )
            }
        }
    }
}

// ─── Helpers ─────────────────────────────────────────────────────────────────

@Composable
private fun StatItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    value: String,
    label: String
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, tint = MangaColors.PrimaryLight, modifier = Modifier.size(14.dp))
        Text("$value $label", style = MaterialTheme.typography.labelSmall, color = MangaColors.OnSurfaceVariant)
    }
}

@Composable
private fun DetailGlassAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
    active: Boolean = false
) {
    // Labelled action tile: icon-only squares hid features like "Compare
    // sources" and "Add to list". The label doubles as the spoken name.
    NeonGlassPanel(
        modifier = Modifier
            .heightIn(min = 64.dp)
            .widthIn(min = 80.dp)
            .clickable(onClickLabel = contentDescription, role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        cornerRadius = 16.dp,
        glowColors = if (active) MangaColors.GradientPurpleCyan else listOf(MangaColors.OutlineVariant, MangaColors.OutlineVariant)
    ) {
        Column(
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
            Text(
                contentDescription,
                style = MaterialTheme.typography.labelSmall,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
        Text(label, color = MangaColors.Muted, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.width(12.dp))
        com.exapps.mangaworld.presentation.theme.LocalizedText(
            value,
            color = MangaColors.OnSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ImportedSourceBadge() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .background(MangaColors.Cyan.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Icon(Icons.Filled.FolderOpen, null, tint = MangaColors.Cyan, modifier = Modifier.size(14.dp))
        Text(
            stringResource(R.string.source_imported),
            style = MaterialTheme.typography.labelSmall,
            color = MangaColors.Cyan,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
internal fun DetailShimmer() {
    LazyColumn(Modifier.fillMaxSize()) {
        item { ShimmerBox(Modifier.fillMaxWidth().height(320.dp)) }
        item { Spacer(Modifier.height(16.dp)) }
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ShimmerBox(Modifier.weight(1f).height(50.dp), RoundedCornerShape(12.dp))
                ShimmerBox(Modifier.size(50.dp), RoundedCornerShape(12.dp))
                ShimmerBox(Modifier.size(50.dp), RoundedCornerShape(12.dp))
            }
            Spacer(Modifier.height(16.dp))
        }
        items(8) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                ShimmerBox(Modifier.size(8.dp), CircleShape)
                Spacer(Modifier.width(12.dp))
                Column {
                    ShimmerBox(Modifier.width(120.dp).height(14.dp), RoundedCornerShape(4.dp))
                    Spacer(Modifier.height(4.dp))
                    ShimmerBox(Modifier.width(80.dp).height(11.dp), RoundedCornerShape(4.dp))
                }
            }
        }
    }
}

@Composable
private fun CloudflareRequired(onSolve: () -> Unit) {
    EmptyState(
        icon = Icons.Filled.Shield,
        title = stringResource(R.string.search_cloudflare_required),
        subtitle = stringResource(R.string.str_452),
        action = {
            GradientButton(
                text = stringResource(R.string.solve_cloudflare),
                onClick = onSolve,
                modifier = androidx.compose.ui.Modifier.padding(horizontal = 32.dp)
            )
        },
        modifier = androidx.compose.ui.Modifier.fillMaxSize()
    )
}

@Composable
private fun DetailError(message: String, onRetry: () -> Unit) {
    EmptyState(
        icon = Icons.Filled.ErrorOutline,
        title = stringResource(R.string.error_generic),
        subtitle = message,
        action = { GradientButton(stringResource(R.string.retry), onRetry) },
        modifier = Modifier.fillMaxSize()
    )
}

// ─── Relative time (wave 2) ──────────────────────────────────────────────────
// Guest-supplied dateText/timeAgo strings are often English ("2 years ago").
// Prefer the epoch every guest also supplies; fall back to parsing the
// English shape; anything else renders verbatim via LocalizedText isolate.

internal enum class RelativeTimeUnit { MINUTES, HOURS, DAYS, MONTHS, YEARS }

internal data class RelativeAmount(val value: Long, val unit: RelativeTimeUnit)

internal fun relativeAmountFromEpoch(epochMs: Long, nowMs: Long): RelativeAmount {
    val diffMs = (nowMs - epochMs).coerceAtLeast(0L)
    val minutes = diffMs / 60_000L
    if (minutes < 60L) return RelativeAmount(minutes.coerceAtLeast(1L), RelativeTimeUnit.MINUTES)
    val hours = minutes / 60L
    if (hours < 24L) return RelativeAmount(hours, RelativeTimeUnit.HOURS)
    val days = hours / 24L
    if (days < 30L) return RelativeAmount(days, RelativeTimeUnit.DAYS)
    if (days < 365L) return RelativeAmount(days / 30L, RelativeTimeUnit.MONTHS)
    return RelativeAmount(days / 365L, RelativeTimeUnit.YEARS)
}

private val ENGLISH_AGO_REGEX = Regex(
    """^\s*(\d+)\s+(seconds?|minutes?|hours?|days?|weeks?|months?|years?)\s+ago\s*$""",
    RegexOption.IGNORE_CASE
)

internal fun parseEnglishRelativeAgo(raw: String): RelativeAmount? {
    val match = ENGLISH_AGO_REGEX.matchEntire(raw) ?: return null
    val n = match.groupValues[1].toLongOrNull() ?: return null
    return when (match.groupValues[2].lowercase()) {
        // No seconds plural: sub-minute reads as the 1-minute one-form.
        "second", "seconds" -> RelativeAmount(1L, RelativeTimeUnit.MINUTES)
        "minute", "minutes" -> RelativeAmount(n.coerceAtLeast(1L), RelativeTimeUnit.MINUTES)
        "hour", "hours" -> RelativeAmount(n.coerceAtLeast(1L), RelativeTimeUnit.HOURS)
        "day", "days" -> RelativeAmount(n.coerceAtLeast(1L), RelativeTimeUnit.DAYS)
        "week", "weeks" -> RelativeAmount((n * 7L).coerceAtLeast(1L), RelativeTimeUnit.DAYS)
        "month", "months" -> RelativeAmount(n.coerceAtLeast(1L), RelativeTimeUnit.MONTHS)
        else -> RelativeAmount(n.coerceAtLeast(1L), RelativeTimeUnit.YEARS)
    }
}

/** Epoch first, English-parse fallback, else null (caller shows raw text). Pure. */
internal fun relativeAmount(epochMs: Long?, rawText: String?, nowMs: Long): RelativeAmount? =
    epochMs?.let { relativeAmountFromEpoch(it, nowMs) } ?: rawText?.let { parseEnglishRelativeAgo(it) }

@Composable
internal fun relativeTimeLabel(amount: RelativeAmount): String {
    val count = amount.value.toInt()
    return when (amount.unit) {
        RelativeTimeUnit.MINUTES -> pluralStringResource(R.plurals.time_ago_minutes, count, amount.value)
        RelativeTimeUnit.HOURS -> pluralStringResource(R.plurals.time_ago_hours, count, amount.value)
        RelativeTimeUnit.DAYS -> pluralStringResource(R.plurals.time_ago_days, count, amount.value)
        RelativeTimeUnit.MONTHS -> pluralStringResource(R.plurals.time_ago_months, count, amount.value)
        RelativeTimeUnit.YEARS -> pluralStringResource(R.plurals.time_ago_years, count, amount.value)
    }
}

@Composable
internal fun relativeChapterDateLabel(epochMs: Long?, rawText: String?): String? {
    val amount = relativeAmount(epochMs, rawText, System.currentTimeMillis())
    if (amount != null) return relativeTimeLabel(amount)
    return rawText?.takeIf { it.isNotBlank() }
}
