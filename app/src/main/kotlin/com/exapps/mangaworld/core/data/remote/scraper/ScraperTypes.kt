package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy

/**
 * Shared scraper surface types, extracted from the deleted `BaseScraper.kt`
 * at the Phase 8 deletion slice: the [MangaScraper] contract every serving
 * runner implements (WASM guests via `WasmScraper`), the exception types
 * live code still throws/catches, and the shared User-Agent literal.
 * The theme-base execution machinery that used to live here is gone —
 * all 18 live ids serve from signed WASM payloads.
 */
interface MangaScraper {
    /** Stable source id (== stored sourceId, descriptor id, registry key). */
    val sourceId: String

    /**
     * Phase 2A migration hook: the verified manifest driving this scraper, when the
     * plugin was installed from signed JSON (pilots, then remote descriptors in 2B).
     * Null for classic builtins whose metadata still comes from code. The plugin
     * wrapper ([com.exapps.mangaworld.core.source.plugins.SourcePlugin.descriptor]) is authoritative — this is the scraper-side
     * view for engine code that only holds a [MangaScraper].
     */
    val pluginDescriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest?
        get() = null

    suspend fun getHomeData(): Result<HomeData>
    suspend fun getMangaDetail(slug: String): Result<MangaDetail>
    suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>>
    suspend fun searchManga(query: String, page: Int = 1): Result<List<MangaItem>>
    suspend fun getMangaByGenre(genre: String, page: Int = 1): Result<List<MangaItem>>
    suspend fun browseManga(
        page: Int = 1,
        genre: String? = null,
        status: MangaStatus? = null,
        type: MangaType? = null,
        sortBy: SortBy = SortBy.LATEST
    ): Result<List<MangaItem>> = when {
        genre != null -> getMangaByGenre(genre, page)
        page == 1 -> getPopularManga()
        else -> Result.success(emptyList())
    }
    suspend fun getPopularManga(): Result<List<MangaItem>>
    suspend fun getGenres(): Result<List<String>>
}

class CloudflareChallengeException(
    val domain: String,
    val targetUrl: String,
    message: String = "Cloudflare challenge required for $domain"
) : RuntimeException(message)

/**
 * Server-gated chapter (coin lock, shortlink wall, `status:"locked"` chapter payload).
 * Stable token message, translated at render time like download error codes — readers
 * must stop at the lock UI, never attempt purchase/unlock flows.
 */
class ChapterLockedException : RuntimeException("locked")

/** Non-Cloudflare HTTP failure from a source (4xx/5xx) — surfaced instead of parsed-as-content. */
class SourceHttpException(val code: Int, val url: String) :
    RuntimeException("HTTP $code from $url")

const val SCRAPER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"
