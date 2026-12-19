package com.exapps.mangaworld.presentation.reader

import android.content.Context
import coil3.asDrawable
import coil3.network.httpHeaders
import coil3.network.NetworkHeaders
import coil3.request.allowHardware
import coil3.request.SuccessResult
import com.exapps.mangaworld.R

import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.ImagePrefetcher
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.data.ReadingPositionSyncManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.firebase.AchievementEventReporter
import com.exapps.mangaworld.core.data.toDetail
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.data.download.ChapterDownloadWorker
import com.exapps.mangaworld.core.data.download.ChapterCleanupWorker
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.widget.WidgetShortcutCoordinator
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * U-36: typed chapter-load failure. Replaces the old stringly-typed protocol
 * (`startsWith("CLOUDFLARE_REQUIRED|")` + `split("|")` in ReaderScreen) —
 * the UI branches on the sealed type, so a future error kind cannot be
 * silently rendered as a generic message. [message] carries the localized
 * text for generic failures; Cloudflare carries the solver payload instead
 * (its UI copy is fixed, it only needs domain + URL).
 */
@Immutable
sealed interface ReaderLoadError {
    val message: String

    @Immutable
    data class Cloudflare(val domain: String, val url: String) : ReaderLoadError {
        override val message: String = ""
    }

    @Immutable
    data class Failure(override val message: String) : ReaderLoadError
}

@Immutable
data class ReaderChapterRange(
    val chapterUrl: String = "",
    val chapterNumber: Float? = null,
    val chapterTitle: String? = null,
    val startIndex: Int = 0,
    val endIndexExclusive: Int = 0
)

@Immutable
data class ReaderUiState(
    val isLoading: Boolean = true,
    val pages: List<ChapterPage> = emptyList(),
    val currentPage: Int = 0,
    val totalPages: Int = 0,    // Kotatsu-style continuous scroll: one flat deque of pages in reading
    // order. Ranges map global indices back to their owning chapter so the
    // counter, slider, progress and read-marks stay PER-CHAPTER (never a
    // combined total), while scrolling never breaks across chapters.
    val chapterRanges: List<ReaderChapterRange> = emptyList(),
    /** Full chapter list in ASC reading order — neighbor lookup by index. */
    val allChapters: List<Chapter> = emptyList(),
    /** Position inside the CURRENT chapter (0-based). Drives counter/slider. */
    val pageInChapter: Int = 0,
    val chapterPageCount: Int = 0,
    val isAppendingNextChapter: Boolean = false,
    val showControls: Boolean = true,
    val readerMode: ReaderMode = ReaderMode.VERTICAL_SCROLL,
    /** Audit 10.6: pending one-time reading-direction suggestion (null = none). */
    val modeSuggestion: ReaderMode? = null,
    /** Audit 10.6: sources whose one-time suggestion is already spent. */
    val modeSuggestedSources: Set<String> = emptySet(),
    val fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    val brightness: Float = 1.0f,
    val error: ReaderLoadError? = null,
    val chapterUrl: String = "",
    /**
     * Chapter-load generation, bumped on every loadChapter reset. The UI keys
     * scroll/pager state on it so opening another chapter always starts from
     * its own restored position instead of reusing the previous chapter's
     * scroll offset (which then "corrected" itself with a visible jump).
     * Continuous-scroll appends never bump it, so the list is preserved.
     */
    val loadId: Long = 0L,
    val chapterNumber: Float? = null,
    val chapterTitle: String? = null,
    val mangaId: String = "",
    val downloadInProgress: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadMessage: String? = null,
    val activeDownloadTaskId: String? = null,
    val downloadOnWifiOnly: Boolean = true,
    val incognitoMode: Boolean = false,
    val imageFilter: ReaderImageFilter = ReaderImageFilter.NONE,
    val hapticsEnabled: Boolean = true,
    val smartPrefetchEnabled: Boolean = true,
    val secureReaderEnabled: Boolean = false,
    val keepScreenOn: Boolean = true,
    val showPageNumber: Boolean = true,
    val pageSpacing: Int = 0,
    val volumeButtonPageTurn: Boolean = false,
    val doubleTapZoom: Boolean = true,
    // Horizontal-mode tap-zone actions (persisted via ReaderSettings.tap*).
    // Defaults preserve the historical routing: side taps turn pages
    // (reading-direction aware), centre tap toggles the chrome.
    val tapLeftAction: TapAction = TapAction.PREV_PAGE,
    val tapRightAction: TapAction = TapAction.NEXT_PAGE,
    val tapMiddleAction: TapAction = TapAction.TOGGLE_CONTROLS,
    val prevChapterUrl: String? = null,
    val nextChapterUrl: String? = null,
    val bookmarkedPages: Set<Int> = emptySet(),
    val pageNotes: Map<Int, String> = emptyMap(),
    val liveReaders: Int = 0,
    val currentPageReactions: List<ReaderReaction> = emptyList(),
    val autoOpenNextChapter: Boolean = false,
    val showLiveReadersOverlay: Boolean = false,
    val showReactionOverlay: Boolean = false,
    val dualPageLandscape: Boolean = false,
    val webtoonAutoStitch: Boolean = true,
    val spoilerCollapseDefault: Boolean = true,
    val chapterComments: List<CommunityComment> = emptyList(),
    /** Typed download-failure signal for the retry affordance — never derive UI from display text. */
    val lastDownloadFailed: Boolean = false,
    val chapterCommentError: String? = null,
    val lastTapNormalizedX: Float = 0.5f,
    val lastTapNormalizedY: Float = 0.5f
)

/**
 * FE-01: mangaId is `<sourceId>_<slug>` and source ids may legally contain
 * `_` (ManifestParser id grammar), so the slug must be stripped by the
 * KNOWN source prefix — never by the first underscore, which truncates
 * slugs of underscore-bearing sources. Falls back to the full id when the
 * prefix is absent (e.g. `imported_…`).
 */
internal fun slugOf(mangaId: String, sourceValue: String): String =
    mangaId.removePrefix("${sourceValue}_").ifBlank { mangaId }

@HiltViewModel
class ReaderViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val mangaRepo: MangaRepository,
    private val libraryRepo: LibraryRepository,
    private val settingsRepo: SettingsRepository,
    private val communityRepository: CommunityRepository,
    private val downloadQueueManager: DownloadQueueManager,
    private val cacheDao: MangaCacheDao,
    private val readingStatsStore: ReadingStatsStore,
    private val achievementReporter: AchievementEventReporter,
    private val imagePrefetcher: ImagePrefetcher,
    private val firebaseSyncManager: FirebaseSyncManager,
    private val widgetShortcutCoordinator: WidgetShortcutCoordinator,
    private val analyticsManager: FirebaseAnalyticsManager,
    private val positionSyncManager: ReadingPositionSyncManager,
    private val imageLoader: coil3.ImageLoader,
    // Injected (not hardcoded) so tests run fully virtual — no real IO/Default
    // threads for polling helpers to race (#1 follow-up).
    @com.exapps.mangaworld.core.di.IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @com.exapps.mangaworld.core.di.DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    private var currentSource: SourceId = SourceId("starz")
    private var sessionCheckpointAt: Long? = null
    /** Bumped on every loadChapter so the UI can key scroll state per chapter load. */
    private var chapterLoadSeq = 0L
    // Scope that outlives viewModelScope cancellation so end-of-session flushes
    // (presence-off, reading-time) actually run from onCleared.
    private val flushScope = CoroutineScope(SupervisorJob() + defaultDispatcher)
    private var annotationsJob: Job? = null
    private var presenceJob: Job? = null
    private var reactionsJob: Job? = null
    private var commentsJob: Job? = null
    private var downloadTaskJob: Job? = null
    private var appendJob: Job? = null
    private var loadJob: Job? = null
    private var pagePersistJob: Job? = null
    private var prefetchedNextChapterUrl: String? = null
    private val inFlightPrefetches = mutableSetOf<String>()
    private var lastReadAnalyticsKey: String? = null
    // SYNC-16: reader-triggered sync gates (in-memory; the hourly startup
    // push and the 12 h worker push remain the flush guarantee, so gating
    // here only DEFERS reader-triggered uploads, never loses them). The
    // gates are checked BEFORE the sync calls — that ordering is the fix:
    // pushLocalSnapshot loads the whole library before its own
    // fingerprint debounce can skip anything.
    private var lastReaderFullPushMs = 0L
    private var lastReaderPositionPushMs = 0L
    private var periodicSaveJob: kotlinx.coroutines.Job? = null
    private val activeDownloadStatuses = setOf("queued", "running", "paused")
    /** U-16: single reactions collector; page flips only update the target. */
    private val reactionsTarget = MutableStateFlow<Triple<String, String, Int>?>(null)
    private var reactionsKey: String? = null

    init {
        viewModelScope.launch {
            settingsRepo.getReaderSettings().collect { settings ->
                _state.update {
                    it.copy(
                        readerMode = settings.mode,
                        fitMode = settings.fitMode,
                        brightness = settings.brightness,
                        incognitoMode = settings.incognitoMode,
                        imageFilter = settings.imageFilter,
                        hapticsEnabled = settings.hapticsEnabled,
                        smartPrefetchEnabled = settings.smartPrefetchEnabled,
                        autoOpenNextChapter = settings.autoOpenNextChapter,
                        showLiveReadersOverlay = settings.showLiveReadersOverlay,
                        showReactionOverlay = settings.showReactionOverlay,
                        dualPageLandscape = settings.dualPageLandscape,
                        webtoonAutoStitch = settings.webtoonAutoStitch,
                        pageSpacing = settings.pageSpacing,
                        volumeButtonPageTurn = settings.volumeButtonPageTurn,
                        doubleTapZoom = settings.doubleTapZoom,
                        tapLeftAction = settings.tapLeftAction,
                        tapRightAction = settings.tapRightAction,
                        tapMiddleAction = settings.tapMiddleAction,
                        showPageNumber = settings.showPageNumber,
                        keepScreenOn = settings.keepScreenOn
                    )
                }
            }
        }
        viewModelScope.launch {
            settingsRepo.getAppSettings().collect { settings ->
                _state.update {
                    it.copy(
                        downloadOnWifiOnly = settings.downloadOnWifiOnly,
                        secureReaderEnabled = settings.secureReaderEnabled,
                        spoilerCollapseDefault = settings.spoilerCollapseDefault
                    )
                }
            }
        }
        // Audit 10.6: seen-set in UiState (not a bare VM field) so the banner
        // guard recomposes correctly when the persisted set lands/changes.
        viewModelScope.launch {
            settingsRepo.getModeSuggestedSources().collect { sources ->
                _state.update { st ->
                    st.copy(
                        modeSuggestedSources = sources,
                        // A source spent elsewhere (silent mark, another
                        // chapter) must never keep a live banner.
                        modeSuggestion = if (currentSource.value in sources) null else st.modeSuggestion
                    )
                }
            }
        }
    }

    fun loadChapter(chapterUrl: String, mangaId: String, source: SourceId, startPage: Int = 0) {
        // U-16: same-chapter early-return — rotation / duplicate LaunchedEffect
        // must not refetch and reset position. Retry paths (error != null,
        // loading, or explicit different startPage intent with empty pages)
        // fall through.
        val cur = _state.value
        if (cur.chapterUrl == chapterUrl && cur.mangaId == mangaId &&
            cur.pages.isNotEmpty() && !cur.isLoading && cur.error == null) {
            return
        }
        if (_state.value.chapterUrl != chapterUrl) {
            finishSessionAsync()
            stopCommunityPresenceAsync(_state.value.mangaId, _state.value.chapterUrl)
            // Audit 10.6: navigating away without acting on a live banner is
            // an implicit dismiss — spend the one-shot for the outgoing
            // source so it can never fire twice or leak into another
            // source's chapter. currentSource still holds the old source here.
            if (_state.value.modeSuggestion != null) {
                persistModeSuggested(currentSource.value)
            }
        }
        currentSource = source
        prefetchedNextChapterUrl = null
        inFlightPrefetches.clear()
        appendJob?.cancel()
        // U-16: cancel previous load so a stale onSuccess cannot overwrite.
        loadJob?.cancel()
        val loadSeq = ++chapterLoadSeq
        _state.update {
            it.copy(
                isLoading = true,
                error = null,
                chapterUrl = chapterUrl,
                loadId = loadSeq,
                mangaId = mangaId,
                pages = emptyList(),
                totalPages = 0,
                currentPage = 0,
                chapterRanges = emptyList(),
                allChapters = emptyList(),
                pageInChapter = 0,
                chapterPageCount = 0,
                isAppendingNextChapter = false,
                nextChapterUrl = null,
                prevChapterUrl = null,
                // Audit 10.6: a new load never inherits the previous chapter's
                // pending suggestion (its seen-mark was spent above if live).
                modeSuggestion = null
            )
        }

        // Imported has no online source — read from disk only, no network.
        // Downloaded (local) keeps its real sourceId so it uses the online path.
        val isImported = mangaId.startsWith("imported_") || BuiltinSourceIds.isLocal(source.value)
        if (isImported) {
            loadJob = viewModelScope.launch {
                val localPages = withContext(ioDispatcher) {
                    downloadQueueManager.getLocalChapterPages(mangaId, chapterUrl)
                }
                if (loadSeq != chapterLoadSeq) return@launch
                if (localPages.isNotEmpty()) {
                    val indexed = localPages.mapIndexed { i, p -> p.copy(index = i) }
                    val chNum = parseFallbackChapterNumber(chapterUrl)
                    // Open always starts on the first page (Finding 1, v9.5.4). Progress
                    // is still saved on every page change, but opening never restores
                    // it — startPage (default 0) is the only entry point for resume
                    // (continue-reading must pass an explicit startPage).
                    val startPageCoerced = startPage.coerceIn(0, maxOf(0, indexed.size - 1))
                    _state.update {
                        it.copy(
                            isLoading = false,
                            pages = indexed,
                            totalPages = indexed.size,
                            currentPage = startPageCoerced,
                            chapterNumber = chNum,
                            chapterRanges = listOf(
                                ReaderChapterRange(
                                    chapterUrl = chapterUrl,
                                    chapterNumber = chNum,
                                    chapterTitle = null,
                                    startIndex = 0,
                                    endIndexExclusive = indexed.size
                                )
                            ),
                            pageInChapter = startPageCoerced,
                            chapterPageCount = indexed.size,
                            downloadMessage = context.getString(R.string.read_offline)
                        )
                    }
                    computeAdjacentLocalChapters(mangaId)
                    // Full ordered chapter list enables unlimited forward chaining.
                    refreshAllChaptersLocal(mangaId)
                    // Imported opens must land in reading history like online ones.
                    // Metadata comes from the downloads table (no manga-cache row
                    // exists for disk-only manga); sourceId stays "imported".
                    if (!_state.value.incognitoMode) {
                        suspendRunCatching {
                            val local = withContext(ioDispatcher) {
                                downloadQueueManager.getDownloadedManga(mangaId)
                            }
                            if (local != null) {
                                libraryRepo.updateReadingHistory(
                                    mangaId = mangaId, slug = local.slug,
                                    title = local.title,
                                    // Coil needs a file:// scheme for disk paths.
                                    coverUrl = local.localCoverPath?.let { "file://$it" }
                                        ?: local.coverUrl,
                                    sourceId = local.sourceId,
                                    chapterNumber = chNum,
                                    chapterUrl = chapterUrl,
                                    totalChapters = local.totalChapters
                                )
                                // SYNC-16: NO full push on chapter open (was
                                // a second full-library push per chapter,
                                // fingerprint always busted by the history
                                // write itself). The history row rides the
                                // gated chapter-end push / hourly / worker.
                            }
                        }
                    }
                    beginSession(mangaId, chapterUrl)
                } else {
                    _state.update { it.copy(isLoading = false, error = ReaderLoadError.Failure(context.getString(R.string.no_pages_loaded))) }
                }
            }
            return
        }

        // Pull remote positions to get latest from other devices.
        // SYNC-16: the manager caches this (15 min/account, in-memory).
        // SYNC-10: a truncated pull is surfaced to telemetry, not discarded.
        viewModelScope.launch {
            val truncated = suspendRunCatching { positionSyncManager.pullRemotePositions() }
                .getOrNull() ?: false
            if (truncated) {
                analyticsManager.logEvent(
                    "position_pull_truncated",
                    mapOf("surface" to "reader_open")
                )
            }
        }
        loadJob = viewModelScope.launch {
            val chapterMeta = resolveChapterMeta(mangaId, chapterUrl, source)
            if (loadSeq != chapterLoadSeq) return@launch
            val localPages = withContext(ioDispatcher) {
                downloadQueueManager.getLocalChapterPages(mangaId, chapterUrl)
            }
            if (loadSeq != chapterLoadSeq) return@launch
            if (localPages.isNotEmpty()) {
                val currentChapterNumber = chapterMeta?.number ?: parseFallbackChapterNumber(chapterUrl)
                val indexed = localPages.mapIndexed { i, p -> p.copy(index = i) }
                // Open always starts on the first page (Finding 1, v9.5.4).
                val localStartPage = startPage.coerceIn(0, maxOf(0, indexed.size - 1))
                _state.update {
                    it.copy(
                        isLoading = false,
                        pages = indexed,
                        totalPages = indexed.size,
                        currentPage = localStartPage,
                        chapterNumber = currentChapterNumber,
                        chapterTitle = chapterMeta?.title,
                        chapterRanges = listOf(
                            ReaderChapterRange(
                                chapterUrl = chapterUrl,
                                chapterNumber = currentChapterNumber,
                                chapterTitle = chapterMeta?.title,
                                startIndex = 0,
                                endIndexExclusive = indexed.size
                            )
                        ),
                        pageInChapter = localStartPage,
                        chapterPageCount = indexed.size,
                        downloadMessage = context.getString(R.string.read_offline)
                    )
                }
                // Audit 10.6: pages are in state — one-shot direction detection.
                indexed.firstOrNull()?.let { maybeSuggestReadingMode(it, chapterUrl, mangaId) }
                observeAnnotations(mangaId, chapterUrl)
                observeCommunity(mangaId, chapterUrl)
                // Neighbor urls by index; full list enables unlimited chaining.
                refreshAllChaptersOnline(mangaId, chapterUrl, source)
                beginSession(mangaId, chapterUrl)
                return@launch
            }
            mangaRepo.getChapterPages(chapterUrl, source)
                .onSuccess { pages ->
                    // U-16: only the latest generation may write state; a
                    // stale fetch (rapid switch) must not clobber position.
                    if (loadSeq != chapterLoadSeq) return@onSuccess
                    // Open always starts on the first page (Finding 1, v9.5.4).
                    val chNum = chapterMeta?.number ?: parseFallbackChapterNumber(chapterUrl)
                    val indexed = pages.mapIndexed { i, p -> p.copy(index = i) }
                    val startPageCoerced = startPage.coerceIn(0, maxOf(0, indexed.size - 1))
                    _state.update {
                        it.copy(
                            isLoading = false,
                            pages = indexed,
                            totalPages = indexed.size,
                            currentPage = startPageCoerced,
                            chapterNumber = chNum,
                            chapterTitle = chapterMeta?.title,
                            chapterRanges = listOf(
                                ReaderChapterRange(
                                    chapterUrl = chapterUrl,
                                    chapterNumber = chNum,
                                    chapterTitle = chapterMeta?.title,
                                    startIndex = 0,
                                    endIndexExclusive = indexed.size
                                )
                            ),
                            pageInChapter = startPageCoerced,
                            chapterPageCount = indexed.size
                        )
                    }
                    // Audit 10.6: pages are in state — one-shot direction detection.
                    indexed.firstOrNull()?.let { maybeSuggestReadingMode(it, chapterUrl, mangaId) }
                    // Update reading history so Library shows last-visited manga
                    if (!_state.value.incognitoMode) {
                        suspendRunCatching {
                            val cached = cacheDao.get(mangaId)
                            if (cached != null) {
                                libraryRepo.updateReadingHistory(
                                    mangaId = mangaId, slug = cached.slug,
                                    title = cached.title, coverUrl = cached.coverUrl,
                                    sourceId = cached.sourceId,
                                    chapterNumber = chNum,
                                    chapterUrl = chapterUrl,
                                    totalChapters = cached.totalChapters ?: 0
                                )
                            }
                        }
                    }
                    observeAnnotations(mangaId, chapterUrl)
                    observeCommunity(mangaId, chapterUrl)
                    refreshAllChaptersOnline(mangaId, chapterUrl, source)
                    beginSession(mangaId, chapterUrl)
                    // SYNC-16: NO full push on chapter open (removed — the
                    // history write above guaranteed a fingerprint miss,
                    // so every open was a full-library push). Chapter-end
                    // pushes are gated at >=15 min; hourly/worker flush.
                    viewModelScope.launch { widgetShortcutCoordinator.refreshWidgetsAndShortcuts() }
                }
                .onFailure { e ->
                    if (loadSeq != chapterLoadSeq) return@onFailure
                    val failure: ReaderLoadError = when {
                        e is CloudflareChallengeException ->
                            ReaderLoadError.Cloudflare(domain = e.domain, url = e.targetUrl)
                        e is com.exapps.mangaworld.core.data.remote.scraper.ChapterLockedException ->
                            ReaderLoadError.Failure(context.getString(R.string.reader_chapter_locked))
                        else -> ReaderLoadError.Failure(context.getString(R.string.download_error))
                    }
                    _state.update { it.copy(isLoading = false, error = failure) }
                }
        }
    }

    fun onCloudflareSolved(domain: String, cookies: String) {
        viewModelScope.launch {
            settingsRepo.saveCookies(domain, cookies)
            delay(300)
            val st = _state.value
            loadChapter(st.chapterUrl, st.mangaId, currentSource)
        }
    }

    /**
     * Global flat position changed (pager page, slider, volume/tap jump, or the
     * vertical list's visible-center). Resolves the owning chapter from the
     * ranges so the counter, progress and read-marks stay PER-CHAPTER while the
     * list itself scrolls continuously across chapters (Kotatsu: ChapterPages +
     * center-position state).
     */
    fun onPageChanged(globalPos: Int) {
        val st = _state.value
        if (st.pages.isEmpty()) return
        val pos = globalPos.coerceIn(0, st.pages.size - 1)
        if (pos == st.currentPage && st.chapterRanges.isNotEmpty()) {
            // Settling on the same index (e.g. a short last page that never
            // reaches the top) must still trigger the bounds preload.
            if (st.autoOpenNextChapter) ensureNextChapter(pos, st)
            else if (st.smartPrefetchEnabled && st.totalPages > 0 && pos >= (st.totalPages / 2)) {
                viewModelScope.launch { prefetchNextChapterIfNeeded(st) }
            }
            return
        }
        val activeRange = st.chapterRanges.firstOrNull { pos in it.startIndex until it.endIndexExclusive }
        val activeChapterUrl = activeRange?.chapterUrl ?: st.chapterUrl
        val activeChapterNumber = activeRange?.chapterNumber ?: st.chapterNumber
        val activeChapterTitle = activeRange?.chapterTitle ?: st.chapterTitle
        val inChapter = if (activeRange != null) pos - activeRange.startIndex else pos
        val chapterTotal = if (activeRange != null) activeRange.endIndexExclusive - activeRange.startIndex else st.totalPages
        val chapterChanged = activeChapterUrl != st.chapterUrl
        _state.update {
            it.copy(
                currentPage = pos,
                chapterUrl = activeChapterUrl,
                chapterNumber = activeChapterNumber,
                chapterTitle = activeChapterTitle,
                pageInChapter = inChapter,
                chapterPageCount = chapterTotal
            )
        }
        // U-16: coalesce page persistence — at most one write per 500ms window.
        // A rapid scroll previously fired ~4 writes per page flip.
        pagePersistJob?.cancel()
        pagePersistJob = viewModelScope.launch {
            delay(500L)
            val cachedNumber = activeChapterNumber
            val chNum = cachedNumber
                ?: (resolveChapterMeta(st.mangaId, activeChapterUrl, currentSource)?.number
                    ?: parseFallbackChapterNumber(activeChapterUrl))
                .also { resolved -> if (cachedNumber == null) _state.update { it.copy(chapterNumber = resolved) } }
            trackReadingTime()
            if (!st.incognitoMode) {
                libraryRepo.saveReadingProgress(st.mangaId, chNum, inChapter, chapterTotal)
                // SYNC-16: position push at most once per 5 min (checked
                // BEFORE the call — pushLocalPositions loads every
                // progress row and sweeps every chunk). The 5-page
                // trigger stays as the attempt cadence inside the gate.
                if (pos % 5 == 0) {
                    val nowMs = System.currentTimeMillis()
                    if (shouldRunGatedSync(nowMs, lastReaderPositionPushMs, READER_POSITION_PUSH_INTERVAL_MS)) {
                        lastReaderPositionPushMs = nowMs
                        suspendRunCatching { positionSyncManager.pushLocalPositions() }
                    }
                }
            }
            // U-16: reuses the single reactions collector (target update only).
            observeReactions(st.mangaId, activeChapterUrl, inChapter)
            if (chapterChanged) {
                // Moved into an appended chapter — annotations, presence and
                // comments follow the visible chapter.
                observeAnnotations(st.mangaId, activeChapterUrl)
                observeCommunity(st.mangaId, activeChapterUrl)
            }
            if (st.smartPrefetchEnabled && st.totalPages > 0 && pos >= (st.totalPages / 2)) {
                prefetchNextChapterIfNeeded(_state.value)
            }
            // Kotatsu bounds preload: fetch the next chapter while a few pages
            // are still left, in EITHER direction-agnostic flat position.
            if (st.autoOpenNextChapter) {
                ensureNextChapter(pos, _state.value)
            }
            val isEndOfItsChapter = activeRange != null && inChapter >= chapterTotal - 1
            if (isEndOfItsChapter) {
                if (!st.incognitoMode) {
                    libraryRepo.markChapterRead(st.mangaId, chNum)
                    achievementReporter.recordChapterRead()
                    readingStatsStore.incrementMangaRead()
                    scheduleAutoCleanupIfNeeded(st.mangaId, activeChapterUrl)
                    // SYNC-16: chapter-end full push at most once per
                    // 15 min, gated BEFORE the call (the manager loads
                    // the whole library before its fingerprint check, so
                    // a post-load gate saves nothing). First chapter end
                    // of the session always pushes (lastReaderFullPushMs
                    // starts at 0); hourly/worker pushes flush the rest.
                    val nowMs = System.currentTimeMillis()
                    if (shouldRunGatedSync(nowMs, lastReaderFullPushMs, READER_FULL_PUSH_INTERVAL_MS)) {
                        lastReaderFullPushMs = nowMs
                        suspendRunCatching { firebaseSyncManager.pushLocalSnapshot() }
                    }
                    val analyticsKey = "${st.mangaId}|$activeChapterUrl|$chNum"
                    if (lastReadAnalyticsKey != analyticsKey) {
                        lastReadAnalyticsKey = analyticsKey
                        analyticsManager.logChapterRead(
                            mangaId = st.mangaId,
                            sourceId = currentSource.value,
                            chapterNumber = chNum,
                            totalPages = chapterTotal,
                            readerMode = st.readerMode.name
                        )
                    }
                }
                widgetShortcutCoordinator.refreshWidgetsAndShortcuts()
            }
        }
    }

    /**
     * Center of the visible range changed (vertical/webtoon list). The center —
     * not the first item — owns the reading position, exactly like Kotatsu's
     * `onCurrentPageChanged(lowerPos, upperPos)`.
     */
    fun onVisibleRangeChanged(firstVisible: Int, lastVisible: Int) {
        val st = _state.value
        if (st.pages.isEmpty()) return
        val center = ((firstVisible + lastVisible) / 2).coerceIn(0, st.pages.size - 1)
        onPageChanged(center)
    }

    /** Bottom slider / chapter seek: page index INSIDE the current chapter. */
    fun seekToPageInChapter(indexInChapter: Int) {
        val st = _state.value
        val range = st.chapterRanges.firstOrNull { it.chapterUrl == st.chapterUrl } ?: return
        val size = range.endIndexExclusive - range.startIndex
        if (size <= 0) return
        onPageChanged(range.startIndex + indexInChapter.coerceIn(0, size - 1))
    }

    /**
     * Kotatsu-style forward chaining: when the reader comes within
     * [BOUNDS_PAGE_OFFSET] of the loaded deque's end, append the next chapter
     * (neighbor by INDEX in the full chapter list — never re-resolved, so the
     * chain is unlimited). The next chapter then reads as a continuation.
     */
    private fun ensureNextChapter(globalPos: Int, st: ReaderUiState) {
        if (!st.autoOpenNextChapter) return
        if (st.isAppendingNextChapter) return
        if (st.totalPages <= 0) return
        if (globalPos < st.totalPages - BOUNDS_PAGE_OFFSET) return
        val lastLoadedUrl = st.chapterRanges.lastOrNull()?.chapterUrl ?: st.chapterUrl
        val next = neighborChapter(lastLoadedUrl, +1) ?: return
        // Already loaded (ranges contain it).
        if (st.chapterRanges.any { it.chapterUrl == next.url }) return
        if (appendJob?.isActive == true) return
        appendJob = viewModelScope.launch {
            _state.update { it.copy(isAppendingNextChapter = true) }
            try {
                val mangaId = st.mangaId
                val isImportedManga = mangaId.startsWith("imported_")
                val fetched: List<ChapterPage> = if (isImportedManga) {
                    withContext(ioDispatcher) {
                        downloadQueueManager.getLocalChapterPages(mangaId, next.url)
                    }
                } else {
                    val local = withContext(ioDispatcher) {
                        downloadQueueManager.getLocalChapterPages(mangaId, next.url)
                    }
                    if (local.isNotEmpty()) local
                    else mangaRepo.getChapterPages(next.url, currentSource).getOrNull().orEmpty()
                }
                if (fetched.isEmpty()) {
                    _state.update { it.copy(isAppendingNextChapter = false) }
                    return@launch
                }
                // Ownership guard: the chapter switched while fetching (prev/
                // next jump, new loadChapter) — appending the old chapter's
                // pages onto the new chapter's deque would corrupt indices,
                // ranges and the reading position. Drop the stale payload.
                val cur = _state.value
                if (cur.mangaId != mangaId || cur.chapterRanges.none { it.chapterUrl == lastLoadedUrl }) {
                    _state.update { it.copy(isAppendingNextChapter = false) }
                    return@launch
                }
                if (cur.chapterRanges.any { it.chapterUrl == next.url }) {
                    _state.update { it.copy(isAppendingNextChapter = false) }
                    return@launch
                }
                val base = cur.pages.size
                val indexed = fetched.mapIndexed { i, p -> p.copy(index = base + i) }
                val newRange = ReaderChapterRange(
                    chapterUrl = next.url,
                    chapterNumber = next.number,
                    chapterTitle = next.title,
                    startIndex = base,
                    endIndexExclusive = base + indexed.size
                )
                _state.update { cur2 ->
                    val combined = cur2.pages + indexed
                    cur2.copy(
                        pages = combined,
                        totalPages = combined.size,
                        chapterRanges = cur2.chapterRanges + newRange,
                        isAppendingNextChapter = false
                    )
                }
                // Advance prev/next pointers from the same index-based list.
                updateAdjacentUrls()
                if (!st.incognitoMode) {
                    // U-26: pass the live filter so prefetch matches the
                    // display request (SMART_CROP transform + software
                    // decode) and warms the memory cache the reader hits.
                    imagePrefetcher.prefetchPages(
                        indexed.take(APPEND_PREFETCH_COUNT),
                        imageFilter = _state.value.imageFilter,
                    )
                }
            } catch (e: CancellationException) {
                // A chapter switch cancels the in-flight append: reset the flag
                // (so later positions can retry) and rethrow — swallowing
                // cancellation breaks structured concurrency.
                _state.update { it.copy(isAppendingNextChapter = false) }
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(isAppendingNextChapter = false) }
            }
        }
    }

    /** Neighbor chapter by index in the full ASC reading-order list. */
    private fun neighborChapter(anchorUrl: String, delta: Int): Chapter? {
        val all = _state.value.allChapters
        if (all.isEmpty()) return null
        val idx = all.indexOfFirst { it.url == anchorUrl }
        if (idx == -1) return null
        return all.getOrNull(idx + delta)
    }

    /** Prev/next button targets, derived from the full list (no re-resolve). */
    private fun updateAdjacentUrls() {
        val st = _state.value
        val firstUrl = st.chapterRanges.firstOrNull()?.chapterUrl ?: st.chapterUrl
        val lastUrl = st.chapterRanges.lastOrNull()?.chapterUrl ?: st.chapterUrl
        _state.update {
            it.copy(
                nextChapterUrl = neighborChapter(lastUrl, +1)?.url,
                prevChapterUrl = neighborChapter(firstUrl, -1)?.url
            )
        }
    }

    /** Full ordered chapter list for online manga (ASC = reading order). */
    private suspend fun refreshAllChaptersOnline(mangaId: String, chapterUrl: String, source: SourceId) {
        val detail = resolveDetailForChapter(mangaId, source) ?: return
        val ordered = detail.chapters.sortedBy { it.number }
        if (ordered.isEmpty()) return
        _state.update { it.copy(allChapters = ordered) }
        updateAdjacentUrls()
        // Already at the tail with auto-next on (e.g. restored progress on the
        // last page)? Kick the bounds preload immediately.
        val st = _state.value
        if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
    }

    /** Full ordered chapter list for imported manga (disk order = reading order). */
    private suspend fun refreshAllChaptersLocal(mangaId: String) {
        try {
            // DB-09: union over every existing manga root (canonical + legacy
            // plain), not just the single resolved root — chapters migrated
            // incompletely would otherwise vanish from the local list.
            val mangaDirPaths = withContext(ioDispatcher) {
                downloadQueueManager.getMangaDirPaths(mangaId)
            }
            val orderedNames = mangaDirPaths.flatMap { path ->
                    java.io.File(path).listFiles()
                        ?.filter { it.isDirectory && java.io.File(it, ".completed").exists() }
                        .orEmpty()
                }
                .distinctBy { it.name }
                .sortedBy { it.name.replace("[^0-9.]".toRegex(), "").toFloatOrNull() ?: 0f }
                .map { it.name }
            if (orderedNames.isEmpty()) return
            val synth = orderedNames.map { name ->
                val num = name.replace("[^0-9.]".toRegex(), "").toFloatOrNull() ?: 0f
                Chapter(
                    id = "${mangaId}_$name",
                    mangaId = mangaId,
                    number = num,
                    title = null,
                    url = name
                )
            }
            _state.update { it.copy(allChapters = synth) }
            updateAdjacentUrls()
            val st = _state.value
            if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
        } catch (_: Exception) { }
    }

    /** Imported: prev/next from the same ordered disk scan. */
    private suspend fun computeAdjacentLocalChapters(mangaId: String) {
        computeAdjacentLocalChaptersFor(mangaId, _state.value.chapterUrl)
        val st = _state.value
        if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
    }

    private suspend fun computeAdjacentLocalChaptersFor(mangaId: String, currentUrl: String) {
        try {
            // Reuse disk scan order from detail (metadata + .completed dirs).
            // DB-09: union over all existing manga roots (see above).
            val mangaDirPaths = withContext(ioDispatcher) {
                downloadQueueManager.getMangaDirPaths(mangaId)
            }
            val ordered = mangaDirPaths.flatMap { path ->
                    java.io.File(path).listFiles()
                        ?.filter { it.isDirectory && java.io.File(it, ".completed").exists() }
                        .orEmpty()
                }
                .distinctBy { it.name }
                .sortedBy { it.name.replace("[^0-9.]".toRegex(), "").toFloatOrNull() ?: 0f }
                .map { it.name }
            val idx = ordered.indexOf(currentUrl)
            _state.update {
                it.copy(
                    nextChapterUrl = if (idx >= 0) ordered.getOrNull(idx + 1) else null,
                    prevChapterUrl = if (idx > 0) ordered.getOrNull(idx - 1) else null
                )
            }
        } catch (_: Exception) { }
    }

    companion object {
        /**
         * Kotatsu-style bounds offset: start loading the next chapter while
         * this many pages are still left, so it is already there when the
         * reader arrives (works for short pages that never fill the screen).
         */
        private const val BOUNDS_PAGE_OFFSET = 5
        /** Prefetch cover/images of freshly appended pages. */
        private const val APPEND_PREFETCH_COUNT = 6

        // ─── SYNC-16 reader sync gates ───────────────────────────────────
        // Pure predicates (companion precedent: shouldPushPosition):
        // first-ever run (lastRunMs == 0) always passes; afterwards a run
        // is allowed only once [intervalMs] has elapsed since the last
        // attempt. A backwards clock reads as "inside the window".

        /** Chapter-end full-library push: at most once per 15 min. */
        internal const val READER_FULL_PUSH_INTERVAL_MS = 15 * 60_000L

        /** Position push: at most once per 5 min. */
        internal const val READER_POSITION_PUSH_INTERVAL_MS = 5 * 60_000L

        internal fun shouldRunGatedSync(nowMs: Long, lastRunMs: Long, intervalMs: Long): Boolean =
            lastRunMs <= 0L || nowMs - lastRunMs >= intervalMs
    }

    fun toggleControls() = _state.update { it.copy(showControls = !it.showControls) }

    /**
     * Webtoon/vertical volume-scroll requests: +1 scrolls forward (toward the
     * chapter end), -1 backward. The list owns its LazyListState, so the VM
     * only emits the direction; WebtoonReader scrolls by viewport and the live
     * center-tracking reconciles currentPage/counter/progress automatically.
     */
    private val _viewportNudges = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val viewportNudges: SharedFlow<Int> = _viewportNudges.asSharedFlow()

    fun requestViewportScroll(direction: Int) {
        _viewportNudges.tryEmit(direction.coerceIn(-1, 1))
    }
    fun setReaderMode(mode: ReaderMode) {
        _state.update { it.copy(readerMode = mode) }
        viewModelScope.launch { settingsRepo.updateReaderMode(mode) }
    }

    // ─── Audit 10.6: one-time reading-direction suggestion ───────────────────
    // First page aspect decides the ideal mode (tall strip -> vertical,
    // standard page -> horizontal RTL). The suggestion is spent exactly once
    // per source: apply, dismiss, navigate-away, or any silent outcome below
    // all persist the source into the seen-set; the banner never re-fires.

    @Volatile
    private var modeSuggestionDetectionInFlight = false

    /** Persist a seen-mark, then mirror it into state on success only. */
    private fun persistModeSuggested(sourceId: String) {
        viewModelScope.launch {
            suspendRunCatching { settingsRepo.markModeSuggested(sourceId) }
                .onSuccess {
                    _state.update { it.copy(modeSuggestedSources = it.modeSuggestedSources + sourceId) }
                }
        }
    }

    /**
     * One-shot detection for [currentSource], fired after a successful page
     * load. Guards run BEFORE any fetch: an already-seen source, a live
     * banner, or an in-flight detection all return immediately; a user who
     * already sits in a non-default mode (WEBTOON / HORIZONTAL_LTR) spends
     * the one-shot silently — no fetch, no banner, never an override.
     */
    private fun maybeSuggestReadingMode(firstPage: ChapterPage, chapterUrl: String, mangaId: String) {
        val sourceId = currentSource.value
        val st = _state.value
        if (sourceId in st.modeSuggestedSources || st.modeSuggestion != null) return
        if (modeSuggestionDetectionInFlight) return
        if (st.readerMode != ReaderMode.VERTICAL_SCROLL && st.readerMode != ReaderMode.HORIZONTAL_RTL) {
            persistModeSuggested(sourceId)
            return
        }
        modeSuggestionDetectionInFlight = true
        val appContext = context.applicationContext
        viewModelScope.launch(ioDispatcher) {
            try {
                // Small bounded probe (mirrors saveCurrentPage's builder):
                // 256px box, software bitmap, page headers applied. Coil
                // preserves aspect within the box, so intrinsic w/h ratio
                // is the page's true aspect (rounded, good enough at 2.0/0.8).
                val image = (imageLoader.execute(
                    coil3.request.ImageRequest.Builder(appContext)
                        .data(firstPage.url)
                        .size(256, 256)
                        .allowHardware(false)
                        .httpHeaders(
                            NetworkHeaders.Builder().apply {
                                firstPage.headers.forEach { (k, v) -> add(k, v) }
                            }.build()
                        )
                        .build()
                ) as? SuccessResult)?.image
                val w = image?.width ?: 0
                val h = image?.height ?: 0
                if (w <= 0 || h <= 0) return@launch
                // Ownership: chapter changed while fetching — the new load's
                // own detection owns the decision; spend nothing here.
                val cur = _state.value
                if (cur.chapterUrl != chapterUrl || cur.mangaId != mangaId) return@launch
                val ratio = h.toFloat() / w.toFloat()
                val suggested: ReaderMode? = when {
                    ratio > 2.0f -> ReaderMode.VERTICAL_SCROLL
                    ratio >= 0.8f -> ReaderMode.HORIZONTAL_RTL
                    else -> null // landscape pages: odd content — silent spend below
                }
                val currentMode = cur.readerMode
                if (suggested == null || suggested == currentMode ||
                    (currentMode != ReaderMode.VERTICAL_SCROLL && currentMode != ReaderMode.HORIZONTAL_RTL)
                ) {
                    // Silent outcomes: already-ideal mode, landscape pages,
                    // or a mid-fetch manual choice. Spend the one-shot
                    // (persist first, mirror into state only on success).
                    suspendRunCatching { settingsRepo.markModeSuggested(sourceId) }
                        .onSuccess {
                            _state.update { it.copy(modeSuggestedSources = it.modeSuggestedSources + sourceId) }
                        }
                } else {
                    _state.update {
                        if (it.modeSuggestion == null && sourceId !in it.modeSuggestedSources) {
                            it.copy(modeSuggestion = suggested)
                        } else it
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fetch/decode failure: leave the source unseen so the next
                // open retries — a transient error must not burn the one-shot.
            } finally {
                modeSuggestionDetectionInFlight = false
            }
        }
    }

    /** Apply the pending suggestion via the existing persisting setter, then spend the one-shot. */
    fun applyModeSuggestion() {
        val suggested = _state.value.modeSuggestion ?: return
        val sourceId = currentSource.value
        setReaderMode(suggested)
        // Mark seen BEFORE clearing the banner: if the process dies between
        // the two, the persisted seen-set still suppresses the re-prompt.
        viewModelScope.launch {
            suspendRunCatching { settingsRepo.markModeSuggested(sourceId) }
            _state.update {
                it.copy(modeSuggestion = null, modeSuggestedSources = it.modeSuggestedSources + sourceId)
            }
        }
    }

    /** Dismiss the pending suggestion and spend the one-shot for this source. */
    fun dismissModeSuggestion() {
        if (_state.value.modeSuggestion == null) return
        val sourceId = currentSource.value
        viewModelScope.launch {
            suspendRunCatching { settingsRepo.markModeSuggested(sourceId) }
            _state.update {
                it.copy(modeSuggestion = null, modeSuggestedSources = it.modeSuggestedSources + sourceId)
            }
        }
    }

    fun setFitMode(mode: ReaderFitMode) {
        _state.update { it.copy(fitMode = mode) }
        viewModelScope.launch { settingsRepo.updateReaderFitMode(mode) }
    }

    fun downloadCurrentChapter() {
        val st = _state.value
        // Imported chapters are already local files — nothing to download.
        if (st.mangaId.startsWith("imported_")) return
        // Only the CURRENT chapter's pages — the flat deque may hold appended
        // chapters that must never leak into another chapter's download.
        val currentPages = st.pages.filter { page ->
            st.chapterRanges.firstOrNull { page.index in it.startIndex until it.endIndexExclusive }?.chapterUrl == st.chapterUrl
        }.ifEmpty { st.pages }
        if (currentPages.isEmpty() || st.downloadInProgress) return
        // L6: UUID like every other download producer — a deterministic
        // 32-bit hashCode id collides forever for a colliding chapter pair
        // (REPLACE upsert would silently overwrite the other row). Dedup by
        // (chapterUrl, mangaId) in enqueueAndRun still prevents duplicates.
        val taskId = "dl_${java.util.UUID.randomUUID()}"
        viewModelScope.launch {
            val referer = st.pages.firstOrNull()?.headers?.get("Referer")
                ?.takeIf { it.isNotBlank() }
                ?: st.chapterUrl
            // Resolve proper manga title from cache instead of using the slug
            val mangaTitle = withContext(ioDispatcher) {
                cacheDao.get(st.mangaId)?.title
                    ?: resolveDetailForChapter(st.mangaId, currentSource)?.title
                    ?: slugOf(st.mangaId, currentSource.value)
            }
            _state.update { it.copy(downloadInProgress = true, downloadProgress = 0f, downloadMessage = context.getString(R.string.starting_download), lastDownloadFailed = false, activeDownloadTaskId = taskId) }
            val wasEnqueued = downloadQueueManager.enqueueAndRun(
                taskId = taskId,
                mangaId = st.mangaId,
                mangaTitle = mangaTitle,
                chapterUrl = st.chapterUrl,
                chapterTitle = st.chapterTitle,
                pages = currentPages,
                wifiOnly = st.downloadOnWifiOnly,
                referer = referer
            )
            if (wasEnqueued) {
                observeDownloadTask(taskId)
            } else {
                val existingTaskId = downloadQueueManager.pendingTaskId(st.mangaId, st.chapterUrl)
                if (existingTaskId != null) {
                    _state.update { it.copy(activeDownloadTaskId = existingTaskId) }
                    observeDownloadTask(existingTaskId)
                } else {
                    // Disk scan must leave the Main thread; resolve before updating state.
                    val alreadyOwned = withContext(ioDispatcher) {
                        downloadQueueManager.isChapterDownloaded(st.mangaId, st.chapterUrl, mangaTitle)
                    }
                    _state.update {
                        it.copy(
                            downloadInProgress = false,
                            activeDownloadTaskId = null,
                            downloadMessage = if (alreadyOwned) {
                                context.getString(R.string.read_offline)
                            } else {
                                context.getString(R.string.pending)
                            }
                        )
                    }
                }
            }
        }
    }

    fun cancelDownload() {
        val taskId = _state.value.activeDownloadTaskId ?: return
        viewModelScope.launch {
            downloadQueueManager.cancelTask(taskId)
        }
    }

    fun retryCurrentChapterDownload() {
        downloadCurrentChapter()
    }

    private fun observeDownloadTask(taskId: String) {
        downloadTaskJob?.cancel()
        downloadTaskJob = viewModelScope.launch {
            downloadQueueManager.observeTask(taskId).collect { task ->
                if (task == null || _state.value.activeDownloadTaskId != taskId) return@collect
                _state.update {
                    it.copy(
                        downloadInProgress = task.status in activeDownloadStatuses,
                        downloadProgress = task.progress,
                        downloadMessage = task.errorMessage.toDownloadCodeMessage()
                            ?: task.errorMessage?.takeIf { it.isNotBlank() }
                            ?: task.status.toDownloadMessage(),
                        // Typed signal drives the retry affordance (never string comparison).
                        lastDownloadFailed = task.status == "failed",
                        activeDownloadTaskId = task.id
                    )
                }
            }
        }
    }

    private fun String.toDownloadMessage(): String? = when (this) {
        "queued" -> context.getString(R.string.pending)
        "running" -> context.getString(R.string.starting_download)
        "paused" -> context.getString(R.string.stopped)
        "cancelled" -> context.getString(R.string.cancelled)
        "failed" -> context.getString(R.string.download_error)
        else -> null
    }

    /**
     * Translates stable, language-neutral error codes persisted in Room into localized text.
     * Returns null for anything else so legacy rows (which stored human-readable, already
     * localized messages) keep rendering verbatim.
     */
    private fun String?.toDownloadCodeMessage(): String? = when (this) {
        ChapterDownloadWorker.ERROR_CANCELLED -> context.getString(R.string.cancelled)
        ChapterDownloadWorker.ERROR_RETRY_UNAVAILABLE -> context.getString(R.string.download_retry_unavailable)
        // NET-11: storage-full renders distinctly; the retry affordance stays
        // available (manual downloads are warned, never blocked, by the UI).
        ChapterDownloadWorker.ERROR_INSUFFICIENT_STORAGE -> context.getString(R.string.download_insufficient_storage)
        ChapterDownloadWorker.ERROR_DOWNLOAD_FAILED -> context.getString(R.string.download_error)
        else -> null
    }

    fun postReaderComment(text: String, spoiler: Boolean) {
        val st = _state.value
        val slug = slugOf(st.mangaId, currentSource.value)
        viewModelScope.launch {
            // Surface failures — a silent runCatching left guests (or flaky networks)
            // staring at a cleared composer with zero feedback.
            suspendRunCatching {
                communityRepository.postChapterComment(
                    mangaId = st.mangaId,
                    slug = slug,
                    sourceId = currentSource.value,
                    chapterUrl = st.chapterUrl,
                    text = text,
                    spoiler = spoiler
                )
            }.onFailure {
                _state.update {
                    it.copy(chapterCommentError = context.getString(R.string.error_generic))
                }
            }
        }
    }

    fun setBrightness(value: Float) = viewModelScope.launch {
        settingsRepo.updateBrightness(value)
    }

    fun setImageFilter(filter: ReaderImageFilter) = viewModelScope.launch {
        settingsRepo.updateImageFilter(filter)
    }

    fun setAutoOpenNextChapter(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateAutoOpenNextChapter(enabled)
    }

    fun setShowLiveReadersOverlay(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateShowLiveReadersOverlay(enabled)
    }

    fun setShowReactionOverlay(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateShowReactionOverlay(enabled)
    }

    fun setDualPageLandscape(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateDualPageLandscape(enabled)
    }

    fun setWebtoonAutoStitch(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateWebtoonAutoStitch(enabled)
    }

    fun setIncognito(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateIncognitoMode(enabled)
    }

    fun setKeepScreenOn(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateKeepScreenOn(enabled)
    }

    fun setHaptics(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateReaderHaptics(enabled)
    }

    fun setSmartPrefetch(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateSmartPrefetch(enabled)
    }

    fun setPageSpacing(spacing: Int) = viewModelScope.launch {
        settingsRepo.updatePageSpacing(spacing)
        _state.update { it.copy(pageSpacing = spacing) }
    }

    fun setVolumeButton(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateVolumeButtonPageTurn(enabled)
        _state.update { it.copy(volumeButtonPageTurn = enabled) }
    }

    fun setDoubleTapZoom(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateDoubleTapZoom(enabled)
        _state.update { it.copy(doubleTapZoom = enabled) }
    }

    fun setTapActions(left: TapAction, right: TapAction, middle: TapAction) = viewModelScope.launch {
        settingsRepo.updateTapActions(left, right, middle)
        _state.update {
            it.copy(tapLeftAction = left, tapRightAction = right, tapMiddleAction = middle)
        }
    }

    fun setShowPageNumber(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateShowPageNumber(enabled)
        _state.update { it.copy(showPageNumber = enabled) }
    }

    fun onReaderTap(normalizedX: Float, normalizedY: Float) {
        _state.update {
            it.copy(
                lastTapNormalizedX = normalizedX.coerceIn(0f, 1f),
                lastTapNormalizedY = normalizedY.coerceIn(0f, 1f)
            )
        }
        // Tap routing used to live in the composable capturing whole UiState,
        // recomposing every page on any state change. It reads a state snapshot
        // here instead; the UI passes a stable reference (viewModel::onReaderTap).
        val st = _state.value
        // Horizontal modes honour the persisted tap-zone actions
        // (ReaderSettings.tapLeft/Right/Middle). RTL mirrors the physical
        // side zones so the defaults keep their historical meaning: in an
        // RTL book the physical left tap turns to the NEXT page. Vertical /
        // webtoon always toggles the chrome, so scrolling a continuous
        // chapter can never trigger an accidental page jump.
        fun applyTapAction(action: TapAction) {
            when (action) {
                TapAction.PREV_PAGE -> {
                    val prev = (st.currentPage - 1).coerceAtLeast(0)
                    if (prev != st.currentPage) onPageChanged(prev) else toggleControls()
                }
                TapAction.NEXT_PAGE -> {
                    val next = (st.currentPage + 1).coerceAtMost(maxOf(0, st.totalPages - 1))
                    if (next != st.currentPage) onPageChanged(next) else toggleControls()
                }
                TapAction.TOGGLE_CONTROLS -> toggleControls()
                TapAction.BOOKMARK -> toggleBookmarkCurrentPage()
                TapAction.NONE -> Unit
            }
        }
        when (st.readerMode) {
            com.exapps.mangaworld.domain.model.ReaderMode.HORIZONTAL_RTL -> {
                when {
                    normalizedX < 0.33f -> applyTapAction(st.tapRightAction)
                    normalizedX > 0.67f -> applyTapAction(st.tapLeftAction)
                    else -> applyTapAction(st.tapMiddleAction)
                }
            }
            com.exapps.mangaworld.domain.model.ReaderMode.HORIZONTAL_LTR -> {
                when {
                    normalizedX < 0.33f -> applyTapAction(st.tapLeftAction)
                    normalizedX > 0.67f -> applyTapAction(st.tapRightAction)
                    else -> applyTapAction(st.tapMiddleAction)
                }
            }
            else -> toggleControls()
        }
    }

    fun saveCurrentPage() {
        val st = _state.value
        val page = st.pages.getOrNull(st.currentPage) ?: return
        viewModelScope.launch {
            val appContext = context.applicationContext
            // U-15: bitmap encode (CPU) + MediaStore insert (IO) off Main.
            // FE-10: on API < 29 the MediaStore insert needs the legacy WRITE
            // permission (requested lazily by ReaderScreen's save dialog —
            // the ViewModel holds only an ApplicationContext and cannot
            // launch a permission request). Without it, fail honestly
            // through the existing failure message instead of a silent
            // insert exception.
            val writeGranted = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q ||
                androidx.core.content.ContextCompat.checkSelfPermission(
                    appContext, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val ok = if (!writeGranted) false else withContext(ioDispatcher) {
                try {
                    val bitmap = (imageLoader.execute(
                        coil3.request.ImageRequest.Builder(appContext)
                            .data(page.url)
                            .allowHardware(false)
                            .build()
                    ) as? SuccessResult)?.image?.asDrawable(appContext.resources)?.let { drawable ->
                        val bmp = android.graphics.Bitmap.createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight, android.graphics.Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(bmp)
                        drawable.setBounds(0, 0, canvas.width, canvas.height)
                        drawable.draw(canvas)
                        bmp
                    } ?: return@withContext false
                    val resolver = appContext.contentResolver
                    val contentValues = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "MangaWorld_${System.currentTimeMillis()}.jpg")
                        put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MangaWorld")
                            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                        }
                    }
                    val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    uri?.let {
                        resolver.openOutputStream(it)?.use { os ->
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, os)
                        }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            contentValues.clear()
                            contentValues.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                            resolver.update(it, contentValues, null, null)
                        }
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
            if (ok) {
                _state.update { it.copy(downloadMessage = context.getString(R.string.reader_page_saved)) }
                kotlinx.coroutines.delay(2000)
                _state.update { it.copy(downloadMessage = null) }
            } else {
                _state.update { it.copy(downloadMessage = context.getString(R.string.str_337)) }
                kotlinx.coroutines.delay(2000)
                _state.update { it.copy(downloadMessage = null) }
            }
        }
    }

    fun toggleBookmarkCurrentPage() {
        val st = _state.value
        viewModelScope.launch {
            // Annotations are keyed per chapter — the flat global index would
            // corrupt bookmarks once chapters are chained.
            libraryRepo.togglePageBookmark(st.mangaId, st.chapterUrl, st.pageInChapter)
        }
    }

    suspend fun getCurrentPageNote(): String =
        libraryRepo.getPageAnnotation(_state.value.mangaId, _state.value.chapterUrl, _state.value.pageInChapter)?.note.orEmpty()

    fun saveCurrentPageNote(note: String) {
        val st = _state.value
        viewModelScope.launch {
            libraryRepo.savePageNote(st.mangaId, st.chapterUrl, st.pageInChapter, note)
        }
    }

    fun openPreviousChapter() {
        val st = _state.value
        st.prevChapterUrl?.let { loadChapter(it, st.mangaId, currentSource) }
    }

    fun openNextChapter() {
        val st = _state.value
        st.nextChapterUrl?.let { loadChapter(it, st.mangaId, currentSource) }
    }

    fun sendReaction(emoji: String) {
        val st = _state.value
        viewModelScope.launch {
            suspendRunCatching {
                communityRepository.sendPageReaction(
                    st.mangaId,
                    st.chapterUrl,
                    st.pageInChapter,
                    emoji,
                    st.lastTapNormalizedX,
                    st.lastTapNormalizedY
                )
            }
        }
    }

    override fun onCleared() {
        // U-16: final flush must survive flushScope.cancel() — capture the
        // remaining time FIRST, then hand it to a NonCancellable flush, and
        // only cancel the scope AFTER the flush is enqueued (the old code
        // cancelled immediately, losing the last segment on every exit).
        val mangaId = _state.value.mangaId
        val chapterUrl = _state.value.chapterUrl
        finishSessionAsync()
        stopCommunityPresenceAsync(mangaId, chapterUrl)
        downloadTaskJob?.cancel()
        loadJob?.cancel()
        pagePersistJob?.cancel()
        // Best-effort flush of the pending debounced position write.
        // (Debounce delay is 500ms; the final segment is still persisted by
        // finishSessionAsync's reading-time flush.)
        super.onCleared()
        flushScope.cancel()
    }

    private fun beginSession(mangaId: String, chapterUrl: String) {
        sessionCheckpointAt = System.currentTimeMillis()
        // Periodically save reading time to prevent data loss on force-kill (every 30 seconds)
        periodicSaveJob?.cancel()
        periodicSaveJob = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000L)
                trackReadingTime()
            }
        }
    }

    private fun observeAnnotations(mangaId: String, chapterUrl: String) {
        annotationsJob?.cancel()
        annotationsJob = viewModelScope.launch {
            libraryRepo.observeReaderAnnotations(mangaId, chapterUrl).collect { annotations ->
                _state.update {
                    it.copy(
                        bookmarkedPages = annotations.filter { it.isBookmarked }.map { it.pageIndex }.toSet(),
                        pageNotes = annotations.filter { !it.note.isNullOrBlank() }.associate { ann -> ann.pageIndex to ann.note.orEmpty() }
                    )
                }
            }
        }
    }

    private fun observeCommunity(mangaId: String, chapterUrl: String) {
        presenceJob?.cancel()
        // U-16: do NOT cancel reactionsJob here — it is the single persistent
        // collector; chapter switches update reactionsTarget instead.
        commentsJob?.cancel()
        presenceJob = viewModelScope.launch {
            suspendRunCatching { communityRepository.setReaderPresence(mangaId, chapterUrl, true) }
            communityRepository.observeReaderPresenceCount(mangaId, chapterUrl).collect { count ->
                _state.update { it.copy(liveReaders = count) }
            }
        }
        observeReactions(mangaId, chapterUrl, _state.value.pageInChapter)
        commentsJob = viewModelScope.launch {
            communityRepository.observeChapterComments(mangaId, chapterUrl).collect { comments ->
                _state.update { it.copy(chapterComments = comments) }
            }
        }
    }

    private fun observeReactions(mangaId: String, chapterUrl: String, pageIndex: Int) {
        // U-16: reuse one collector — page turns update the target instead of
        // cancelling/re-attaching the Firestore snapshot listener per page.
        reactionsTarget.value = Triple(mangaId, chapterUrl, pageIndex)
        if (reactionsJob?.isActive == true) return
        reactionsKey = null
        reactionsJob = viewModelScope.launch {
            reactionsTarget.flatMapLatest { target ->
                if (target == null) kotlinx.coroutines.flow.emptyFlow()
                else communityRepository.observePageReactions(target.first, target.second, target.third)
            }.collect { reactions ->
                _state.update { it.copy(currentPageReactions = reactions) }
            }
        }
    }

    private suspend fun prefetchNextChapterIfNeeded(state: ReaderUiState) {
        val nextUrl = state.nextChapterUrl ?: return
        // U-16: in-flight guard — mark BEFORE fetch and dedup concurrent calls.
        if (prefetchedNextChapterUrl == nextUrl) return
        if (!inFlightPrefetches.add(nextUrl)) return
        prefetchedNextChapterUrl = nextUrl
        try {
            val pages = mangaRepo.getChapterPages(nextUrl, currentSource).getOrNull().orEmpty()
            if (pages.isEmpty()) return
            // U-26: pass the live filter so prefetch matches the display request.
            imagePrefetcher.prefetchPages(pages, imageFilter = state.imageFilter)
        } finally {
            inFlightPrefetches.remove(nextUrl)
        }
    }

    private suspend fun resolveDetailForChapter(mangaId: String, source: SourceId): MangaDetail? =
        if (BuiltinSourceIds.isLocal(source.value)) null
        else cacheDao.get(mangaId)?.toDetail(source) ?: mangaRepo.getMangaDetail(slugOf(mangaId, source.value), source).getOrNull()

    private suspend fun resolveChapterMeta(mangaId: String, chapterUrl: String, source: SourceId): Chapter? =
        resolveDetailForChapter(mangaId, source)?.chapters?.firstOrNull { it.url == chapterUrl }

    // U-25: canonical rule (parser emits, reader consumes verbatim via ScraperText).
    private fun parseFallbackChapterNumber(chapterUrl: String): Float =
        com.exapps.mangaworld.core.data.remote.scraper.ScraperText.canonicalChapterNumber(null, chapterUrl)
            ?: chapterUrl.substringAfterLast("/").replace("[^0-9.]".toRegex(), "").toFloatOrNull()
            ?: 0f

    private suspend fun scheduleAutoCleanupIfNeeded(mangaId: String, chapterUrl: String) {
        val settings = settingsRepo.getAppSettings().first()
        if (!settings.autoCleanupReadDownloads) return
        if (downloadQueueManager.getDownloadedChapterDir(mangaId, chapterUrl) == null) return
        val request = OneTimeWorkRequestBuilder<ChapterCleanupWorker>()
            .setInitialDelay(settings.cleanupAfterHours.toLong(), TimeUnit.HOURS)
            .setInputData(
                Data.Builder()
                    .putString(ChapterCleanupWorker.KEY_MANGA_ID, mangaId)
                    .putString(ChapterCleanupWorker.KEY_CHAPTER_URL, chapterUrl)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "cleanup_${mangaId}_${chapterUrl.hashCode()}",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    private suspend fun trackReadingTime() {
        if (_state.value.incognitoMode) return
        val checkpoint = sessionCheckpointAt ?: return
        val now = System.currentTimeMillis()
        val delta = (now - checkpoint).coerceIn(0L, 2 * 60_000L)
        if (delta >= 1_000L) {
            readingStatsStore.addReadingTime(delta)
            readingStatsStore.recordPageRead(1)
            // Server-owned achievements: fire-and-forget event (batched
            // PAGE_READ); never blocks the reader on the network.
            achievementReporter.recordPageRead(1)
        }
        sessionCheckpointAt = now
    }

    private fun finishSessionAsync() {
        // Ship any batched achievement page events before teardown (the
        // reporter's own scope outlives this ViewModel).
        achievementReporter.flushAsync()
        periodicSaveJob?.cancel()
        periodicSaveJob = null
        if (_state.value.incognitoMode) {
            sessionCheckpointAt = null
            return
        }
        val checkpoint = sessionCheckpointAt ?: return
        val now = System.currentTimeMillis()
        val delta = (now - checkpoint).coerceIn(0L, 2 * 60_000L)
        sessionCheckpointAt = null
        if (delta >= 1_000L) {
            // viewModelScope is already cancelled inside onCleared — use flushScope.
            // U-16: NonCancellable so the flush survives flushScope.cancel() in onCleared.
            // U-18: bounded by 30s so a hung write cannot pin teardown.
            flushScope.launch(NonCancellable) {
                withTimeout(30_000L) {
                    suspendRunCatching { readingStatsStore.addReadingTime(delta) }
                    suspendRunCatching { widgetShortcutCoordinator.refreshWidgets() }
                }
            }
        }
    }

    private fun stopCommunityPresenceAsync(mangaId: String, chapterUrl: String) {
        if (mangaId.isBlank() || chapterUrl.isBlank()) return
        presenceJob?.cancel()
        reactionsJob?.cancel()
        commentsJob?.cancel()
        // U-16: NonCancellable — presence-off must land even as onCleared tears down.
        // U-18: bounded 30s.
        flushScope.launch(NonCancellable) {
            withTimeout(30_000L) {
                suspendRunCatching { communityRepository.setReaderPresence(mangaId, chapterUrl, false) }
            }
        }
    }
}
