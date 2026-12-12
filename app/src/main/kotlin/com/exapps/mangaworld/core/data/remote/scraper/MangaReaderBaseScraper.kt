package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.SettingsRepository
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reusable scraper for WordPress + MangaReader theme sites.
 *
 * MangaReader sites use:
 * - Non-AJAX manga listing (direct page loads)
 * - `.listupd .bs .bsx` card structure
 * - `img.ts-post-image` for cover images
 * - `div.tt` for titles
 * - `#chapterlist > ul > li` for chapters
 * - `div#readerarea img` for page images
 *
 * Subclasses only need to pass the correct domain and config.
 */
open class MangaReaderBaseScraper(
    client: OkHttpClient,
    sourceId: String,
    defaultBaseUrl: String,
    settingsRepo: SettingsRepository,
    protected val pageSize: Int = 24,
    protected val searchPageSize: Int = 10,
    pluginDescriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest? = null
) : BaseScraperImpl(client, sourceId, defaultBaseUrl, settingsRepo, pluginDescriptor) {

    protected open val listPath: String = "/manga/"

    protected fun parseArabicDate(text: String): Long? = ScraperText.parseArabicDate(text)

    /**
     * Chapter-ownership gate for sites with cross-series chapter rows (Hijala audit:
     * a series page listed another title's chapter). Default accepts everything;
     * override to enforce site-specific URL shape. Applied with empty-fallback.
     */
    protected open fun isValidChapterUrl(seriesSlug: String, chapterUrl: String): Boolean = true

    /**
     * Stellar flavour-reader gate (Wave 3): when true, [getChapterPages]
     * first tries the Flavor encrypted-reader shape
     * (`img.reader__page[data-cdn-url]` slots + `flavor_cdn_get_key` fetch
     * into [stellarKeyStore]) and falls back to the standard base parsing
     * when the page is not a Flavor reader. Default false = today's base
     * behaviour byte-for-byte (hijala/lavascans parity). The builtin
     * StellarSaberScraper overrides this to true; DescriptorScraper threads
     * it from the signed manifest's `stellarFlavourReader` config flag.
     *
     * Keys stay app-side by construction: the fetched per-chapter key goes
     * only into the app's [StellarKeyStore] (read by the Coil decrypt
     * interceptor via the image Referer) — never into DTOs, config, or any
     * guest/WASM payload.
     */
    protected open fun isStellarFlavourReader(): Boolean = false

    /**
     * App-side key store for the flavour fetch, or null when no store is
     * wired (descriptor route before factory wiring): the key POST is then
     * skipped and the `.bin` slots are still returned (their images simply
     * cannot decrypt — same fail-open surface as a failed key fetch today).
     */
    protected open fun stellarKeyStore(): StellarKeyStore? = null

    // ─── Home ─────────────────────────────────────────────────────────────────

    override suspend fun getHomeData(): Result<HomeData> = suspendRunCatching {
        val doc = fetchDocument(resolvedBaseUrl)
        val latestChapters = parseLatestChapters(doc)
        val popular = parsePopularManga(doc)

        HomeData(
            featured = popular.take(8),
            latestChapters = latestChapters.take(30),
            trending = popular
        )
    }

    // ─── Manga Detail ─────────────────────────────────────────────────────────

    override suspend fun getMangaDetail(slug: String): Result<MangaDetail> = suspendRunCatching {
        // Progressive URL resolution: some sites use /manga/, others use direct slug
        // Check for DETAIL-SPECIFIC elements to avoid matching library/list pages
        val isMangaDetailPage: (org.jsoup.nodes.Document) -> Boolean = { d ->
            // Must have a title AND either chapters list or manga-specific content
            d.selectFirst("h1.entry-title, h1.manga-title-large, .lh-title, h1") != null &&
            (d.selectFirst("#chapterlist, .eplister, .ch-list-grid, .chapters-list, .entry-content") != null)
        }
        val pathsToTry = listOf("/manga/", "/")
        var resolvedUrl = ""
        var resolvedDoc: org.jsoup.nodes.Document? = null

        for (path in pathsToTry) {
            val tryUrl = "${resolvedBaseUrl}$path$slug/"
            val tryDoc = suspendRunCatching { fetchDocument(tryUrl) }.getOrNull()
            if (tryDoc != null && isMangaDetailPage(tryDoc)) {
                resolvedUrl = tryUrl
                resolvedDoc = tryDoc
                break
            }
        }
        // Final fallback: try the original path
        if (resolvedDoc == null) {
            resolvedUrl = "${resolvedBaseUrl}/manga/$slug/"
            resolvedDoc = fetchDocument(resolvedUrl)
        }
        val doc = resolvedDoc ?: error("Could not load manga detail for $slug")

        // Cover: multiple patterns for different MangaReader variants,
        // tried IN PRIORITY ORDER (never one comma-union: Jsoup selectFirst
        // on a union returns DOM order, so an early unrelated thumbnail
        // could beat the intended `.manga-info .thumb` — the Madara-family
        // logo bug, same class). `.manga-info .thumb` first: on
        // Hijala-family sites `.bigcover img` is absent and generic
        // fallbacks can grab unrelated thumbnails (audit 2026-09-24).
        val coverSelectors = listOf(
            ".manga-info .thumb img", ".imgseries img", ".postbody img",
            ".thumb img", ".sorthumb img", ".lh-poster img", ".manga-poster img",
            "img.wp-post-image", ".bigcover img", ".manga-cover img",
            ".sb-cover img", ".hero-cover-area img", ".manga-cover-wrap img"
        )
        fun coverFrom(img: org.jsoup.nodes.Element): String {
            // For lazy-loaded images, src may be a base64 placeholder or SVG.
            // Always prefer data-src if present, otherwise use abs:src but skip data: URIs.
            // Trim FIRST (audit 2026-12-12: leading whitespace in attrs
            // defeats the data:/startsWith guards and poisons stored URLs).
            val dataSrc = img.attr("data-src").trim().ifEmpty { null }?.takeIf { !it.startsWith("data:") }
            val absSrc = img.attr("abs:src").trim().ifEmpty { null }
            val src = img.attr("src").trim().ifEmpty { null }
            val realSrc = dataSrc
                ?: absSrc?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                ?: src?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                ?: img.srcsetImageUrl()?.takeIf { !it.contains("readerarea.svg") }
            return realSrc?.absoluteUrl() ?: ""
        }
        var coverUrl = ""
        for (sel in coverSelectors) {
            val img = doc.selectFirst(sel) ?: continue
            coverUrl = coverFrom(img)
            if (coverUrl.isNotBlank()) break
        }
        if (coverUrl.isBlank()) {
            coverUrl = doc.metaImageUrl()
                ?.absoluteUrl(doc.baseUri().ifBlank { resolvedBaseUrl }) ?: ""
        }

        // Title: sequential priority (see cover note) — the entry-title
        // h1 first, bare h1 last; og:title only when no h1 exists.
        var mangaTitle: String? = null
        for (sel in listOf(
            "h1.entry-title", ".seriestucont h1", ".bigcontent .infox h1",
            ".lh-title", ".manga-title", "h1"
        )) {
            mangaTitle = doc.selectFirst(sel)?.text()?.cleanText()?.takeIf { it.isNotBlank() }
            if (mangaTitle != null) break
        }
        val title = mangaTitle
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.cleanText()?.takeIf { it.isNotBlank() }
            ?: slug

        // Description: multiple patterns
        val description = doc.selectFirst(
            ".entry-content, .seriestucont .seriestucontr .wd-full, div.description, " +
            ".lh-story-content, .manga-synopsis, .manga-description"
        )?.text()?.cleanText() ?: ""

        // Status: multiple patterns
        val statusText = doc.select(".tsinfo div, .infotable td, .lh-meta-item").firstOrNull { el ->
            el.text().contains("الحالة") || el.text().contains("Status", ignoreCase = true) ||
            el.text().contains("Ongoing", ignoreCase = true) || el.text().contains("Completed", ignoreCase = true)
        }?.let { el ->
            el.nextElementSibling()?.text()?.cleanText()
                ?: el.selectFirst("i, a")?.text()?.cleanText()
                ?: el.text().cleanText()
        }
        val status = MangaStatus.from(statusText)

        // Genres: multiple patterns
        val genres = doc.select(
            ".seriestugenre a, .wd-full .mgen > a, .genre-info a, ul.genrez li label, " +
            ".lh-meta-item a[href*='genre'], .manga-tags a"
        ).map { it.text().cleanText() }
            .filter { it.isNotBlank() }
            .distinct()

        val bodyText = doc.body().text()
        val type = MangaType.from(
            when {
                bodyText.contains("مانهوا كورية", true) || bodyText.contains("manhwa", true) -> "manhwa"
                bodyText.contains("مانهوا صينية", true) || bodyText.contains("manhua", true) -> "manhua"
                bodyText.contains("مانجا", true) || bodyText.contains("manga", true) -> "manga"
                else -> null
            }
        )

        // Chapters: multiple patterns for different MangaReader variants
        val chapters = doc.select(
            "#chapterlist > ul > li, .eplister > ul > li, .bxcl ul li, " +
            ".ch-list-grid .ch-item, .chapters-list a.chapter-item"
        ).mapNotNull { el ->
            // Handle both <li> and <a> chapter elements
            val chLink = el.takeIf { el.tagName() == "a" }
                ?: el.selectFirst("a[href]")
                ?: return@mapNotNull null
            val chHref = chLink.attr("abs:href").ifEmpty { chLink.attr("href").absoluteUrl() }
            val chNum = el.attr("data-num").toFloatOrNull()
                ?: el.attr("data-ch").toFloatOrNull()
                ?: ScraperText.firstChapterNumber(chLink.selectFirst(".chapternum, .ch-num")?.text())
                ?: chHref.trimEnd('/').substringAfterLast("/").substringBefore("?").toFloatOrNull()
                ?: return@mapNotNull null
            val dateText = el.selectFirst(".chapterdate, .ch-date, .dt a")?.text()?.cleanText()
            Chapter(
                id = "${slug}_$chNum",
                mangaId = "${sourceId}_$slug",
                number = chNum,
                title = chLink.selectFirst(".chapternum, .ch-num")?.text()?.cleanText()?.replace("الفصل", "")?.trim()?.ifBlank { null },
                url = chHref,
                date = dateText?.let { parseArabicDate(it) },
                dateText = dateText
            )
        }.let { rows ->
            // Ownership filter (default: accept all). Hijala-family sites have served
            // chapter rows belonging to a DIFFERENT series — accepting them attaches
            // another title's chapters to this manga. The empty-fallback keeps a
            // misfiring rule from nuking a healthy list.
            val kept = rows.filter { isValidChapterUrl(slug, it.url) }
            (if (kept.isNotEmpty()) kept else rows).distinctBy { it.url }.sortedByDescending { it.number }
        }

        MangaDetail(
            id = "${sourceId}_$slug",
            slug = slug,
            title = title,
            coverUrl = coverUrl,
            source = SourceId(sourceId),
            description = description,
            genres = genres,
            tags = genres,
            status = status,
            type = type,
            totalChapters = chapters.size,
            chapters = chapters,
            url = resolvedUrl
        )
    }

    // ─── Chapter Pages ────────────────────────────────────────────────────────

    override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> = suspendRunCatching {
        val doc = fetchDocument(chapterUrl, extraHeaders = mapOf("Referer" to resolvedBaseUrl + "/"))

        // Wave 3 flavour-reader fast path (default off): a Flavor reader
        // page yields its encrypted slots directly; anything else (or an
        // unparseable slot set) falls through to the standard base parsing
        // below on this same document.
        if (isStellarFlavourReader()) {
            flavourChapterPages(doc, chapterUrl)?.let { return@suspendRunCatching it }
        }

        // MangaReader/MangaStream themes:
        // - Standard: div#readerarea img, div#content .ts-main-image
        // - Lavascans: .reader-area .ts-main-image
        // - StellarSaber: #readerarea .ts-main-image
        // - Hijala: .readercontent .ts-main-image
        doc.select(
            "div#readerarea img, div#content img, .reader-area img, .readercontent img, " +
            ".reading-content img, img.ts-main-image, .chapter-pages img"
        )
            .mapNotNull { img ->
                // For lazy-loaded images, src may be a base64 placeholder or SVG.
                // Always prefer data-src if present, otherwise use abs:src but skip data: URIs.
                // Trim FIRST (audit 2026-12-12: leading whitespace in attrs
                // defeats the data:/startsWith guards and poisons stored URLs).
                val dataSrc = img.attr("data-src").trim().ifEmpty { null }?.takeIf { !it.startsWith("data:") }
                val absSrc = img.attr("abs:src").trim().ifEmpty { null }
                val src = img.attr("src").trim().ifEmpty { null }
                val actualSrc = dataSrc
                    ?: absSrc?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                    ?: src?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                if (actualSrc.isNullOrBlank()) return@mapNotNull null
                // absoluteUrl() for every shape (not only non-http): it trims
                // and upgrades http:// to https:// for DECLARED hosts
                // (base + signed effectiveHosts) — hijala reader data-src is
                // http:// on its own declared host (audit §1) and cleartext
                // can never load in Coil. Foreign http stays untouched and
                // fails per-resource downstream, exactly as before.
                val fullSrc = actualSrc.absoluteUrl()
                fullSrc.encodeForUrl().takeIf {
                    it.isNotBlank() && !it.contains("logo") && !it.contains("avatar") &&
                    !it.contains("loading")
                }
            }
            .filter { it.contains(".jpg") || it.contains(".png") || it.contains(".webp") || it.contains(".gif") || it.contains("wp-content") || it.contains("blogger.googleusercontent") }
            .distinct()
            .mapIndexed { index, src ->
                ChapterPage(
                    index = index,
                    url = src,
                    headers = buildImageHeaders(src, chapterUrl)
                )
            }.ifEmpty {
                // Fallback: extract from ts_reader.run() JSON config
                val rawHtml = doc.outerHtml()
                val jsonMatch = Regex("ts_reader\\.run\\((\\{.*?\\})\\)").find(rawHtml)
                if (jsonMatch != null) {
                    try {
                        val json = JSONObject(jsonMatch.groupValues[1])
                        val sources = json.optJSONArray("sources") ?: JSONArray()
                        val images = sources.optJSONObject(0)?.optJSONArray("images") ?: JSONArray()
                        (0 until images.length()).mapNotNull { i ->
                            val imgSrc = images.optString(i)
                            if (imgSrc.isNotBlank() && (imgSrc.contains(".jpg") || imgSrc.contains(".png") || imgSrc.contains(".webp"))) {
                                // Same declared-host http upgrade as the main
                                // reader path above (absoluteUrl trims and
                                // upgrades http:// for declared hosts only).
                                val upgraded = imgSrc.absoluteUrl()
                                ChapterPage(index = i, url = upgraded.encodeForUrl(), headers = buildImageHeaders(upgraded, chapterUrl))
                            } else null
                        }
                    } catch (e: Exception) {
                        ScraperTelemetry.logFailure(sourceId, "pages_ts_reader", e)
                        emptyList()
                    }
                } else emptyList()
            }
    }

    /**
     * Flavor encrypted-reader pages (generalised Wave 3 from the former
     * StellarSaberScraper override, behaviour preserved): chapter HTML
     * exposes `img.reader__page[data-cdn-url]` slots (transparent-GIF
     * placeholders) plus `flavorReaderData` (`chapterId`, `cdnNonce`).
     * Returns the `.bin` slots as pages (key fetched app-side into
     * [stellarKeyStore] when wired; decryption itself happens lazily in
     * the Coil interceptor), or null when this is not a Flavor reader /
     * no slot resolves — the caller then runs the standard base parsing.
     */
    protected suspend fun flavourChapterPages(
        doc: org.jsoup.nodes.Document,
        chapterUrl: String
    ): List<ChapterPage>? {
        val slots = doc.select("img.reader__page[data-cdn-url]")
        if (slots.isEmpty()) return null
        val scripts = doc.select("script").map { it.html() }
        val chapterId = scripts.firstNotNullOfOrNull { html ->
            Regex("""chapterId\s*[:=]\s*["']?(\d+)""").find(html)?.groupValues?.get(1)
        } ?: doc.selectFirst("[data-chapter-id]")?.attr("data-chapter-id")?.ifBlank { null }
        val cdnNonce = scripts.firstNotNullOfOrNull { html ->
            Regex("""cdnNonce\s*[:=]\s*["']([^"']+)""").find(html)?.groupValues?.get(1)
        }
        val ajaxNonce = scripts.firstNotNullOfOrNull { html ->
            Regex("""["']nonce["']\s*:\s*["']([^"']+)""").find(html)?.groupValues?.get(1)
        }
        val store = stellarKeyStore()
        if (store != null && !chapterId.isNullOrBlank() && !cdnNonce.isNullOrBlank()) {
            // Failure here must not fail the chapter: fall back to the base path below.
            // U-13: cancellation-aware — a cancelled key fetch aborts the
            // chapter instead of silently continuing with a missing key.
            suspendRunCatching {
                store.put(chapterUrl, fetchCdnKey(chapterId, cdnNonce, ajaxNonce, chapterUrl))
            }
        }
        return slots.mapIndexedNotNull { index, img ->
            val cdnUrl = img.attr("abs:data-cdn-url").trim().ifEmpty { img.attr("data-cdn-url").trim() }
            if (cdnUrl.isBlank()) return@mapIndexedNotNull null
            // absoluteUrl(): declared-host http upgrade parity with the
            // standard reader path (the flavour CDN is manifest-declared).
            val url = cdnUrl.absoluteUrl()
            ChapterPage(index = index, url = url, headers = buildImageHeaders(url, chapterUrl))
        }.ifEmpty { null }
    }

    /**
     * `POST admin-ajax.php action=flavor_cdn_get_key` → base64 16-byte key.
     * Throws on any deviation (caught by the caller's suspendRunCatching →
     * base-path fallback): volatile nonces and keys must never hard-fail
     * the chapter. The key is returned to the caller for app-side storage
     * only; it never enters a DTO or config.
     */
    private suspend fun fetchCdnKey(
        chapterId: String,
        cdnNonce: String,
        ajaxNonce: String?,
        chapterUrl: String
    ): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val form = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("action", "flavor_cdn_get_key")
            .addFormDataPart("chapter_id", chapterId)
            .addFormDataPart("nonce", cdnNonce)
        if (!ajaxNonce.isNullOrBlank()) form.addFormDataPart("_ajax_nonce", ajaxNonce)
        // Solver cookies MUST ride along: the endpoint sits behind the same
        // Cloudflare gate as the chapter page, and fetchDocument (the path
        // that cleared the challenge) attaches them via
        // resolveCookieForUrl — this raw call previously sent none, so on
        // CF-gated flavour sources the key POST drew a 403 interstitial
        // (non-JSON → refused → slots returned keyless → .bin undecryptable:
        // "CF cleared but fully broken", stellarsaber user report).
        val keyCookies = getCookiesForDomain("$resolvedBaseUrl/wp-admin/admin-ajax.php")
        val request = okhttp3.Request.Builder()
            .url("$resolvedBaseUrl/wp-admin/admin-ajax.php")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", chapterUrl.encodeForHeader())
            .header("X-Requested-With", "XMLHttpRequest")
            .apply { if (!keyCookies.isNullOrBlank()) header("Cookie", keyCookies) }
            .post(form.build())
            .build()
        val body = client.newCall(request).execute().use { it.body?.string().orEmpty() }
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: error("stellar: key endpoint returned non-JSON")
        if (!json.optBoolean("success", false)) error("stellar: key endpoint refused")
        val keyB64 = json.optJSONObject("data")?.optString("key").orEmpty()
        val key = runCatching { java.util.Base64.getDecoder().decode(keyB64) }.getOrNull()
        require(key != null && key.size == StellarCrypto.KEY_BYTES) { "stellar: bad key bytes" }
        key
    }

    // ─── Search ───────────────────────────────────────────────────────────────

    override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> = suspendRunCatching {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) "${resolvedBaseUrl}/?s=$encoded" else "${resolvedBaseUrl}/page/$page/?s=$encoded"
        // Probe-fallback (Madara parity): a primary-shape failure (WAF/CF
        // on the root search path) must not kill the search when the
        // archive/listPath shape still serves. Both failing surfaces the
        // PRIMARY failure, keeping CF typed for solver routing.
        val primary = suspendRunCatching { fetchDocument(url) }
        val results = primary.getOrNull()?.let { parseMangaCards(it) }.orEmpty()
        if (results.isNotEmpty()) return@suspendRunCatching results

        val fallbackUrl = if (page <= 1) {
            "${resolvedBaseUrl}${listPath}?s=$encoded"
        } else {
            "${resolvedBaseUrl}${listPath}page/$page/?s=$encoded"
        }
        val fallbackDoc = suspendRunCatching { fetchDocument(fallbackUrl) }.getOrNull()
        if (fallbackDoc != null) {
            val fallbackResults = parseMangaCards(fallbackDoc)
            if (fallbackResults.isNotEmpty()) return@suspendRunCatching fallbackResults
        }
        primary.exceptionOrNull()?.let { throw it }
        results
    }

    // ─── Browse ───────────────────────────────────────────────────────────────

    override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> = suspendRunCatching {
        val url = "${resolvedBaseUrl}${listPath}?genre[]=${java.net.URLEncoder.encode(genre, "UTF-8")}&page=$page"
        val doc = fetchDocument(url)
        parseMangaCards(doc)
    }

    override suspend fun getPopularManga(): Result<List<MangaItem>> = suspendRunCatching {
        val url = "${resolvedBaseUrl}${listPath}?order=popular"
        val doc = fetchDocument(url)
        parseMangaCards(doc)
    }

    override suspend fun browseManga(
        page: Int,
        genre: String?,
        status: MangaStatus?,
        type: MangaType?,
        sortBy: SortBy
    ): Result<List<MangaItem>> = suspendRunCatching {
        val order = when (sortBy) {
            SortBy.POPULARITY -> "popular"
            SortBy.RATING -> "rating"
            SortBy.OLDEST -> "title"
            SortBy.LATEST -> "update"
        }
        val params = mutableListOf("order=$order", "page=$page")
        genre?.takeIf { it.isNotBlank() }?.let { params += "genre[]=${java.net.URLEncoder.encode(it, "UTF-8")}" }
        val doc = fetchDocument("${resolvedBaseUrl}${listPath}?${params.joinToString("&")}")
        parseMangaCards(doc)
    }

    override suspend fun getGenres(): Result<List<String>> = suspendRunCatching {
        val doc = fetchDocument("${resolvedBaseUrl}${listPath}")
        doc.select(".quickfilter .genrez label, .advanced-search .genres label, ul.genrez li label")
            .map { it.text().cleanText() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    protected open fun parseLatestChapters(doc: org.jsoup.nodes.Document): List<LatestChapterItem> {
        val latestItems = mutableListOf<LatestChapterItem>()

        doc.select(".listupd .bs .bsx, .bixbox.hothome .bs .bsx, .big-slider .swiper-slide").forEach { card ->
            val linkEl = card.selectFirst("a[href]")
                ?: return@forEach
            val imgEl = card.selectFirst("img")
            val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
            // Extract slug from URL - handle /manga/slug/ and direct /slug/ patterns
            val slug = href.substringBefore("?").trimEnd('/').let { url ->
                val segments = url.split("/")
                val last = segments.lastOrNull() ?: ""
                if (last.isNotBlank() && !last.startsWith("page")) last
                else segments.dropLast(1).lastOrNull() ?: ""
            }.trimEnd('/')
            if (slug.isBlank()) return@forEach

            // Lazy rule: abs:src may BE a base64 placeholder — data-src first,
            // data: URIs never (caught by MangaReaderThemeFixtureTest).
            val coverUrl = imgEl?.preferredImageUrl()?.absoluteUrl().orEmpty()

            val title = card.selectFirst(".tt, .bigor .adds .epxs")?.text()?.cleanText()
                ?: linkEl.attr("title").cleanText().ifBlank { slug }

            // Home cards may link to the SERIES page with a "الفصل N" chip (no
            // explicit chapter URL). Previously we dropped these (regression:
            // latest always empty on Hijala/Lava). Now emit them with the series
            // URL as chapterUrl and the chip number — the reader resolves the
            // exact chapter via detail. Only drop when we have NEITHER a chapter
            // link NOR a chip number.
            val chapterLink = card.selectFirst("a[href*='chapter'], .chapter-item a[href], .eplast a[href]")
            val chapterUrl = (chapterLink?.attr("abs:href")?.ifEmpty { chapterLink?.attr("href").orEmpty() } ?: href)
            if (chapterUrl.isBlank()) return@forEach

            val chapterNumber = chapterLink?.attr("data-num")?.toFloatOrNull()
                ?: chapterLink?.text()?.let { ScraperText.firstChapterNumber(it) }
                ?: ScraperText.firstChapterNumber(card.selectFirst(".epxs, .chapternum, .ch-num")?.text())
                ?: ScraperText.lastSegmentNumber(chapterUrl)
                ?: return@forEach

            latestItems.add(
                LatestChapterItem(
                    mangaId = "${sourceId}_$slug",
                    mangaSlug = slug,
                    mangaTitle = title,
                    coverUrl = coverUrl,
                    chapterNumber = chapterNumber,
                    chapterUrl = chapterUrl,
                    timeAgo = "",
                    source = SourceId(sourceId)
                )
            )
        }
        return latestItems.distinctBy { it.mangaId }
    }

    protected open fun parsePopularManga(doc: org.jsoup.nodes.Document): List<MangaItem> {
        // Try sidebar popular widget first, then fall back to the main list
        val sidebar = doc.select(".popular-item-wrap, .widget_manga_popular .popular-item-wrap, .sidebar .popular-item-wrap, .serieslist.pop li").mapNotNull { item ->
            val img = item.selectFirst("img") ?: return@mapNotNull null
            val link = item.selectFirst("a[href]") ?: return@mapNotNull null
            val title = item.selectFirst(".post-title a, .popular-title, h3 a, h2 a")?.text()?.cleanText()
                ?: link.attr("title").cleanText()
            val href = link.attr("abs:href").ifEmpty { link.attr("href").absoluteUrl() }
            val slug = href.substringBefore("?").trimEnd('/').let { url ->
                val segments = url.split("/")
                val last = segments.lastOrNull() ?: ""
                if (last.isNotBlank() && !last.startsWith("page")) last
                else segments.dropLast(1).lastOrNull() ?: ""
            }.trimEnd('/')
            if (slug.isBlank()) return@mapNotNull null
            MangaItem(
                id = "${sourceId}_$slug",
                slug = slug,
                title = title,
                coverUrl = img.preferredImageUrl()?.absoluteUrl().orEmpty(),
                source = SourceId(sourceId),
                url = href
            )
        }.distinctBy { it.id }
        return if (sidebar.isNotEmpty()) sidebar.take(10)
        else parseMangaCards(doc).take(10)
    }

    protected open fun parseMangaCards(doc: org.jsoup.nodes.Document): List<MangaItem> {
        val results = mutableListOf<MangaItem>()

        // Pattern 1: Standard MangaReader — .listupd .bs .bsx
        doc.select(
            ".listupd .bs .bsx, .bs .bsx, .bsx, .bixbox .bsx, .listupd .bs"
        ).forEach { card ->
            val linkEl = card.selectFirst("a[href]")
                ?: return@forEach
            val imgEl = card.selectFirst("img")
            val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
            val slug = href.substringBefore("?").trimEnd('/').let { url ->
                val segments = url.split("/")
                val last = segments.lastOrNull() ?: ""
                if (last.isNotBlank() && !last.startsWith("page")) last
                else segments.dropLast(1).lastOrNull() ?: ""
            }.trimEnd('/')
            if (slug.isBlank() || slug == "manga") return@forEach
            val title = card.selectFirst(".tt, .bigor .tt, h3 a, .entry-title, .post-title a")?.text()?.cleanText()
                ?: imgEl?.attr("alt")?.cleanText()
                ?: linkEl.attr("title").cleanText().ifBlank { slug }
            if (title.isBlank()) return@forEach
            // Lazy rule: abs:src may BE a base64 placeholder — data-src first,
            // data: URIs never (caught by MangaReaderThemeFixtureTest).
            val coverUrl = imgEl?.preferredImageUrl()?.absoluteUrl().orEmpty()
            results.add(
                MangaItem(
                    id = "${sourceId}_$slug",
                    slug = slug,
                    title = title,
                    coverUrl = coverUrl,
                    source = SourceId(sourceId),
                    url = href
                )
            )
        }

        // Pattern 2: Lavascans — .manga-list-grid article.legend-card or .magma-grid article.legend-card
        if (results.isEmpty()) {
            doc.select("article.legend-card").forEach { card ->
                val linkEl = card.selectFirst("a.legend-poster[href*='/manga/']") ?: return@forEach
                val imgEl = card.selectFirst("img.legend-img, img")
                val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
                val slug = ScraperText.slugFromHref(href) ?: return@forEach
                val title = imgEl?.attr("alt")?.cleanText()
                    ?: card.selectFirst(".legend-info h3, .legend-title")?.text()?.cleanText()
                    ?: slug
                // Same lazy rule as Pattern 1: data-src first, never data: URIs.
                val coverUrl = imgEl?.preferredImageUrl()?.absoluteUrl().orEmpty().orEmpty()
                results.add(
                    MangaItem(
                        id = "${sourceId}_$slug",
                        slug = slug,
                        title = title,
                        coverUrl = coverUrl,
                        source = SourceId(sourceId),
                        url = href
                    )
                )
            }
        }

        // Pattern 3: StellarSaber sidebar — .listupd li .imgseries
        if (results.isEmpty()) {
            doc.select(".listupd li, .serieslist li").forEach { li ->
                val linkEl = li.selectFirst("a.series[href*='/manga/'], a[href*='/manga/']") ?: return@forEach
                val imgEl = li.selectFirst("img.ts-post-image, img")
                val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
                val slug = ScraperText.slugFromHref(href) ?: return@forEach
                val title = linkEl.text().cleanText().ifBlank {
                    imgEl?.attr("alt")?.cleanText() ?: slug
                }
                // Same lazy rule as Pattern 1: data-src first, never data: URIs.
                val coverUrl = imgEl?.preferredImageUrl()?.absoluteUrl().orEmpty().orEmpty()
                results.add(
                    MangaItem(
                        id = "${sourceId}_$slug",
                        slug = slug,
                        title = title,
                        coverUrl = coverUrl,
                        source = SourceId(sourceId),
                        url = href
                    )
                )
            }
        }

        return results.distinctBy { it.id }
    }
}
