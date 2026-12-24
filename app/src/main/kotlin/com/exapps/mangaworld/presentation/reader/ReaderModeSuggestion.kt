package com.exapps.mangaworld.presentation.reader

import android.content.Context
import coil3.ImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.SuccessResult
import coil3.request.allowHardware
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.ReaderMode
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Audit 10.6 one-time reading-direction suggestion, extracted from
 * ReaderViewModel (behaviour-preserving): first-page aspect decides the
 * ideal mode; the suggestion is spent exactly once per source (apply,
 * dismiss, navigate-away, or any silent outcome below all persist the
 * source into the seen-set; the banner never re-fires). Bodies are
 * verbatim moves; [sourceProvider] reads the ViewModel's current source
 * at exactly the point the original read its `currentSource` field (on
 * entry to detection). ReaderViewModel keeps thin delegating members
 * with identical signatures for [maybeSuggestReadingMode] and
 * [persistModeSuggested]; `applyModeSuggestion`/`dismissModeSuggestion`
 * stay in the ViewModel because they drive its persisting mode setter.
 */
internal class ReaderModeSuggestion(
    private val context: Context,
    private val imageLoader: ImageLoader,
    private val ioDispatcher: CoroutineDispatcher,
    private val settingsRepo: SettingsRepository,
    private val state: MutableStateFlow<ReaderUiState>,
    private val scope: CoroutineScope,
    private val sourceProvider: () -> SourceId,
) {

    @Volatile
    private var modeSuggestionDetectionInFlight = false

    /** Persist a seen-mark, then mirror it into state on success only. */
    fun persistModeSuggested(sourceId: String) {
        scope.launch {
            suspendRunCatching { settingsRepo.markModeSuggested(sourceId) }
                .onSuccess {
                    state.update { it.copy(modeSuggestedSources = it.modeSuggestedSources + sourceId) }
                }
        }
    }

    /**
     * One-shot detection for the current source, fired after a successful page
     * load. Guards run BEFORE any fetch: an already-seen source, a live
     * banner, or an in-flight detection all return immediately; a user who
     * already sits in a non-default mode (WEBTOON / HORIZONTAL_LTR) spends
     * the one-shot silently — no fetch, no banner, never an override.
     */
    fun maybeSuggestReadingMode(firstPage: ChapterPage, chapterUrl: String, mangaId: String) {
        val sourceId = sourceProvider().value
        val st = state.value
        if (sourceId in st.modeSuggestedSources || st.modeSuggestion != null) return
        if (modeSuggestionDetectionInFlight) return
        if (st.readerMode != ReaderMode.VERTICAL_SCROLL && st.readerMode != ReaderMode.HORIZONTAL_RTL) {
            persistModeSuggested(sourceId)
            return
        }
        modeSuggestionDetectionInFlight = true
        val appContext = context.applicationContext
        scope.launch(ioDispatcher) {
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
                val cur = state.value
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
                            state.update { it.copy(modeSuggestedSources = it.modeSuggestedSources + sourceId) }
                        }
                } else {
                    state.update {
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
}
