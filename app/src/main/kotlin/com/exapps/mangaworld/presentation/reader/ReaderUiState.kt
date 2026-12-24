package com.exapps.mangaworld.presentation.reader

import androidx.compose.runtime.Immutable
import com.exapps.mangaworld.domain.model.*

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
    /** UI-14: true while a chapter-comment post is in flight. The UI clears
     *  its draft only on the posting true→false transition landing with
     *  [chapterCommentError] still null. */
    val chapterCommentPosting: Boolean = false,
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
