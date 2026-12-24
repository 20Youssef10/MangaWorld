package com.exapps.mangaworld.presentation.reader

import com.exapps.mangaworld.core.data.ImagePrefetcher
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.data.toDetail
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.Chapter
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.repository.MangaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Adjacent-chapter cluster extracted from ReaderViewModel
 * (behaviour-preserving): forward-chaining appends, neighbour lookup,
 * prev/next pointers, the full ordered chapter lists (online + local),
 * and detail resolution for a chapter. Bodies are verbatim moves;
 * [sourceProvider] reads the ViewModel's current source at exactly the
 * points the original read its `currentSource` field (inside the append
 * launch, after the local fetch). ReaderViewModel keeps thin delegating
 * members with identical signatures for every entry point it calls, and
 * cancels the append via [cancelAppend] where `loadChapter` cancelled
 * its `appendJob` field.
 */
internal class ReaderAdjacentChapters(
    private val state: MutableStateFlow<ReaderUiState>,
    private val scope: CoroutineScope,
    private val sourceProvider: () -> SourceId,
    private val ioDispatcher: CoroutineDispatcher,
    private val downloadQueueManager: DownloadQueueManager,
    private val mangaRepo: MangaRepository,
    private val cacheDao: MangaCacheDao,
    private val imagePrefetcher: ImagePrefetcher,
) {

    private var appendJob: Job? = null

    fun cancelAppend() {
        appendJob?.cancel()
    }

    /**
     * Kotatsu-style forward chaining: when the reader comes within
     * [BOUNDS_PAGE_OFFSET] of the loaded deque's end, append the next chapter
     * (neighbor by INDEX in the full chapter list — never re-resolved, so the
     * chain is unlimited). The next chapter then reads as a continuation.
     */
    fun ensureNextChapter(globalPos: Int, st: ReaderUiState) {
        if (!st.autoOpenNextChapter) return
        if (st.isAppendingNextChapter) return
        if (st.totalPages <= 0) return
        if (globalPos < st.totalPages - BOUNDS_PAGE_OFFSET) return
        val lastLoadedUrl = st.chapterRanges.lastOrNull()?.chapterUrl ?: st.chapterUrl
        val next = neighborChapter(lastLoadedUrl, +1) ?: return
        // Already loaded (ranges contain it).
        if (st.chapterRanges.any { it.chapterUrl == next.url }) return
        if (appendJob?.isActive == true) return
        appendJob = scope.launch {
            state.update { it.copy(isAppendingNextChapter = true) }
            try {
                val mangaId = st.mangaId
                val isImportedManga = mangaId.startsWith("imported_")
                val fetched: List<ChapterPage> = if (isImportedManga) {
                    withContext(ioDispatcher) {
                        // VM-07: pass the neighbour's title so legacy
                        // title-keyed download dirs resolve too.
                        downloadQueueManager.getLocalChapterPages(mangaId, next.url, next.title)
                    }
                } else {
                    val local = withContext(ioDispatcher) {
                        downloadQueueManager.getLocalChapterPages(mangaId, next.url, next.title)
                    }
                    if (local.isNotEmpty()) local
                    else mangaRepo.getChapterPages(next.url, sourceProvider()).getOrNull().orEmpty()
                }
                if (fetched.isEmpty()) {
                    state.update { it.copy(isAppendingNextChapter = false) }
                    return@launch
                }
                // Ownership guard: the chapter switched while fetching (prev/
                // next jump, new loadChapter) — appending the old chapter's
                // pages onto the new chapter's deque would corrupt indices,
                // ranges and the reading position. Drop the stale payload.
                val cur = state.value
                if (cur.mangaId != mangaId || cur.chapterRanges.none { it.chapterUrl == lastLoadedUrl }) {
                    state.update { it.copy(isAppendingNextChapter = false) }
                    return@launch
                }
                if (cur.chapterRanges.any { it.chapterUrl == next.url }) {
                    state.update { it.copy(isAppendingNextChapter = false) }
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
                state.update { cur2 ->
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
                        imageFilter = state.value.imageFilter,
                    )
                }
            } catch (e: CancellationException) {
                // A chapter switch cancels the in-flight append: reset the flag
                // (so later positions can retry) and rethrow — swallowing
                // cancellation breaks structured concurrency.
                state.update { it.copy(isAppendingNextChapter = false) }
                throw e
            } catch (_: Exception) {
                state.update { it.copy(isAppendingNextChapter = false) }
            }
        }
    }

    /** Neighbor chapter by index in the full ASC reading-order list. */
    fun neighborChapter(anchorUrl: String, delta: Int): Chapter? {
        val all = state.value.allChapters
        if (all.isEmpty()) return null
        val idx = all.indexOfFirst { it.url == anchorUrl }
        if (idx == -1) return null
        return all.getOrNull(idx + delta)
    }

    /** Prev/next button targets, derived from the full list (no re-resolve). */
    fun updateAdjacentUrls() {
        val st = state.value
        val firstUrl = st.chapterRanges.firstOrNull()?.chapterUrl ?: st.chapterUrl
        val lastUrl = st.chapterRanges.lastOrNull()?.chapterUrl ?: st.chapterUrl
        state.update {
            it.copy(
                nextChapterUrl = neighborChapter(lastUrl, +1)?.url,
                prevChapterUrl = neighborChapter(firstUrl, -1)?.url
            )
        }
    }

    /** Full ordered chapter list for online manga (ASC = reading order). */
    suspend fun refreshAllChaptersOnline(mangaId: String, chapterUrl: String, source: SourceId) {
        val detail = resolveDetailForChapter(mangaId, source) ?: return
        val ordered = detail.chapters.sortedBy { it.number }
        if (ordered.isEmpty()) return
        state.update { it.copy(allChapters = ordered) }
        updateAdjacentUrls()
        // Already at the tail with auto-next on (e.g. restored progress on the
        // last page)? Kick the bounds preload immediately.
        val st = state.value
        if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
    }

    /** Full ordered chapter list for imported manga (disk order = reading order). */
    suspend fun refreshAllChaptersLocal(mangaId: String) {
        try {
            // DB-09: union over every existing manga root (canonical + legacy
            // plain), not just the single resolved root — chapters migrated
            // incompletely would otherwise vanish from the local list.
            // Slice A2: title comes from the downloaded row (via the manager
            // facade — no new DAO import here) so the title-based legacy
            // root is enumerated too, not just id-derived roots.
            val mangaDirPaths = withContext(ioDispatcher) {
                val title = suspendRunCatching { downloadQueueManager.getDownloadedManga(mangaId) }
                    .getOrNull()?.title?.takeIf { it.isNotBlank() }
                downloadQueueManager.getMangaDirPaths(mangaId, title)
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
            state.update { it.copy(allChapters = synth) }
            updateAdjacentUrls()
            val st = state.value
            if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
        } catch (_: Exception) { }
    }

    /** Imported: prev/next from the same ordered disk scan. */
    suspend fun computeAdjacentLocalChapters(mangaId: String) {
        computeAdjacentLocalChaptersFor(mangaId, state.value.chapterUrl)
        val st = state.value
        if (st.autoOpenNextChapter) ensureNextChapter(st.currentPage, st)
    }

    suspend fun computeAdjacentLocalChaptersFor(mangaId: String, currentUrl: String) {
        try {
            // Reuse disk scan order from detail (metadata + .completed dirs).
            // DB-09: union over all existing manga roots (see above), with
            // the downloaded row's title for the title-based legacy root.
            val mangaDirPaths = withContext(ioDispatcher) {
                val title = suspendRunCatching { downloadQueueManager.getDownloadedManga(mangaId) }
                    .getOrNull()?.title?.takeIf { it.isNotBlank() }
                downloadQueueManager.getMangaDirPaths(mangaId, title)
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
            state.update {
                it.copy(
                    nextChapterUrl = if (idx >= 0) ordered.getOrNull(idx + 1) else null,
                    prevChapterUrl = if (idx > 0) ordered.getOrNull(idx - 1) else null
                )
            }
        } catch (_: Exception) { }
    }

    suspend fun resolveDetailForChapter(mangaId: String, source: SourceId): MangaDetail? =
        if (BuiltinSourceIds.isLocal(source.value)) null
        else cacheDao.get(mangaId)?.toDetail(source) ?: mangaRepo.getMangaDetail(slugOf(mangaId, source.value), source).getOrNull()

    private companion object {
        /**
         * Kotatsu-style bounds offset: start loading the next chapter while
         * this many pages are still left, so it is already there when the
         * reader arrives (works for short pages that never fill the screen).
         */
        const val BOUNDS_PAGE_OFFSET = 5
        /** Prefetch cover/images of freshly appended pages. */
        const val APPEND_PREFETCH_COUNT = 6
    }
}
