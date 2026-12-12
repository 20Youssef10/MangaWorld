package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.source.plugins.ChapterListStrategy
import com.exapps.mangaworld.core.source.plugins.ImageRefererPolicy
import com.exapps.mangaworld.core.source.plugins.PluginConfigKeys
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import okhttp3.OkHttpClient

/**
 * Phase 3 generic descriptor runner: executes a signed MADARA/MANGAREADER
 * manifest through the shared theme engines — the deferred-2B piece that lets
 * NEW source ids serve without an app release.
 *
 * Composition, not inheritance: the manifest picks the theme base, and the
 * deviation axes threaded from `config` are honored —
 * - `baseUrl` (entry points, Referers, Jsoup base URIs),
 * - `config[listPath]` (archive path; validated shape, safe default),
 * - selector deviations via the manifest `config` map (signed + versioned;
 *   no Remote Config override store remains — absent a manifest value the
 *   compiled theme default applies),
 * - Madara chapter ladder: `chapterListStrategy` / `chapterAjaxPath` /
 *   `chapterAction` (Train A slice 3; absent = today's ladder unchanged),
 * - reader-image Referer policy (`imageRefererPolicy`; absent/`chapter` =
 *   today's `buildImageHeaders` exactly),
 * - MangaReader chapter ownership (`chapterOwnershipPrefix` presence enables
 *   the builtin hijala rule; absent = accept every row),
 * - Stellar flavour reader (`stellarFlavourReader=true` enables the base
 *   class's Flavor encrypted-slots path; the per-chapter key fetch stores
 *   into the app-side [stellarKeyStore] when one is wired — keys never ride
 *   in config/manifests; absent/other values = today's base behaviour).
 *
 * Axes verified dead and deliberately NOT threaded (slice 3): `searchAction`
 * (the theme bases never issue an admin-ajax search; `ajaxSearchAction` is
 * declared-but-unread), MangaReader `pageSize`/`searchPageSize` (declared,
 * passed by subclasses, never read), and `datePattern` (asq3's value IS the
 * MadaraBase default — not a deviation). ASTRO/API have no generic theme implementation in
 * the app (builtins there are bespoke Kotlin), so remote manifests naming them
 * stay retained-but-unregistered until runners exist.
 */
class DescriptorScraper(
    manifest: PluginManifest,
    client: OkHttpClient,
    settingsRepo: SettingsRepository,
    /**
     * App-side Stellar key store for the flavour-reader key fetch (Wave 3).
     * Nullable-with-default so existing constructions keep compiling; the
     * production factory wiring (same Hilt singleton the decrypt interceptor
     * reads) is a separate follow-up — when null, a flavour descriptor
     * still serves its `.bin` slots but no key is fetched/stored.
     */
    private val stellarKeyStore: StellarKeyStore? = null
) : MangaScraper {

    override val sourceId: String = manifest.id.value
    override val pluginDescriptor: PluginManifest = manifest

    /**
     * C-5: theme delegates run on a gated client — every request AND
     * transparent redirect hop is validated against the signed manifest's
     * `effectiveHosts` (plus https/userinfo/port discipline), and cookies
     * never cross hosts. The shared client's timeouts/pool are inherited via
     * `newBuilder`; only the gate is added.
     */
    private val gatedClient: OkHttpClient = client.newBuilder()
        .addNetworkInterceptor(
            com.exapps.mangaworld.core.source.plugins.HostGateInterceptor(
                manifest.effectiveHosts
            )
        )
        .build()

    private val delegate: MangaScraper = when (manifest.engine) {
        SourceEngine.MADARA -> object : MadaraBaseScraper(
            client = gatedClient,
            sourceId = manifest.id.value,
            defaultBaseUrl = manifest.baseUrl,
            settingsRepo = settingsRepo,
            pluginDescriptor = manifest
        ) {
            override val listPath: String = manifest.listPath()
            override val chapterListStrategy: String? = manifest.chapterListStrategy()
            override val chapterAjaxPath: String = manifest.chapterAjaxPath()
            override val chapterAction: String? = manifest.chapterAction()
            override fun remoteSelector(key: String, default: String): String =
                manifest.selector(key) ?: super.remoteSelector(key, default)
            override suspend fun buildImageHeaders(imageUrl: String, referer: String): Map<String, String> =
                applyRefererPolicy(manifest, imageUrl, referer) { img, ref -> super.buildImageHeaders(img, ref) }
        }
        SourceEngine.MANGAREADER -> object : MangaReaderBaseScraper(
            client = gatedClient,
            sourceId = manifest.id.value,
            defaultBaseUrl = manifest.baseUrl,
            settingsRepo = settingsRepo,
            pluginDescriptor = manifest
        ) {
            override val listPath: String = manifest.listPath()
            override fun remoteSelector(key: String, default: String): String =
                manifest.selector(key) ?: super.remoteSelector(key, default)
            override suspend fun buildImageHeaders(imageUrl: String, referer: String): Map<String, String> =
                applyRefererPolicy(manifest, imageUrl, referer) { img, ref -> super.buildImageHeaders(img, ref) }

            // Slice 3: hijala ownership gate, sharing the builtin rule
            // (hijalaOwnsChapter, MangaReaderSourceScrapers.kt) rather than
            // restating it. Absent key = super (accept all), lavascans parity.
            override fun isValidChapterUrl(seriesSlug: String, chapterUrl: String): Boolean =
                if (manifest.chapterOwnershipEnabled()) {
                    hijalaOwnsChapter(seriesSlug, chapterUrl)
                } else {
                    super.isValidChapterUrl(seriesSlug, chapterUrl)
                }

            // Wave 3: stellar flavour reader, sharing the generalised base
            // logic (MangaReaderBaseScraper.flavourChapterPages) rather than
            // restating it. Gate off/absent = super (today's behaviour); the
            // key store is the app-side singleton when wired by the factory.
            override fun isStellarFlavourReader(): Boolean = manifest.stellarFlavourReaderEnabled()

            override fun stellarKeyStore(): StellarKeyStore? = this@DescriptorScraper.stellarKeyStore
        }
        else -> throw IllegalArgumentException("no descriptor runner for ${manifest.engine.serialName}")
    }

    override suspend fun getHomeData(): Result<HomeData> = delegate.getHomeData()
    override suspend fun getMangaDetail(slug: String): Result<MangaDetail> = delegate.getMangaDetail(slug)
    override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> =
        delegate.getChapterPages(chapterUrl)
    override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
        delegate.searchManga(query, page)
    override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
        delegate.getMangaByGenre(genre, page)
    override suspend fun browseManga(
        page: Int,
        genre: String?,
        status: MangaStatus?,
        type: MangaType?,
        sortBy: SortBy
    ): Result<List<MangaItem>> = delegate.browseManga(page, genre, status, type, sortBy)
    override suspend fun getPopularManga(): Result<List<MangaItem>> = delegate.getPopularManga()
    override suspend fun getGenres(): Result<List<String>> = delegate.getGenres()

    companion object {
        /**
         * Archive path override. Strict shape (`/…/`) — anything else falls back
         * to the theme default instead of building broken URLs.
         */
        internal fun PluginManifest.listPath(): String {
            val raw = config[PluginConfigKeys.LIST_PATH] ?: return "/manga/"
            if (!raw.startsWith("/") || !raw.endsWith("/") || raw.length > 64) return "/manga/"
            if (raw.any { it.isWhitespace() }) return "/manga/"
            return raw
        }

        /** Selector deviation: non-blank, bounded; null falls through to RC/default. */
        internal fun PluginManifest.selector(key: String): String? {
            val raw = config[key] ?: return null
            if (raw.isBlank() || raw.length > MAX_SELECTOR_CHARS) return null
            return raw
        }

        private const val MAX_SELECTOR_CHARS = 500

        /** Validated strategy value, or null (= today's full ladder). */
        internal fun PluginManifest.chapterListStrategy(): String? =
            config[PluginConfigKeys.CHAPTER_LIST_STRATEGY]?.takeIf {
                it == ChapterListStrategy.EMBEDDED ||
                    it == ChapterListStrategy.SLUG_AJAX ||
                    it == ChapterListStrategy.NUMERIC_ACTION
            }

        /** Slug-ajax chapter path; strict shape like [listPath], safe default. */
        internal fun PluginManifest.chapterAjaxPath(): String {
            val raw = config[PluginConfigKeys.CHAPTER_AJAX_PATH] ?: return "/ajax/chapters/"
            if (!raw.startsWith("/") || raw.length > 64 || raw.any { it.isWhitespace() }) {
                return "/ajax/chapters/"
            }
            return raw
        }

        /** Preferred numeric action; blank/oversize/whitespace reads as absent. */
        internal fun PluginManifest.chapterAction(): String? =
            config[PluginConfigKeys.CHAPTER_ACTION]?.takeIf {
                it.isNotBlank() && it.length <= 64 && it.none(Char::isWhitespace)
            }

        /** Validated Referer policy; absent/invalid reads as `chapter` (today). */
        internal fun PluginManifest.imageRefererPolicy(): String =
            config[PluginConfigKeys.IMAGE_REFERER_POLICY]?.takeIf {
                it == ImageRefererPolicy.CHAPTER ||
                    it == ImageRefererPolicy.SITE ||
                    it == ImageRefererPolicy.NONE
            } ?: ImageRefererPolicy.CHAPTER

        /** Hijala ownership gate: key presence (non-blank) enables the rule. */
        internal fun PluginManifest.chapterOwnershipEnabled(): Boolean =
            !config[PluginConfigKeys.CHAPTER_OWNERSHIP_PREFIX].isNullOrBlank()

        /** Stellar flavour-reader gate: exact `"true"` enables (non-secret literal). */
        internal fun PluginManifest.stellarFlavourReaderEnabled(): Boolean =
            config[PluginConfigKeys.STELLAR_FLAVOUR_READER] == "true"

        /**
         * Applies the Referer policy by delegating to the theme's own
         * `buildImageHeaders` (cookie resolution included) with the policy's
         * referer: `chapter` = unchanged, `site` = origin root, `none` = "".
         */
        internal suspend fun applyRefererPolicy(
            manifest: PluginManifest,
            imageUrl: String,
            referer: String,
            superBuild: suspend (String, String) -> Map<String, String>
        ): Map<String, String> = when (manifest.imageRefererPolicy()) {
            ImageRefererPolicy.SITE -> superBuild(imageUrl, manifest.baseUrl.trimEnd('/') + "/")
            ImageRefererPolicy.NONE -> superBuild(imageUrl, "")
            else -> superBuild(imageUrl, referer)
        }
    }
}
