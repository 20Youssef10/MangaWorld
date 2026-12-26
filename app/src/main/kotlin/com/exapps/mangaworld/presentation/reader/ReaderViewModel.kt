package com.exapps.mangaworld.presentation.reader

import android.content.Context
import coil3.asDrawable
import coil3.request.allowHardware
import coil3.request.SuccessResult
import com.exapps.mangaworld.R

import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.ImagePrefetcher
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.data.ReadingPositionSyncManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.firebase.AchievementEventReporter
import com.exapps.mangaworld.core.util.ActiveChapterRegistry
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.data.download.ChapterCleanupWorker
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.core.source.CloudflareChallengeException
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.widget.WidgetShortcutCoordinator
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * VM-09/VM-11: pure next-chapter prefetch dedup guard, extracted so the
 * claim/release transitions are JVM-testable without driving a chapter
 * load. [begin] claims a URL while its fetch is in flight; [finish]
 * releases the claim and — only on success — marks the URL prefetched for
 * the rest of the session, so a failed or empty fetch stays retryable
 * instead of suppressing prefetch permanently. The in-flight set is
 * concurrent because claims arrive from viewModelScope launches while
 * [reset] runs on the caller thread in `loadChapter`.
 */
internal class PrefetchGuard {
    private var prefetchedUrl: String? = null
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** True when this call claimed [url] (not already prefetched or in flight). */
    @Synchronized
    fun begin(url: String): Boolean {
        if (prefetchedUrl == url) return false
        return inFlight.add(url)
    }

    /** Release the in-flight claim; only a successful fetch marks [url] prefetched. */
    @Synchronized
    fun finish(url: String, success: Boolean) {
        inFlight.remove(url)
        if (success) prefetchedUrl = url
    }

    @Synchronized
    fun reset() {
        prefetchedUrl = null
        inFlight.clear()
    }

    @Synchronized
    fun isPrefetched(url: String): Boolean = prefetchedUrl == url

    @Synchronized
    fun isInFlight(url: String): Boolean = inFlight.contains(url)
}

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
    // VM-06: process-death restore — the last read position is persisted
    // here (house pattern: SearchViewModel) so a restored reader reopens on
    // the page the user left, instead of page 0.
    private val savedStateHandle: SavedStateHandle,
    // Injected (not hardcoded) so tests run fully virtual — no real IO/Default
    // threads for polling helpers to race (#1 follow-up).
    @com.exapps.mangaworld.core.di.IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @com.exapps.mangaworld.core.di.DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    private val readerSettingsSetters: ReaderSettingsSetters by lazy {
        ReaderSettingsSetters(settingsRepo, _state, viewModelScope)
    }

    private val adjacentChapters: ReaderAdjacentChapters by lazy {
        ReaderAdjacentChapters(
            state = _state,
            scope = viewModelScope,
            sourceProvider = { currentSource },
            ioDispatcher = ioDispatcher,
            downloadQueueManager = downloadQueueManager,
            mangaRepo = mangaRepo,
            cacheDao = cacheDao,
            imagePrefetcher = imagePrefetcher,
        )
    }

    private val readerModeSuggestion: ReaderModeSuggestion by lazy {
        ReaderModeSuggestion(
            context = context,
            imageLoader = imageLoader,
            ioDispatcher = ioDispatcher,
            settingsRepo = settingsRepo,
            state = _state,
            scope = viewModelScope,
            sourceProvider = { currentSource },
        )
    }

    private var currentSource: SourceId = SourceId("starz")
    private var sessionCheckpointAt: Long? = null
    // M-1: a reading session exists only after beginSession() ran (a
    // successful load). AndroidX replays ON_RESUME to the observer added in
    // ReaderScreen, so onResumeSession() must not start the ticker before
    // that — on the error/solver path beginSession may never run, yet an
    // unguarded ticker would credit reading time indefinitely. Set true in
    // beginSession(), cleared in finishSessionAsync(); onPauseSession()
    // deliberately does NOT clear it (pause is not session end).
    private var sessionActive = false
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
    private var loadJob: Job? = null
    private var pagePersistJob: Job? = null
    // VM-09/VM-11: dedup guard + the tracked prefetch Job (cancelled on
    // chapter switch alongside loadJob).
    private val prefetchGuard = PrefetchGuard()
    private var prefetchJob: Job? = null
    // VM-03: (chapterUrl, pageInChapter) already counted as a page read —
    // revisits and idle ticker ticks must never double-count.
    private val visitedPages = mutableSetOf<Pair<String, Int>>()
    // VM-01: snapshot of the debounced progress write, recorded when the
    // write is scheduled and cleared once it lands, so onCleared / a
    // chapter switch can flush it instead of losing the final segment.
    private var pendingProgress: PendingProgress? = null
    private var pendingProgressSeq = 0L
    // VM-10: the over-cap stats event fires at most once per session.
    private var readingStatsOverCapReported = false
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

    /**
     * VM-01: everything the debounced page-persist block needs, captured at
     * schedule time. [seq] guards the clear: a stale job finishing late must
     * never clear a newer snapshot (and its flush must not fire twice).
     * Flags (incognito etc.) are deliberately NOT captured — flushes and the
     * delayed block re-read those fresh (VM-08).
     */
    private data class PendingProgress(
        val seq: Long,
        val mangaId: String,
        val chapterUrl: String,
        val chapterNumber: Float?,
        val source: SourceId,
        val pageInChapter: Int,
        val chapterTotal: Int,
        val globalPos: Int,
        val isChapterEnd: Boolean
    )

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
        // VM-06: a process-death-restored reader reopens on the page recorded
        // in the saved-state handle when it names this exact chapter; fresh
        // opens keep the historical page-0 default, and an explicit startPage
        // (continue-reading) always wins.
        val effectiveStartPage = if (startPage == 0) {
            val savedChapterUrl: String? = savedStateHandle["activeChapterUrl"]
            val savedMangaId: String? = savedStateHandle["activeMangaId"]
            val savedPage: Int? = savedStateHandle["activePageInChapter"]
            if (savedChapterUrl == chapterUrl && savedMangaId == mangaId) savedPage ?: 0 else 0
        } else {
            startPage
        }
        if (_state.value.chapterUrl != chapterUrl) {
            // VM-01: land the outgoing chapter's pending progress write before
            // the new chapter's scheduling can overwrite the snapshot.
            flushPendingProgressAsync()
            pagePersistJob?.cancel()
            // IMG-08: the outgoing chapter is no longer being read.
            val outgoingMangaId = _state.value.mangaId
            val outgoingChapterUrl = _state.value.chapterUrl
            if (outgoingMangaId.isNotBlank() && outgoingChapterUrl.isNotBlank()) {
                ActiveChapterRegistry.unregister(outgoingMangaId, outgoingChapterUrl)
            }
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
        prefetchGuard.reset()
        prefetchJob?.cancel()
        prefetchJob = null
        adjacentChapters.cancelAppend()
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
                    // Fresh opens start on the first page (Finding 1, v9.5.4);
                    // effectiveStartPage carries an explicit resume request or
                    // the VM-06 saved-state restore for this exact chapter.
                    val startPageCoerced = effectiveStartPage.coerceIn(0, maxOf(0, indexed.size - 1))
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
            // Wave 2 (H2): meta pre-check BEFORE the local-pages lookup via
            // the repository (cache-immediate since wave 2: returns the
            // cached detail at once when present, background-refreshing).
            // A cache miss now awaits the network here instead of falling
            // straight through — acceptable because downloaded-chapter cases
            // virtually always have a cache row. Failure/empty result falls
            // through to the existing paths unchanged (null title to the
            // local lookup, full resolveChapterMeta on the online path).
            val cachedMeta = withContext(ioDispatcher) {
                suspendRunCatching {
                    mangaRepo.getMangaDetail(slugOf(mangaId, source.value), source)
                        .getOrNull()?.chapters?.firstOrNull { it.url == chapterUrl }
                }.getOrNull()
            }
            if (loadSeq != chapterLoadSeq) return@launch
            val localPages = withContext(ioDispatcher) {
                // VM-07: pass the resolved chapter title so legacy
                // title-keyed download dirs resolve too.
                downloadQueueManager.getLocalChapterPages(mangaId, chapterUrl, cachedMeta?.title)
            }
            if (loadSeq != chapterLoadSeq) return@launch
            if (localPages.isNotEmpty()) {
                val currentChapterNumber = cachedMeta?.number ?: parseFallbackChapterNumber(chapterUrl)
                val indexed = localPages.mapIndexed { i, p -> p.copy(index = i) }
                // Fresh opens start on the first page (Finding 1, v9.5.4);
                // VM-06 may restore the saved page for this chapter.
                val localStartPage = effectiveStartPage.coerceIn(0, maxOf(0, indexed.size - 1))
                _state.update {
                    it.copy(
                        isLoading = false,
                        pages = indexed,
                        totalPages = indexed.size,
                        currentPage = localStartPage,
                        chapterNumber = currentChapterNumber,
                        chapterTitle = cachedMeta?.title,
                        chapterRanges = listOf(
                            ReaderChapterRange(
                                chapterUrl = chapterUrl,
                                chapterNumber = currentChapterNumber,
                                chapterTitle = cachedMeta?.title,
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
            // Local miss: now resolve full meta (cache hit reuses cachedMeta;
            // miss pays the detail fetch HERE, after downloaded pages had
            // their chance to paint — the H2 reorder).
            val chapterMeta = cachedMeta ?: resolveChapterMeta(mangaId, chapterUrl, source)
            if (loadSeq != chapterLoadSeq) return@launch
            mangaRepo.getChapterPages(chapterUrl, source)
                .onSuccess { pages ->
                    // U-16: only the latest generation may write state; a
                    // stale fetch (rapid switch) must not clobber position.
                    if (loadSeq != chapterLoadSeq) return@onSuccess
                    // Open always starts on the first page (Finding 1, v9.5.4).
                    val chNum = chapterMeta?.number ?: parseFallbackChapterNumber(chapterUrl)
                    val indexed = pages.mapIndexed { i, p -> p.copy(index = i) }
                    val startPageCoerced = effectiveStartPage.coerceIn(0, maxOf(0, indexed.size - 1))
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

    /**
     * Wave 2 resume recovery (screen fires this from its ON_RESUME observer):
     * reload only when no pages are loaded and no load is in flight — a
     * latched first load after process-death restore gets one fresh attempt
     * per resume; a chapter already on screen is never disturbed.
     */
    fun ensureChapterLoaded() {
        val st = _state.value
        if (st.pages.isNotEmpty()) return
        if (loadJob?.isActive == true) return
        if (st.chapterUrl.isBlank() || st.mangaId.isBlank()) return
        loadChapter(st.chapterUrl, st.mangaId, currentSource)
    }

    fun onCloudflareSolved(domain: String, cookies: String) {
        viewModelScope.launch {
            settingsRepo.saveCookies(domain, cookies)
            delay(300)
            val st = _state.value
            // VM-12: never reload a blank chapter (state may have been reset
            // while the solver was up) — a junk load only lands in the error path.
            if (st.chapterUrl.isBlank() || st.mangaId.isBlank()) return@launch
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
            // VM-06: keep the saved-state position current on every call.
            persistSavedPosition(st.chapterUrl, st.mangaId, currentSource.value, st.pageInChapter)
            // Settling on the same index (e.g. a short last page that never
            // reaches the top) must still trigger the bounds preload.
            if (st.autoOpenNextChapter) ensureNextChapter(pos, st)
            else if (st.smartPrefetchEnabled && st.totalPages > 0 && pos >= (st.totalPages / 2)) {
                prefetchJob = viewModelScope.launch { prefetchNextChapterIfNeeded(st) }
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
        // VM-06: persist the restore point on every page landing.
        persistSavedPosition(activeChapterUrl, st.mangaId, currentSource.value, inChapter)
        // VM-03: count a page read only the first time this page is landed
        // on in this session (revisits and the idle ticker never recount).
        if (visitedPages.add(activeChapterUrl to inChapter) && !_state.value.incognitoMode) {
            achievementReporter.recordPageRead(1)
            viewModelScope.launch {
                if (!readingStatsStore.recordPageRead(1)) logReadingStatsOverCapOnce()
            }
        }
        if (chapterChanged) {
            // IMG-08: the visible chapter moved (appended continuation) —
            // swap the active-chapter registration to follow it.
            if (st.chapterUrl.isNotBlank()) {
                ActiveChapterRegistry.unregister(st.mangaId, st.chapterUrl)
            }
            ActiveChapterRegistry.register(st.mangaId, activeChapterUrl)
        }
        val isEndOfItsChapter = activeRange != null && inChapter >= chapterTotal - 1
        // VM-01: snapshot the pending write before scheduling it, so exit /
        // chapter-switch can flush it (see flushPendingProgressAsync).
        val snapshot = PendingProgress(
            seq = ++pendingProgressSeq,
            mangaId = st.mangaId,
            chapterUrl = activeChapterUrl,
            chapterNumber = activeChapterNumber,
            source = currentSource,
            pageInChapter = inChapter,
            chapterTotal = chapterTotal,
            globalPos = pos,
            isChapterEnd = isEndOfItsChapter
        )
        pendingProgress = snapshot
        // U-16: coalesce page persistence — at most one write per 500ms window.
        // A rapid scroll previously fired ~4 writes per page flip.
        pagePersistJob?.cancel()
        pagePersistJob = viewModelScope.launch {
            delay(500L)
            // VM-08: flags are re-read FRESH after the debounce — toggling
            // incognito (or smart-prefetch / auto-open / mode) inside the
            // window must take effect. Chapter coordinates stay captured.
            val fresh = _state.value
            val chNum = resolvePendingChapterNumber(snapshot)
            if (activeChapterNumber == null) {
                _state.update { it.copy(chapterNumber = chNum) }
            }
            trackReadingTime()
            if (!fresh.incognitoMode) {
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
            if (fresh.smartPrefetchEnabled && st.totalPages > 0 && pos >= (st.totalPages / 2)) {
                prefetchNextChapterIfNeeded(_state.value)
            }
            // Kotatsu bounds preload: fetch the next chapter while a few pages
            // are still left, in EITHER direction-agnostic flat position.
            if (fresh.autoOpenNextChapter) {
                ensureNextChapter(pos, _state.value)
            }
            if (isEndOfItsChapter) {
                if (!fresh.incognitoMode) {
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
                            readerMode = fresh.readerMode.name
                        )
                    }
                }
                widgetShortcutCoordinator.refreshWidgetsAndShortcuts()
            }
            // VM-01: the write landed — a later flush must not repeat it.
            if (pendingProgress?.seq == snapshot.seq) pendingProgress = null
        }
    }

    /** VM-06: the process-death restore point (see [loadChapter]). */
    private fun persistSavedPosition(chapterUrl: String, mangaId: String, sourceId: String, pageInChapter: Int) {
        // Security follow-up (Finding 4): incognito reading leaves NO restore
        // point in the saved-state bundle — fresh incognito read, and any
        // keys written before incognito was toggled on are dropped here on
        // the next page landing. Non-incognito behaviour is unchanged.
        if (_state.value.incognitoMode) {
            savedStateHandle.remove<String>("activeChapterUrl")
            savedStateHandle.remove<String>("activeMangaId")
            savedStateHandle.remove<String>("activeSourceId")
            savedStateHandle.remove<Int>("activePageInChapter")
        } else {
            savedStateHandle["activeChapterUrl"] = chapterUrl
            savedStateHandle["activeMangaId"] = mangaId
            savedStateHandle["activeSourceId"] = sourceId
            savedStateHandle["activePageInChapter"] = pageInChapter
        }
    }

    /** VM-01/VM-08: chapter number for a captured snapshot (cached value first). */
    private suspend fun resolvePendingChapterNumber(pending: PendingProgress): Float {
        pending.chapterNumber?.let { return it }
        return resolveChapterMeta(pending.mangaId, pending.chapterUrl, pending.source)?.number
            ?: parseFallbackChapterNumber(pending.chapterUrl)
    }

    /**
     * VM-01: flush the pending debounced progress write (save + end-of-chapter
     * mark). Enqueued on [flushScope] BEFORE the scope is cancelled, mirroring
     * [finishSessionAsync]; respects the FRESH incognito flag exactly as the
     * delayed block does (VM-08). Save/mark are idempotent, so a flush racing
     * a still-running delayed write cannot corrupt progress.
     */
    private fun flushPendingProgressAsync() {
        val pending = pendingProgress ?: return
        pendingProgress = null
        if (_state.value.incognitoMode) return
        flushScope.launch(NonCancellable) {
            withTimeout(10_000L) {
                suspendRunCatching {
                    val chNum = resolvePendingChapterNumber(pending)
                    libraryRepo.saveReadingProgress(
                        pending.mangaId, chNum, pending.pageInChapter, pending.chapterTotal
                    )
                    if (pending.isChapterEnd) {
                        libraryRepo.markChapterRead(pending.mangaId, chNum)
                    }
                }
            }
        }
    }

    /** VM-10: once-per-session over-cap signal (the 30 s ticker must not spam it). */
    private fun logReadingStatsOverCapOnce() {
        if (readingStatsOverCapReported) return
        readingStatsOverCapReported = true
        analyticsManager.logEvent(
            "reading_stats_over_cap",
            mapOf("surface" to "reader")
        )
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
     * `BOUNDS_PAGE_OFFSET` of the loaded deque's end, append the next chapter
     * (neighbor by INDEX in the full chapter list — never re-resolved, so the
     * chain is unlimited). The next chapter then reads as a continuation.
     * Body lives in [ReaderAdjacentChapters].
     */
    private fun ensureNextChapter(globalPos: Int, st: ReaderUiState) =
        adjacentChapters.ensureNextChapter(globalPos, st)

    /** Full ordered chapter list for online manga (ASC = reading order). */
    private suspend fun refreshAllChaptersOnline(mangaId: String, chapterUrl: String, source: SourceId) =
        adjacentChapters.refreshAllChaptersOnline(mangaId, chapterUrl, source)

    /** Full ordered chapter list for imported manga (disk order = reading order). */
    private suspend fun refreshAllChaptersLocal(mangaId: String) =
        adjacentChapters.refreshAllChaptersLocal(mangaId)

    /** Imported: prev/next from the same ordered disk scan. */
    private suspend fun computeAdjacentLocalChapters(mangaId: String) =
        adjacentChapters.computeAdjacentLocalChapters(mangaId)

    companion object {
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

        /**
         * VM-11: fallback chapter number for a chapter URL (U-25: canonical
         * rule first — parser emits, reader consumes verbatim via
         * ScraperText — then the local regex-strip fallback). Extracted to
         * the companion (precedent: [shouldRunGatedSync]) so the fallback leg
         * is JVM-testable without driving a load.
         */
        internal fun parseFallbackChapterNumber(chapterUrl: String): Float =
            com.exapps.mangaworld.core.data.remote.scraper.ScraperText.canonicalChapterNumber(null, chapterUrl)
                ?: chapterUrl.substringAfterLast("/").replace("[^0-9.]".toRegex(), "").toFloatOrNull()
                ?: 0f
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

    /** Persist a seen-mark, then mirror it into state on success only. Body in [ReaderModeSuggestion]. */
    private fun persistModeSuggested(sourceId: String) =
        readerModeSuggestion.persistModeSuggested(sourceId)

    /**
     * One-shot detection for [currentSource], fired after a successful page
     * load. Body in [ReaderModeSuggestion].
     */
    private fun maybeSuggestReadingMode(firstPage: ChapterPage, chapterUrl: String, mangaId: String) =
        readerModeSuggestion.maybeSuggestReadingMode(firstPage, chapterUrl, mangaId)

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
                        downloadMessage = ReaderDownloadMessages.codeMessage(context, task.errorMessage)
                            ?: task.errorMessage?.takeIf { it.isNotBlank() }
                            ?: ReaderDownloadMessages.statusMessage(context, task.status),
                        // Typed signal drives the retry affordance (never string comparison).
                        lastDownloadFailed = task.status == "failed",
                        activeDownloadTaskId = task.id
                    )
                }
            }
        }
    }

    fun postReaderComment(text: String, spoiler: Boolean) {
        val st = _state.value
        val slug = slugOf(st.mangaId, currentSource.value)
        // UI-14: posting starts here — after every gate (this body has none:
        // guest/incognito gating lives at the compose affordance) and with
        // the stale error cleared, so error == null is meaningful at the
        // completion transition. Every exit below resets posting to false.
        _state.update { it.copy(chapterCommentPosting = true, chapterCommentError = null) }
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
                    it.copy(
                        chapterCommentError = context.getString(R.string.error_generic),
                        chapterCommentPosting = false
                    )
                }
            }.onSuccess {
                _state.update { it.copy(chapterCommentPosting = false) }
            }
        }
    }

    fun setBrightness(value: Float) = readerSettingsSetters.setBrightness(value)

    fun setImageFilter(filter: ReaderImageFilter) = readerSettingsSetters.setImageFilter(filter)

    fun setAutoOpenNextChapter(enabled: Boolean) = readerSettingsSetters.setAutoOpenNextChapter(enabled)

    fun setShowLiveReadersOverlay(enabled: Boolean) = readerSettingsSetters.setShowLiveReadersOverlay(enabled)

    fun setShowReactionOverlay(enabled: Boolean) = readerSettingsSetters.setShowReactionOverlay(enabled)

    fun setDualPageLandscape(enabled: Boolean) = readerSettingsSetters.setDualPageLandscape(enabled)

    fun setWebtoonAutoStitch(enabled: Boolean) = readerSettingsSetters.setWebtoonAutoStitch(enabled)

    fun setIncognito(enabled: Boolean) = readerSettingsSetters.setIncognito(enabled)

    fun setKeepScreenOn(enabled: Boolean) = readerSettingsSetters.setKeepScreenOn(enabled)

    fun setHaptics(enabled: Boolean) = readerSettingsSetters.setHaptics(enabled)

    fun setSmartPrefetch(enabled: Boolean) = readerSettingsSetters.setSmartPrefetch(enabled)

    fun setPageSpacing(spacing: Int) = readerSettingsSetters.setPageSpacing(spacing)

    fun setVolumeButton(enabled: Boolean) = readerSettingsSetters.setVolumeButton(enabled)

    fun setDoubleTapZoom(enabled: Boolean) = readerSettingsSetters.setDoubleTapZoom(enabled)

    fun setTapActions(left: TapAction, right: TapAction, middle: TapAction) = readerSettingsSetters.setTapActions(left, right, middle)

    fun setShowPageNumber(enabled: Boolean) = readerSettingsSetters.setShowPageNumber(enabled)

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
        prefetchJob?.cancel()
        pagePersistJob?.cancel()
        // VM-01: flush the pending debounced position write (save + read-mark)
        // BEFORE flushScope.cancel() — enqueued on flushScope, so cancelling
        // the scope afterwards cannot lose it.
        flushPendingProgressAsync()
        // IMG-08: this reader is gone; the chapter may be cleaned up again.
        if (mangaId.isNotBlank() && chapterUrl.isNotBlank()) {
            ActiveChapterRegistry.unregister(mangaId, chapterUrl)
        }
        super.onCleared()
        flushScope.cancel()
    }

    private fun beginSession(mangaId: String, chapterUrl: String) {
        // IMG-08: the chapter is actually being read from here — pin it
        // against download cleanup until onCleared / a chapter switch.
        ActiveChapterRegistry.register(mangaId, chapterUrl)
        // M-1: the session officially exists from here (the single success
        // funnel for every load path); resume may restart the ticker only
        // once this has run. Re-entry on a chapter reload is safe:
        // startPeriodicSaveLoop() cancels any existing ticker first, so no
        // double loop can form.
        sessionActive = true
        sessionCheckpointAt = System.currentTimeMillis()
        startPeriodicSaveLoop()
    }

    private fun startPeriodicSaveLoop() {
        // Periodically save reading time to prevent data loss on force-kill (every 30 seconds)
        periodicSaveJob?.cancel()
        periodicSaveJob = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000L)
                trackReadingTime()
            }
        }
    }

    /**
     * VM-03: the reader was backgrounded — stop the periodic ticker so idle
     * time accrues nothing, and flush the elapsed checkpoint now (the
     * finishSessionAsync pattern). Wired to ON_PAUSE by Slice 3.
     */
    fun onPauseSession() {
        // M-1: no session ever began (loading/error/solver path) → nothing
        // to flush: the checkpoint is only stamped inside a session, so
        // this early return cannot skip a needed flush. The flag itself is
        // NOT cleared here — pause is not session end, and resume after a
        // genuine pause must still restart the ticker.
        if (!sessionActive) return
        periodicSaveJob?.cancel()
        periodicSaveJob = null
        flushSessionCheckpointAsync()
    }

    /**
     * VM-03: the reader returned to the foreground — reset the checkpoint
     * and restart the ticker. No-op while a session loop is already running,
     * so a duplicate resume can never double-start it. Wired to ON_RESUME
     * by Slice 3.
     */
    fun onResumeSession() {
        // M-1: ON_RESUME is replayed to the observer added in ReaderScreen,
        // potentially before any successful load. Without a begun session
        // there is nothing to resume — no ticker start, no checkpoint stamp.
        if (!sessionActive) return
        if (periodicSaveJob?.isActive == true) return
        sessionCheckpointAt = System.currentTimeMillis()
        startPeriodicSaveLoop()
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
        // VM-09/VM-11: claim through the pure guard (dedup concurrent calls);
        // the URL is marked prefetched only after a non-empty fetch lands.
        if (!prefetchGuard.begin(nextUrl)) return
        var queued = false
        try {
            val pages = mangaRepo.getChapterPages(nextUrl, currentSource).getOrNull().orEmpty()
            if (pages.isEmpty()) return
            // U-26: pass the live filter so prefetch matches the display request.
            // L-4: only a queued batch (true) marks the chapter prefetched;
            // a metered/superseded skip (false) releases the in-flight claim
            // so a later retry (e.g. back on unmetered) can still prefetch.
            queued = imagePrefetcher.prefetchPages(pages, imageFilter = state.imageFilter)
        } finally {
            prefetchGuard.finish(nextUrl, queued)
        }
    }

    private suspend fun resolveDetailForChapter(mangaId: String, source: SourceId): MangaDetail? =
        adjacentChapters.resolveDetailForChapter(mangaId, source)

    private suspend fun resolveChapterMeta(mangaId: String, chapterUrl: String, source: SourceId): Chapter? =
        resolveDetailForChapter(mangaId, source)?.chapters?.firstOrNull { it.url == chapterUrl }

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
        // VM-03: the ticker credits TIME only. Page reads are counted in
        // onPageChanged on newly visited pages — an idle/backgrounded
        // reader must never accrue phantom pages or achievement events.
        if (delta >= 1_000L) {
            if (!readingStatsStore.addReadingTime(delta)) logReadingStatsOverCapOnce()
        }
        sessionCheckpointAt = now
    }

    private fun finishSessionAsync() {
        // M-1: the session ends here (chapter switch / onCleared) — resume
        // must not restart the ticker until the next beginSession().
        sessionActive = false
        // Ship any batched achievement page events before teardown (the
        // reporter's own scope outlives this ViewModel).
        achievementReporter.flushAsync()
        periodicSaveJob?.cancel()
        periodicSaveJob = null
        flushSessionCheckpointAsync()
    }

    /**
     * Flush the elapsed reading-time checkpoint on [flushScope] (survives
     * viewModelScope cancellation inside onCleared). Shared by
     * [finishSessionAsync] and the VM-03 [onPauseSession] hook.
     */
    private fun flushSessionCheckpointAsync() {
        if (_state.value.incognitoMode) {
            sessionCheckpointAt = null
            return
        }
        val checkpoint = sessionCheckpointAt ?: return
        val now = System.currentTimeMillis()
        val delta = (now - checkpoint).coerceIn(0L, 2 * 60_000L)
        sessionCheckpointAt = null
        if (delta >= 1_000L) {
            // U-16: NonCancellable so the flush survives flushScope.cancel() in onCleared.
            // U-18: bounded by 30s so a hung write cannot pin teardown.
            flushScope.launch(NonCancellable) {
                withTimeout(30_000L) {
                    val written = suspendRunCatching { readingStatsStore.addReadingTime(delta) }.getOrNull()
                    if (written == false) logReadingStatsOverCapOnce()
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
