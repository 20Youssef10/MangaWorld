package com.exapps.mangaworld.presentation.detail

import android.content.Context
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.util.CookieCache
import com.exapps.mangaworld.core.data.download.ChapterDownloadWorker
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.data.download.FailedChapterDownload
import com.exapps.mangaworld.core.data.download.PreparedChapterDownload
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.core.firebase.FirebaseTelemetry
import com.exapps.mangaworld.core.firebase.FirebaseTopicManager
import com.exapps.mangaworld.core.source.CloudflareChallengeException
import com.exapps.mangaworld.core.widget.WidgetShortcutCoordinator
import kotlinx.coroutines.flow.first
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.plugins.SourceUiEntry
import com.exapps.mangaworld.core.source.plugins.SourceUiMapper
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.exapps.mangaworld.core.source.wasm.GuestTimeoutException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import javax.inject.Inject

@Immutable
data class DetailUiState(
    val isLoading: Boolean = true,
    val manga: MangaDetail? = null,
    val otherSourceMatches: List<MangaItem> = emptyList(),
    val sourceComparisons: List<SourceComparison> = emptyList(),
    val showSourceComparison: Boolean = false,
    val isFavorite: Boolean = false,
    val readingStatus: String? = null,
    val readChapters: Set<Long> = emptySet(),
    val downloadedChapters: Set<String> = emptySet(),
    val readingProgress: Map<Long, Pair<Int, Int>> = emptyMap(),
    val chaptersReversed: Boolean = true,
    val error: String? = null,
    val downloadingChapters: Set<Float> = emptySet(),
    val showDownloadDialog: Boolean = false,
    val cloudflareUrl: String? = null,
    val cloudflareDomain: String? = null,
    val userLists: List<CustomUserList> = emptyList(),
    val showAddToListDialog: Boolean = false,
    /** Lists that already contain the current manga — drives the "Added" label (v8 #9). */
    val listIdsContainingManga: Set<String> = emptySet(),
    /** Name of the list the manga was just added to; empty hides the banner (v8 #9). */
    val lastAddedListName: String = "",
    val listAddFailed: Boolean = false,
    val chapterSearchQuery: String = "",
    /** Resolved display entry for the loaded source (null for local rows). */
    val sourceEntry: SourceUiEntry? = null,
    /**
     * DB-11 (Slice A2): true when the shown detail came from the repository's
     * cache fallback (network failed) rather than a fresh fetch;
     * [cacheAgeDays] is that cache row's age in whole days. Both false/0 for
     * fresh and local-disk loads. No TTL refusal — stale cache still serves.
     */
    val isCachedFallback: Boolean = false,
    val cacheAgeDays: Long = 0
)

@HiltViewModel
class MangaDetailViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val mangaRepo: MangaRepository,
    private val libraryRepo: LibraryRepository,
    private val communityRepository: CommunityRepository,
    private val settingsRepo: SettingsRepository,
    private val downloadQueueManager: DownloadQueueManager,
    private val firebaseSyncManager: FirebaseSyncManager,
    private val firebaseTopicManager: FirebaseTopicManager,
    private val widgetShortcutCoordinator: WidgetShortcutCoordinator,
    private val analyticsManager: FirebaseAnalyticsManager,
    private val firebaseTelemetry: FirebaseTelemetry,
    private val sourceUiMapper: SourceUiMapper,
    private val sourceRegistry: SourceRegistry,
    /**
     * Injected, never `Dispatchers.IO` hardcoded (F-1, 2026-10-18): a real IO hop
     * escapes the test scheduler, so `advanceUntilIdle()` does not wait for it. The
     * test then finished, `Dispatchers.resetMain()` restored the Android Main
     * dispatcher, and the resuming IO coroutine hit "Main dispatcher had failed to
     * initialize" — killing the coroutine on a worker thread and surfacing as
     * `UncaughtExceptionsBeforeTest` in whichever unrelated test ran next.
     */
    @com.exapps.mangaworld.core.di.IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _state = MutableStateFlow(DetailUiState())
    val state: StateFlow<DetailUiState> = _state.asStateFlow()

    private var currentMangaId: String = ""
    private var currentSource: SourceId = SourceId("azora")
    private var currentSlug: String = ""
    private var currentRawSourceId: String = ""

    // One job for the network fetch, one for the ongoing observers
    private var loadJob: Job? = null
    private var observersJob: Job? = null
    private var batchPreparationJob: Job? = null

    // Wave 2 source-comparison flight: retained so hide/re-show cancels the
    // previous sweep instead of racing it; semaphore bounds concurrent guest
    // work to the WASM pool size (GuestContract.GUEST_THREADS = 2) so queued
    // calls don't burn their guest timeouts waiting.
    private var comparisonJob: Job? = null
    private var comparisonSources: List<SourceId> = emptyList()
    private var comparisonMangaTitle: String = ""
    private val comparisonSemaphore = Semaphore(2)

    fun load(slug: String, source: SourceId, rawSourceId: String = source.value) {
        // Skip if already loaded and nothing changed
        if (slug == currentSlug && source == currentSource
            && !_state.value.isLoading
            && _state.value.manga != null
            && _state.value.error == null
        ) return

        currentSlug = slug
        currentSource = source
        currentRawSourceId = rawSourceId        // For imported/downloaded manga, the slug IS the mangaId (starts with "imported_")
        currentMangaId = if (slug.startsWith("imported_")) slug else "${source.value}_$slug"
        _state.update { it.copy(sourceEntry = sourceUiMapper.entry(rawSourceId)) }

        // Cancel previous work (including infinite collectors)
        observersJob?.cancel()
        loadJob?.cancel()
        batchPreparationJob?.cancel()

        // Imported manga is always local. Downloaded online manga still loads its remote detail
        // so the screen can show the complete chapter catalogue and merely overlay offline state.
        // rawSourceId == "local" means it was routed from LocalStorageScreen for imported manga.
        val isLocalManga = rawSourceId == "local" || rawSourceId == "imported"
            || slug.startsWith("imported_")
        if (isLocalManga) {
            loadFromLocalDisk(slug, source)
            return
        }

        loadJob = viewModelScope.launch {
            val hasData = _state.value.manga != null
            _state.update {
                it.copy(isLoading = !hasData, error = null, isCachedFallback = false, cacheAgeDays = 0)
            }

            // DB-11 (Slice A2): stamp the detail-cache row BEFORE the fetch;
            // after a successful load an unchanged stamp means the repository
            // served its cache fallback (a fresh fetch re-inserts the row).
            // Read/written through the manager facade (census); no TTL refusal.
            val cachedAtBefore = withContext(ioDispatcher) {
                suspendRunCatching { downloadQueueManager.mangaCacheCachedAt(currentMangaId) }.getOrNull()
            }
            // Wave 2 latch close: the repository can still THROW out of its
            // Result contract (e.g. cache-row toDetail mapping). An uncaught
            // throw here cancelled this coroutine with isLoading latched true
            // (eternal shimmer, no retry surface). Fold every non-cancellation
            // throw into the ordinary failure path below; genuine caller
            // cancellation still propagates (structured concurrency).
            val detailResult = try {
                mangaRepo.getMangaDetail(slug, source)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val fallbackAgeDays = if (detailResult.isSuccess) {
                withContext(ioDispatcher) {
                    suspendRunCatching {
                        downloadQueueManager.mangaCacheFallbackAgeDays(currentMangaId, cachedAtBefore)
                    }.getOrNull()
                }
            } else null

            detailResult
                .onSuccess { detail ->
                    firebaseTelemetry.setActiveSource(detail.source.value)
                    // Preserve cached chapters when network returns empty
                    val cachedChapters = _state.value.manga?.chapters
                    val chapters = if (detail.chapters.isEmpty() && !cachedChapters.isNullOrEmpty()
                    ) cachedChapters else detail.chapters

                    _state.update {
                        it.copy(
                            isLoading = false, manga = detail.copy(chapters = chapters),
                            isCachedFallback = fallbackAgeDays != null,
                            cacheAgeDays = fallbackAgeDays ?: 0
                        )
                    }
                    analyticsManager.logMangaViewed(
                        mangaId = currentMangaId,
                        sourceId = detail.source.value,
                        genres = detail.genres,
                        chapterCount = detail.totalChapters
                    )

                    // Start all infinite-flow observers in a single cancellable job
                    observersJob?.cancel()
                    observersJob = viewModelScope.launch {
                        val mangaId = currentMangaId   // capture before any re-load

                        launch {
                            libraryRepo.observeLibraryEntry(mangaId).collect { entry ->
                                _state.update {
                                    it.copy(
                                        isFavorite = entry?.isFavorite == true,
                                        readingStatus = entry?.readingStatus
                                    )
                                }
                            }
                        }
                        launch {
                            libraryRepo.getReadChapters(mangaId)
                                .collect { read ->
                                    _state.update { it.copy(readChapters = read) }
                                    // Re-fetch reading progress whenever read chapters change
                                    val progress = libraryRepo.getReadingProgressMap(mangaId)
                                    _state.update { it.copy(readingProgress = progress) }
                                }
                        }
                        launch {
                            val downloaded = withContext(ioDispatcher) {
                                chapters.filter { ch ->
                                    downloadQueueManager.isChapterDownloaded(mangaId, ch.url)
                                }.map { it.url }.toSet()
                            }
                            _state.update { it.copy(downloadedChapters = downloaded) }
                        }
                        launch {
                            downloadQueueManager.observeTasks()
                                .map { tasks ->
                                    tasks.asSequence()
                                        .filter { it.mangaId == mangaId }
                                        .map { it.id to it.status }
                                        .sortedBy { it.first }
                                        .toList()
                                }
                                .distinctUntilChanged()
                                .collect { refreshDownloadedSet(mangaId) }
                        }
                        launch {
                            val matches = loadOtherSourceMatches(detail)
                            _state.update { it.copy(otherSourceMatches = matches) }
                        }
                        launch {
                            communityRepository.observeUserLists().collect { lists ->
                                _state.update { it.copy(userLists = lists) }
                            }
                        }
                    }
                }
                .onFailure { e ->
                    // Preserve offline reading when the source is unavailable, without making
                    // local metadata the default source for every downloaded online manga.
                    viewModelScope.launch {
                        if (hasLocalData(currentMangaId)) {
                            loadFromLocalDisk(slug, source)
                        } else {
                            _state.update {
                                it.copy(
                                    isLoading = false,
                                    error = if (it.manga == null) context.getString(R.string.download_error) else null,
                                    cloudflareUrl = if (e is CloudflareChallengeException) e.targetUrl else null,
                                    cloudflareDomain = if (e is CloudflareChallengeException) e.domain else null
                                )
                            }
                        }
                    }
                }
        }
    }

    /**
     * Wave 2 resume recovery (screen fires this from LifecycleResumeEffect):
     * restart the load only when nothing is loaded and no load is in flight.
     * Loaded content is never refreshed by a mere foreground return; a
     * latched/failed first load (process-death restore, guest timeout) gets
     * exactly one fresh attempt per resume.
     */
    fun ensureDetailLoaded() {
        if (_state.value.manga != null) return
        if (loadJob?.isActive == true) return
        if (currentSlug.isBlank()) return
        load(currentSlug, currentSource, currentRawSourceId)
    }

    /**
     * Reloads using the exact slug/source/rawSourceId of the original request, so
     * retrying an imported ("local") load re-checks disk instead of hitting the
     * AZORA fallback source over the network.
     */
    fun retry() {
        if (currentSlug.isBlank()) return
        _state.update { it.copy(manga = null) }
        load(currentSlug, currentSource, currentRawSourceId)
    }

    /** Check whether a manga directory with metadata.json exists on disk. */
    private suspend fun hasLocalData(mangaId: String): Boolean = withContext(ioDispatcher) {
        // DB-09: any existing root (canonical + legacy) carrying metadata
        // counts — including the title-based legacy root, named by the
        // downloaded row (Slice A2 title-first; manager facade, no new DAO
        // import), so a title-only library is not reported missing.
        val title = suspendRunCatching { downloadQueueManager.getDownloadedManga(mangaId) }
            .getOrNull()?.title?.takeIf { it.isNotBlank() }
        downloadQueueManager.getMangaDirPaths(mangaId, title)
            .any { dir -> File(dir, "metadata.json").exists() }
    }

    /**
     * Load a manga from the local filesystem (metadata.json + chapter dirs).
     * Used for imported manga and downloaded manga that already exist on disk.
     */
    private fun loadFromLocalDisk(slug: String, source: SourceId) {
        loadJob = viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            // Metadata read + recursive directory scans belong on IO (M-review).
            withContext(ioDispatcher) {
            try {
                // DB-09: union over every existing manga root (canonical +
                // legacy plain), widened with the title-based legacy root.
                // Slice A2 title-first: the title comes from the downloaded
                // row BEFORE enumeration (manager facade), so a manga living
                // ONLY under a title-based root is found on the first pass —
                // previously the empty-first-pass early return fired before
                // any metadata title could widen the search.
                val rowTitle = suspendRunCatching { downloadQueueManager.getDownloadedManga(currentMangaId) }
                    .getOrNull()?.title?.takeIf { it.isNotBlank() }
                var mangaDirPaths = downloadQueueManager.getMangaDirPaths(currentMangaId, rowTitle)
                if (mangaDirPaths.isEmpty()) {
                    _state.update { it.copy(isLoading = false, error = context.getString(R.string.local_folder_missing)) }
                    return@withContext
                }
                val firstMetadata = mangaDirPaths.asSequence()
                    .map { path -> File(path, "metadata.json") }
                    .firstOrNull { it.exists() }
                val metadataTitle = firstMetadata?.let { meta ->
                    runCatching { JSONObject(meta.readText()).optString("title", "") }
                        .getOrDefault("")
                }?.takeIf { it.isNotBlank() }
                if (metadataTitle != null) {
                    mangaDirPaths = (mangaDirPaths +
                        downloadQueueManager.getMangaDirPaths(currentMangaId, metadataTitle))
                        .distinct()
                }
                val mangaDir = File(mangaDirPaths.first())

                // Read metadata.json (first root that carries one)
                val metadataFile = firstMetadata ?: File(mangaDir, "metadata.json")
                val json = if (metadataFile.exists()) {
                    JSONObject(metadataFile.readText())
                } else JSONObject()

                val title = json.optString("title", slug)
                val description = json.optString("description", "")
                val genresRaw = json.optJSONArray("genres") ?: JSONArray()
                val genres = (0 until genresRaw.length()).map { genresRaw.getString(it) }
                val totalChaptersFromJson = json.optInt("totalChapters", 0)

                // Scan chapter directories across ALL roots (DB-09 union),
                // de-duplicated by directory name (first root wins).
                val chapterDirs = mangaDirPaths.flatMap { path ->
                        File(path).listFiles()
                            ?.filter { it.isDirectory && File(it, ".completed").exists() }
                            .orEmpty()
                    }
                    .distinctBy { it.name }
                    .sortedBy { dir ->
                        dir.name.replace("[^0-9.]".toRegex(), "").toFloatOrNull() ?: 0f
                    }

                val chapters = chapterDirs.mapIndexed { index, dir ->
                    val chNumber = dir.name.replace("[^0-9.]".toRegex(), "").toFloatOrNull()
                        ?: (index + 1).toFloat()
                    val pageCount = dir.listFiles()
                        ?.count { it.isFile && it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") }
                        ?: 0
                    Chapter(
                        id = "${currentMangaId}_${dir.name}",
                        mangaId = currentMangaId,
                        number = chNumber,
                        title = context.getString(R.string.fmt_059, chNumber.toString()),
                        // chapterUrl = directory name; reader uses getLocalChapterPages(mangaId, chapterUrl)
                        url = dir.name,
                        totalPages = pageCount,
                        isDownloaded = true
                    )
                }

                val coverPath = mangaDirPaths.asSequence()
                    .map { path -> File(path, "cover.jpg") }
                    .firstOrNull { it.exists() } ?: File(mangaDir, "cover.jpg")
                val coverUrl = if (coverPath.exists()) coverPath.toURI().toString() else ""

                val mangaDetail = MangaDetail(
                    id = currentMangaId,
                    slug = slug,
                    title = title,
                    coverUrl = coverUrl,
                    source = source,
                    description = description,
                    genres = genres,
                    totalChapters = totalChaptersFromJson.coerceAtLeast(chapters.size),
                    chapters = chapters,
                    url = ""
                )

                _state.update {
                    it.copy(
                        isLoading = false, manga = mangaDetail,
                        // DB-11: local-disk loads are never cache fallbacks.
                        isCachedFallback = false, cacheAgeDays = 0
                    )
                }

                // Start observers for favourite / read status / download state
                observersJob?.cancel()
                observersJob = viewModelScope.launch {
                    launch {
                        libraryRepo.observeLibraryEntry(currentMangaId).collect { entry ->
                            _state.update {
                                it.copy(
                                    isFavorite = entry?.isFavorite == true,
                                    readingStatus = entry?.readingStatus
                                )
                            }
                        }
                    }
                    launch {
                        libraryRepo.getReadChapters(currentMangaId)
                            .collect { read -> _state.update { it.copy(readChapters = read) } }
                    }
                    launch {
                        val downloaded = withContext(ioDispatcher) {
                            chapters.filter { ch ->
                                downloadQueueManager.isChapterDownloaded(currentMangaId, ch.url)
                            }.map { it.url }.toSet()
                        }
                        _state.update { it.copy(downloadedChapters = downloaded) }
                    }
                    launch {
                        val mangaId = currentMangaId
                        downloadQueueManager.observeTasks()
                            .map { tasks ->
                                tasks.asSequence()
                                    .filter { it.mangaId == mangaId }
                                    .map { it.id to it.status }
                                    .sortedBy { it.first }
                                    .toList()
                            }
                            .distinctUntilChanged()
                            .collect { refreshDownloadedSet(mangaId) }
                    }
                }
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = context.getString(R.string.local_manga_load_error)) }
            }
            } // withContext(ioDispatcher)
        }
    }

    // ─── Favourite ────────────────────────────────────────────────────────────

    fun toggleFavorite() {
        val manga = _state.value.manga ?: return
        viewModelScope.launch {
            if (_state.value.isFavorite) {
                libraryRepo.removeFavorite(currentMangaId)
                suspendRunCatching { firebaseTopicManager.unsubscribeFromManga(currentMangaId) }
            } else {
                libraryRepo.addFavorite(
                    FavoriteManga(
                        mangaId = currentMangaId, slug = manga.slug,
                        title = manga.title, coverUrl = manga.coverUrl,
                        source = manga.source, totalChapters = manga.totalChapters
                    )
                )
                suspendRunCatching { firebaseTopicManager.subscribeToManga(currentMangaId) }
            }
            suspendRunCatching { firebaseSyncManager.pushLocalSnapshot() }
            widgetShortcutCoordinator.refreshWidgets()
        }
    }

    fun setReadingStatus(status: String?) {
        val manga = _state.value.manga ?: return
        viewModelScope.launch {
            // Reading-list membership is independent from favourites. Persist metadata without
            // changing the current favourite state when a list entry is first created.
            if (status != null) {
                libraryRepo.ensureLibraryEntry(
                    FavoriteManga(
                        mangaId = currentMangaId, slug = manga.slug,
                        title = manga.title, coverUrl = manga.coverUrl,
                        source = manga.source, totalChapters = manga.totalChapters,
                        isFavorite = _state.value.isFavorite
                    )
                )
            }
            if (status == null && _state.value.readingStatus == null) return@launch
            // Update status
            libraryRepo.updateReadingStatus(currentMangaId, status)
            _state.update { it.copy(readingStatus = status) }
            suspendRunCatching { firebaseSyncManager.pushLocalSnapshot() }
            widgetShortcutCoordinator.refreshWidgets()
        }
    }

    // ─── Sort ─────────────────────────────────────────────────────────────────

    fun toggleChaptersOrder() = _state.update { it.copy(chaptersReversed = !it.chaptersReversed) }

    fun showAddToListDialog() {
        _state.update { it.copy(showAddToListDialog = true) }
        // Resolve membership up-front so every row can show an accurate
        // "already added" label (v8 #9).
        viewModelScope.launch {
            suspendRunCatching {
                val containing = mutableSetOf<String>()
                _state.value.userLists.forEach { list ->
                    val items = communityRepository.observeListItems(list.id).first()
                    if (items.any { it.mangaId == currentMangaId }) containing += list.id
                }
                _state.update { it.copy(listIdsContainingManga = containing) }
            }
        }
    }
    fun hideAddToListDialog() = _state.update { it.copy(showAddToListDialog = false) }

    fun addCurrentMangaToList(listId: String) {
        // UI hides the entry point for local/imported manga; stay silent here
        // too so a stale dialog callback can never write a disk-only id.
        if (BuiltinSourceIds.isLocal(currentRawSourceId) || currentMangaId.startsWith("imported_")) return
        val manga = _state.value.manga ?: return
        viewModelScope.launch {
            val result = suspendRunCatching {
                communityRepository.addMangaToList(
                    listId,
                    CustomUserListItem(
                        mangaId = currentMangaId,
                        sourceId = manga.source.value,
                        slug = manga.slug,
                        title = manga.title,
                        coverUrl = manga.coverUrl
                    )
                )
            }
            result.onSuccess {
                _state.update {
                    it.copy(
                        listIdsContainingManga = it.listIdsContainingManga + listId,
                        lastAddedListName = it.userLists.firstOrNull { l -> l.id == listId }?.name.orEmpty(),
                        listAddFailed = false
                    )
                }
            }.onFailure {
                _state.update { it.copy(listAddFailed = true) }
            }
        }
    }

    fun clearListFeedback() = _state.update { it.copy(lastAddedListName = "", listAddFailed = false) }

    // ─── Source Comparison ─────────────────────────────────────────────────────

    fun showSourceComparison() {
        val manga = _state.value.manga ?: return
        _state.update { it.copy(showSourceComparison = true) }
        loadSourceComparisons(manga)
    }

    fun hideSourceComparison() {
        // Wave 2: cancel the in-flight sweep so its results can't publish
        // into a reopened sheet (previously only the flag flipped).
        comparisonJob?.cancel()
        _state.update { it.copy(showSourceComparison = false) }
    }

    fun switchSource(sourceId: String, slug: String) {
        val source = SourceId(sourceId)
        _state.update { it.copy(showSourceComparison = false) }
        load(slug, source)
    }

    private fun loadSourceComparisons(manga: MangaDetail) {
        comparisonJob?.cancel()
        comparisonMangaTitle = manga.title
        comparisonJob = viewModelScope.launch {
            // Limit to top 10 sources to avoid overwhelming the network.
            // D7: only user-enabled, normally-serving sources — held,
            // quarantined or disabled plugin rows must not receive live
            // traffic the user never approved.
            val enabled = settingsRepo.getAppSettings().first().enabledSources
            val sourcesToCheck = sourceRegistry.scraperMap().keys
                .filter { it != currentSource.value && it in enabled && isServing(it) }
                .take(MAX_SOURCE_COMPARISONS)
                .map { SourceId(it) }
            comparisonSources = sourcesToCheck

            val comparisons = sourcesToCheck.map { source ->
                SourceComparison(
                    source = sourceUiMapper.entry(source.value)
                        ?: SourceUiEntry(
                            id = source.value, name = source.value,
                            logoRes = 0,
                            engine = com.exapps.mangaworld.core.source.plugins.SourceEngine.CUSTOM,
                            requiresVerification = false, hostHint = ""
                        ),
                    match = null, state = SourceComparisonState.Loading
                )
            }
            _state.update { it.copy(sourceComparisons = comparisons) }

            // Wave 2: rows publish INCREMENTALLY as each source settles (no
            // single awaitAll gate holding every spinner), concurrency is
            // semaphore-bounded to the guest pool, and each source gets its
            // own timeout budget (see SOURCE_COMPARISON_TIMEOUT_MS).
            coroutineScope {
                sourcesToCheck.map { source ->
                    async {
                        val result = loadOneComparison(manga.title, source)
                        updateComparisonRow(result)
                        result
                    }
                }.awaitAll()
            }
        }
    }

    /** One comparison row: search → title match → detail count, distinct failure states. */
    private suspend fun loadOneComparison(title: String, source: SourceId): SourceComparison {
        val entry = comparisonEntry(source.value)
        return comparisonSemaphore.withPermit {
            try {
                val outcome = withTimeoutOrNull(SOURCE_COMPARISON_TIMEOUT_MS) {
                    val result = mangaRepo.searchMangaDirect(title, source)
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        return@withTimeoutOrNull SourceComparison(
                            source = entry, match = null,
                            state = SourceComparisonState.Failed(
                                when (failure) {
                                    is CloudflareChallengeException -> R.string.source_compare_blocked
                                    is GuestTimeoutException -> R.string.source_compare_timeout
                                    else -> R.string.source_compare_search_failed
                                }
                            )
                        )
                    }
                    val match = result.getOrNull()?.firstOrNull { item ->
                        normalizeTitle(item.title).contains(normalizeTitle(title)) ||
                        normalizeTitle(title).contains(normalizeTitle(item.title))
                    }
                    if (match == null) {
                        SourceComparison(entry, null, SourceComparisonState.NoMatch)
                    } else {
                        // Count failure keeps the match clickable (Found with
                        // null count) instead of the old false "0 فصل".
                        val count = mangaRepo.getMangaDetail(match.slug, source)
                            .getOrNull()?.totalChapters?.takeIf { it > 0 }
                        SourceComparison(entry, match, SourceComparisonState.Found(count, match.slug))
                    }
                }
                outcome ?: SourceComparison(
                    entry, null,
                    SourceComparisonState.Failed(R.string.source_compare_timeout)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SourceComparison(
                    entry, null,
                    SourceComparisonState.Failed(R.string.source_compare_search_failed)
                )
            }
        }
    }

    private fun updateComparisonRow(updated: SourceComparison) {
        _state.update { st ->
            st.copy(sourceComparisons = st.sourceComparisons.map {
                if (it.source.id == updated.source.id) updated else it
            })
        }
    }

    /** Wave 2 per-row retry from the sheet's Failed rows. */
    fun retrySourceComparison(sourceId: String) {
        val source = comparisonSources.firstOrNull { it.value == sourceId } ?: return
        val title = comparisonMangaTitle.takeIf { it.isNotBlank() }
            ?: _state.value.manga?.title?.takeIf { it.isNotBlank() } ?: return
        viewModelScope.launch {
            val current = _state.value.sourceComparisons.firstOrNull { it.source.id == sourceId } ?: return@launch
            updateComparisonRow(current.copy(match = null, state = SourceComparisonState.Loading))
            updateComparisonRow(loadOneComparison(title, source))
        }
    }

    /** Display entry for a comparison row (unknown ids render raw, never another source). */
    private fun comparisonEntry(id: String): SourceUiEntry =
        sourceUiMapper.entry(id)
            ?: SourceUiEntry(
                id = id, name = id,
                logoRes = 0,
                engine = com.exapps.mangaworld.core.source.plugins.SourceEngine.CUSTOM,
                requiresVerification = false, hostHint = ""
            )

    private fun normalizeTitle(value: String): String = value.lowercase()
        .replace("[\\u064B-\\u065F]".toRegex(), "")
        .replace("[^\\p{L}\\p{Nd}]".toRegex(), "")

    private suspend fun loadOtherSourceMatches(detail: MangaDetail): List<MangaItem> = coroutineScope {
        val title = detail.title.trim()
        if (title.length < 2) return@coroutineScope emptyList()
        val normalizedTarget = normalizeTitle(title)
        val enabled = settingsRepo.getAppSettings().first().enabledSources
        val results = sourceRegistry.scraperMap().keys.filter {
            it != detail.source.value && it in enabled && isServing(it)
        }.map { SourceId(it) }.map { source ->
            async {
                mangaRepo.searchMangaDirect(title, source).getOrDefault(emptyList())
                    .filter { normalizeTitle(it.title) == normalizedTarget || normalizeTitle(it.title).contains(normalizedTarget) || normalizedTarget.contains(normalizeTitle(it.title)) }
                    .firstOrNull()
            }
        }.awaitAll().filterNotNull()
        results.distinctBy { it.source.value }.take(5)
    }

    /** D7 serving check: registry presence is not consent. */
    private fun isServing(id: String): Boolean =
        sourceUiMapper.entry(id)?.rowState ==
            com.exapps.mangaworld.core.source.plugins.PluginRowState.SERVING

    fun sortedChapters(): List<Chapter> {
        val state = _state.value
        val manga = state.manga ?: return emptyList()
        val sorted = if (state.chaptersReversed)
            manga.chapters.sortedByDescending { it.number }
        else manga.chapters.sortedBy { it.number }

        return sorted.map { ch ->
            val milli = ChapterNumberMilli.fromFloat(ch.number)
            val (savedPage, savedTotal) = milli?.let { state.readingProgress[it] } ?: Pair(0, 0)
            ch.copy(
                isRead = milli != null && state.readChapters.contains(milli),
                readPage = savedPage,
                totalPages = savedTotal,
                isDownloaded = state.downloadedChapters.contains(ch.url)
            )
        }
    }

    // ─── Download ─────────────────────────────────────────────────────────────

    // ─── Cloudflare ──────────────────────────────────────────────────────────────

    /** Called after the user solves the Cloudflare challenge in the WebView. */
    fun onCloudflareSolved(domain: String, cookies: String) {
        CookieCache.put(domain, cookies)
        viewModelScope.launch {
            settingsRepo.saveCookies(domain, cookies)
            delay(300)
            _state.update { it.copy(cloudflareUrl = null, cloudflareDomain = null, error = null) }
            load(currentSlug, currentSource)
        }
    }

    fun showDownloadDialog() = _state.update { it.copy(showDownloadDialog = true) }
    fun hideDownloadDialog() = _state.update { it.copy(showDownloadDialog = false) }

    /** Enqueue a single chapter for download. */
    fun downloadChapter(chapter: Chapter) {
        // Imported has no online source and already lives on disk — downloading
        // would query the AZORA placeholder scraper with a local dir name.
        if (BuiltinSourceIds.isLocal(currentRawSourceId) || currentMangaId.startsWith("imported_")) return
        if (_state.value.downloadingChapters.contains(chapter.number)) return
        _state.update { it.copy(downloadingChapters = it.downloadingChapters + chapter.number) }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    mangaRepo.getChapterPages(chapter.url, currentSource)
                }
                val pages = result.getOrNull().orEmpty()
                if (pages.isEmpty()) {
                    // A-M5: an empty/failed resolution (incl. a Cloudflare
                    // interstitial) must surface, not silently dead-end the
                    // tap. Reuse the existing error + solver state surface.
                    val cf = result.exceptionOrNull() as? CloudflareChallengeException
                    _state.update {
                        it.copy(
                            error = context.getString(R.string.download_error),
                            // F-Detail: a non-Cloudflare failure must not
                            // clear a solver URL an unrelated state is showing.
                            cloudflareUrl = cf?.targetUrl ?: it.cloudflareUrl,
                            cloudflareDomain = cf?.domain ?: it.cloudflareDomain
                        )
                    }
                }
                if (pages.isNotEmpty()) {
                    val wifiOnly = settingsRepo.getAppSettings().first().downloadOnWifiOnly
                    val m = _state.value.manga
                    val srcReferer = pages.firstOrNull()?.headers?.get("Referer")
                        ?.takeIf { it.isNotBlank() }
                        ?: chapter.url
                    // Always create the entity — even if manga detail hasn't loaded yet,
                    // the Local Storage screen needs a DB row to display the download.
                    val metadata = com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity(
                        mangaId = currentMangaId,
                        slug = m?.slug ?: currentSlug,
                        title = m?.title ?: currentSlug,
                        coverUrl = m?.coverUrl ?: "",
                        sourceId = m?.source?.value ?: currentSource.value,
                        totalChapters = m?.totalChapters ?: 0,
                        genresJson = m?.let { org.json.JSONArray(it.genres).toString() } ?: "[]",
                        statusStr = m?.status?.name ?: "UNKNOWN",
                        typeStr = m?.type?.name ?: "UNKNOWN",
                        description = m?.description ?: ""
                    )
                    downloadQueueManager.enqueueAndRun(
                        taskId = "dl_${UUID.randomUUID()}",
                        mangaId = currentMangaId,
                        mangaTitle = m?.title ?: currentSlug,
                        chapterUrl = chapter.url,
                        chapterTitle = chapter.title ?: context.getString(R.string.fmt_059, chapter.displayNumber),
                        pages = pages,
                        wifiOnly = wifiOnly,
                        referer = srcReferer,
                        mangaMetadata = metadata
                    )
                }
            } finally {
                _state.update { it.copy(downloadingChapters = it.downloadingChapters - chapter.number) }
                refreshDownloadedSet()
            }
        }
    }

    /**
     * Resolves pages in a bounded, sequential preparation step, then persists a single durable
     * WorkManager chain for this manga. Resolution failures are represented as retryable rows,
     * rather than silently dropping chapters or flooding WorkManager with individual requests.
     */
    fun downloadChapters(chapters: List<Chapter>) {
        // Imported already lives on disk — no online pages to resolve.
        if (BuiltinSourceIds.isLocal(currentRawSourceId) || currentMangaId.startsWith("imported_")) return
        if (batchPreparationJob?.isActive == true) return
        val manga = _state.value.manga ?: return
        val mangaId = currentMangaId
        val mangaSlug = currentSlug
        val source = currentSource
        val selected = chapters
            .filterNot { it.isDownloaded || it.number in _state.value.downloadingChapters }
            .distinctBy { it.url }
        if (selected.isEmpty()) return

        _state.update { it.copy(downloadingChapters = it.downloadingChapters + selected.map { chapter -> chapter.number }) }
        batchPreparationJob = viewModelScope.launch {
            try {
                val wifiOnly = settingsRepo.getAppSettings().first().downloadOnWifiOnly
                val ready = mutableListOf<PreparedChapterDownload>()
                val failed = mutableListOf<FailedChapterDownload>()

                for (chapter in selected) {
                    ensureActive()
                    val result = withContext(ioDispatcher) {
                        mangaRepo.getChapterPages(chapter.url, source)
                    }
                    val chapterTitle = chapter.title
                        ?: context.getString(R.string.fmt_059, chapter.displayNumber)
                    val pages = result.getOrNull()
                    if (pages.isNullOrEmpty()) {
                        failed += FailedChapterDownload(
                            chapterUrl = chapter.url,
                            chapterTitle = chapterTitle,
                            // M-5: persisted error values are stable tokens,
                            // never localised strings (translated at render).
                            errorMessage = ChapterDownloadWorker.ERROR_DOWNLOAD_FAILED
                        )
                    } else {
                        ready += PreparedChapterDownload(
                            chapterUrl = chapter.url,
                            chapterTitle = chapterTitle,
                            pages = pages,
                            referer = pages.firstOrNull()?.headers?.get("Referer")
                                ?.takeIf { it.isNotBlank() }
                                ?: chapter.url
                        )
                    }
                }

                val metadata = com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity(
                    mangaId = mangaId,
                    slug = manga.slug,
                    title = manga.title,
                    coverUrl = manga.coverUrl,
                    sourceId = source.value,
                    totalChapters = manga.totalChapters,
                    genresJson = org.json.JSONArray(manga.genres).toString(),
                    statusStr = manga.status.name,
                    typeStr = manga.type.name,
                    description = manga.description
                )
                downloadQueueManager.enqueueBatch(
                    mangaId = mangaId,
                    mangaTitle = manga.title,
                    mangaSlug = mangaSlug,
                    sourceId = source.value,
                    ready = ready,
                    failed = failed,
                    wifiOnly = wifiOnly,
                    mangaMetadata = metadata
                )
            } finally {
                if (mangaId == currentMangaId) {
                    _state.update {
                        it.copy(downloadingChapters = it.downloadingChapters - selected.map { chapter -> chapter.number }.toSet())
                    }
                    refreshDownloadedSet(mangaId)
                }
            }
        }
    }

    /** Download every chapter that isn't already downloaded. */
    fun downloadAllChapters() {
        val todo = sortedChapters().filter { !it.isDownloaded }
        downloadChapters(todo)
        hideDownloadDialog()
    }

    /** Download only chapters that are neither read nor already downloaded. */
    fun downloadUnreadChapters() {
        val todo = sortedChapters().filter { !it.isDownloaded && !it.isRead }
        downloadChapters(todo)
        hideDownloadDialog()
    }

    // ─── Chapter Search ─────────────────────────────────────────────────────

    fun updateChapterSearchQuery(query: String) {
        _state.update { it.copy(chapterSearchQuery = query) }
    }

    fun getFilteredChapters(): List<Chapter> {
        val chapters = sortedChapters()
        val query = _state.value.chapterSearchQuery.trim()
        if (query.isEmpty()) return chapters
        return chapters.filter { ch ->
            ch.displayNumber.contains(query, ignoreCase = true) ||
            (ch.title?.contains(query, ignoreCase = true) == true) ||
            ch.number.toString().contains(query)
        }
    }

    // ─── Mark Read/Unread ───────────────────────────────────────────────────

    fun markChapterAsRead(chapter: Chapter) {
        val mangaId = currentMangaId
        viewModelScope.launch {
            libraryRepo.markChapterRead(mangaId, chapter.number)
            ChapterNumberMilli.fromFloat(chapter.number)?.let { milli ->
                _state.update { it.copy(readChapters = it.readChapters + milli) }
            }
        }
    }

    fun markChapterAsUnread(chapter: Chapter) {
        val mangaId = currentMangaId
        viewModelScope.launch {
            libraryRepo.markChapterUnread(mangaId, chapter.number)
            ChapterNumberMilli.fromFloat(chapter.number)?.let { milli ->
                _state.update { it.copy(readChapters = it.readChapters - milli) }
            }
        }
    }

    // Wave 2: scoped mark-all — the screen passes the DISPLAYED chapters
    // (filteredChapters while a chapter search is active, else the full
    // list), so counts, enabled state and effect all describe the same set.
    // Full-list scope reproduces the previous behaviour exactly (union with
    // the whole list / difference of the whole list).
    fun markAllChaptersAsRead(chapters: List<Chapter>) {
        val mangaId = currentMangaId
        if (chapters.isEmpty()) return
        viewModelScope.launch {
            // One batched insert instead of N sequential DAO round-trips.
            libraryRepo.markAllChaptersRead(mangaId, chapters.map { it.number })
            val scopeMilli = chapters.mapNotNull { ch -> ChapterNumberMilli.fromFloat(ch.number) }.toSet()
            _state.update { it.copy(readChapters = it.readChapters + scopeMilli) }
        }
    }

    fun markAllChaptersAsUnread(chapters: List<Chapter>) {
        val mangaId = currentMangaId
        if (chapters.isEmpty()) return
        viewModelScope.launch {
            libraryRepo.markAllChaptersUnread(mangaId, chapters.map { it.number })
            val scopeMilli = chapters.mapNotNull { ch -> ChapterNumberMilli.fromFloat(ch.number) }.toSet()
            _state.update { it.copy(readChapters = it.readChapters - scopeMilli) }
        }
    }

    fun toggleChapterReadStatus(chapter: Chapter) {
        if (ChapterNumberMilli.fromFloat(chapter.number)?.let { _state.value.readChapters.contains(it) } == true) {
            markChapterAsUnread(chapter)
        } else {
            markChapterAsRead(chapter)
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private suspend fun refreshDownloadedSet(mangaId: String = currentMangaId) {
        if (mangaId != currentMangaId) return
        val chapters = _state.value.manga?.chapters ?: return
        val downloaded = withContext(ioDispatcher) {
            chapters.filter { ch ->
                downloadQueueManager.isChapterDownloaded(mangaId, ch.url)
            }.map { it.url }.toSet()
        }
        _state.update { it.copy(downloadedChapters = downloaded) }
    }

    companion object {
        private const val MAX_SOURCE_COMPARISONS = 10

        /**
         * Wave 2 per-source comparison budget. Each guest call is already
         * bounded by `manifest.timeoutMs` (15–30 s across published manifests,
         * enforced in WasmRunner via withTimeout) and a row makes up to two
         * sequential guest calls (search + matched detail), so 60 s ≈ two
         * maximum guest budgets: the VM timeout fires only when queueing or
         * stalls stack beyond what either guest call alone would allow.
         */
        private const val SOURCE_COMPARISON_TIMEOUT_MS = 60_000L
    }
}
