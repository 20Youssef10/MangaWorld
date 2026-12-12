package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Reusable scraper for WordPress + Madara theme sites.
 *
 * Madara sites use:
 * - AJAX-based manga listing at wp-admin/admin-ajax.php
 * - AJAX-based chapter loading
 * - POST-based search
 * - Standard CSS selectors for manga cards and detail pages
 *
 * Subclasses only need to override domain-specific overrides.
 */
open class MadaraBaseScraper(
    client: OkHttpClient,
    sourceId: String,
    defaultBaseUrl: String,
    settingsRepo: SettingsRepository,
    protected val datePattern: String = "d MMMM، yyyy",
    protected val ajaxSearchAction: String = "madara_load_more",
    pluginDescriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest? = null
) : BaseScraperImpl(client, sourceId, defaultBaseUrl, settingsRepo, pluginDescriptor) {

    protected open val listPath: String = "/manga/"

    // ─── Descriptor config axes (Train A slice 3) ────────────────────────────
    // Null/absent defaults reproduce today's ladder byte-for-byte; only an
    // explicit manifest value (threaded by DescriptorScraper) changes a step.
    // Builtin subclasses override none of these, so builtin behavior is
    // unchanged by construction.

    /** Chapter-list strategy (`ChapterListStrategy.*`); null = full ladder. */
    protected open val chapterListStrategy: String? = null

    /** Slug-ajax chapter path (ladder step 2); default is today's hardcode. */
    protected open val chapterAjaxPath: String = "/ajax/chapters/"

    /** Preferred numeric admin-ajax action (ladder step 3); tried first. */
    protected open val chapterAction: String? = null

    protected fun parseArabicDate(text: String): Long? =
        ScraperText.parseArabicDate(text) ?: runCatching {
            java.text.SimpleDateFormat(datePattern, java.util.Locale("ar")).parse(text.trim())?.time
        }.getOrNull()

    // ─── Home ─────────────────────────────────────────────────────────────────

    override suspend fun getHomeData(): Result<HomeData> = suspendRunCatching {
        val doc = fetchDocument(resolvedBaseUrl)
        val latestChapters = parseMadaraLatestChapters(doc)
        val popular = parseMadaraPopularManga(doc)

        HomeData(
            featured = popular.take(8),
            latestChapters = latestChapters.take(30),
            trending = popular.distinctBy { it.id }
        )
    }

    // ─── Manga Detail ─────────────────────────────────────────────────────────

    override suspend fun getMangaDetail(slug: String): Result<MangaDetail> = suspendRunCatching {
        // Progressive URL resolution: try /manga/ → /comics/ → /manhwa/ → bare /
        // Some Madara sites use different path prefixes for manga detail pages.
        // Check for DETAIL-SPECIFIC elements (not just any Madara element) to avoid
        // matching library/list pages which may have .post-title in manga cards.
        val isMangaDetailPage: (org.jsoup.nodes.Document?) -> Boolean = { d ->
            // Reject CF interstitials that wear a 200 status (blockout page
            // accepted as detail then shows "Access Denied" + 0 chapters).
            if (d == null) false else {
                val t = d.title().lowercase()
                val isInterstitial = t.contains("just a moment") || t.contains("attention required") ||
                    t.contains("access denied")
                !isInterstitial && (
                    d.selectFirst(".summary_image, .profile-manga .summary_image") != null ||
                        (d.selectFirst("h1.entry-title") != null && d.selectFirst(".listing-chapters_wrap, .eplister, #chapterlist") != null)
                    )
            }
        }
        val pathsToTry = listOf("/manga/", "/comics/", "/manhwa/")
        var url = ""
        var doc: org.jsoup.nodes.Document? = null
        var cfException: CloudflareChallengeException? = null
        for (path in pathsToTry) {
            val tryUrl = "${resolvedBaseUrl}$path$slug/"
            val tryDoc = suspendRunCatching { fetchDocument(tryUrl) }
                .onFailure { e -> if (cfException == null && e is CloudflareChallengeException) cfException = e }
                .getOrNull()
            if (tryDoc != null) {
                val isExplicit404 = tryDoc.selectFirst("body.error-404, body.page-not-found, .page-404, .error-page") != null
                if (!isExplicit404 && isMangaDetailPage(tryDoc)) {
                    url = tryUrl
                    doc = tryDoc
                    break
                }
            }
        }
        // Last resort: try the slug directly on the base URL (for hijala-like sites)
        if (doc == null) {
            val bareUrl = "${resolvedBaseUrl}/$slug/"
            val bareDoc = suspendRunCatching { fetchDocument(bareUrl) }
                .onFailure { e -> if (cfException == null && e is CloudflareChallengeException) cfException = e }
                .getOrNull()
            if (bareDoc != null && isMangaDetailPage(bareDoc)) {
                url = bareUrl
                doc = bareDoc
            }
        }
        if (doc == null && cfException != null) throw cfException!!
        doc ?: error("Could not load manga detail for $slug")

        // Cover: try each selector IN PRIORITY ORDER, never as one union.
        // Jsoup `selectFirst` on a comma-union returns the first match in
        // DOCUMENT order, not selector-list order — on the custom-theme
        // forks (orgmanga/likeyhua/linkmanga/mangalek/leko/leo) and stock
        // Madara alike, the header logo carries `img.img-responsive` and
        // precedes `.summary_image`, so the union silently extracted the
        // SITE LOGO as the detail cover (user report 2026-12-12: list
        // covers fine — card-scoped — detail cover broken). The
        // og/twitter meta is the last resort when no img yields a URL.
        val coverSelectors = listOf(
            ".summary_image img", ".profile-manga img",
            "img.wp-post-image", ".thumb img", "img.img-responsive"
        )
        var coverUrl = ""
        for (sel in coverSelectors) {
            val img = doc.selectFirst(sel) ?: continue
            val usable = img.usableCoverUrl() ?: continue
            coverUrl = usable.absoluteUrl()
            if (coverUrl.isNotBlank()) break
        }
        if (coverUrl.isBlank()) {
            coverUrl = doc.metaImageUrl()
                ?.absoluteUrl(doc.baseUri().ifBlank { resolvedBaseUrl }) ?: ""
        }

        // Title: also sequential, never one union. The `.post-title`
        // CONTAINER precedes its own `h1` in DOM order, so the union took
        // the container text — on asq3 that prepends the badge span
        // ("3asq One Piece" vs list title "One Piece"). Prefer the h1
        // itself; the container (badges stripped) and og:title are only
        // fallbacks. Never take an h1 inside <noscript> (Madara CF
        // "Access Denied" noscript block is first in DOM order and would
        // win selectFirst, verified live 2026-11-06).
        fun usableTitleText(el: org.jsoup.nodes.Element?): String? {
            if (el == null) return null
            if (el.parents().any { it.tagName().equals("noscript", ignoreCase = true) }) return null
            return el.text().cleanText()
                .takeIf { it.isNotBlank() && !it.equals("Access Denied", ignoreCase = true) }
        }
        var title: String? = null
        for (sel in listOf(".post-title h1", "h1.entry-title", "h1")) {
            title = doc.select(sel).firstNotNullOfOrNull { usableTitleText(it) }
            if (title != null) break
        }
        if (title == null) {
            val container = doc.selectFirst(".post-title")?.let { el ->
                if (el.parents().any { it.tagName().equals("noscript", ignoreCase = true) }) null else el
            }
            title = container?.let { el ->
                val copy = el.clone()
                copy.select(".manga-title-badges, .badge").remove()
                usableTitleText(copy)
            }
        }
        if (title == null) {
            title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.cleanText()?.takeIf { it.isNotBlank() }
        }
        title = title ?: slug

        val description = doc.selectFirst(".description-summary p, .summary__content p, .manga-excerpt, .summary__content h4")
            ?.text()?.cleanText()
            ?: doc.selectFirst(".description-summary, .summary__content, .manga-excerpt")?.text()?.cleanText()
            ?: ""

        // Status
        val statusEl = doc.select(".post-content_item").firstOrNull { item ->
            item.selectFirst(".summary-heading")?.text()?.let {
                it.contains("الحالة") || it.contains("Status")
            } == true
        }
        val status = MangaStatus.from(statusEl?.selectFirst(".summary-content")?.text()?.cleanText())

        fun metaValue(label: String): String? {
            return doc.select(".post-content_item").firstOrNull { item ->
                item.selectFirst(".summary-heading")?.text()?.contains(label) == true
            }?.selectFirst(".summary-content")?.text()?.cleanText()?.ifBlank { null }
        }

        val alternativeTitles = metaValue("Alternative")
            ?.split("/", "|", "،", ",")
            ?.map { it.cleanText() }
            ?.filter { it.isNotBlank() }
            ?.distinct() ?: emptyList()

        // Madara sites render "Updating"/"غير متوفر" placeholders — never surface
        // them as person names (Finding 11, v9.5.4).
        val authorName = metaValue("الكاتب") ?: metaValue("Author")
            ?.takeUnless { it.equals("Updating", true) || it.isBlank() }
        val artistName = metaValue("الرسام") ?: metaValue("Artist")
            ?.takeUnless { it.equals("Updating", true) || it.isBlank() }

        val genres = doc.select(".genres-content a, .c-cat-list a").map { it.text().cleanText() }
            .ifEmpty {
                doc.select(".post-content_item").firstOrNull { item ->
                    item.selectFirst(".summary-heading")?.text()?.let {
                        it.contains("التصنيف") || it.contains("Genre")
                    } == true
                }?.select(".summary-content a")?.map { it.text().cleanText() } ?: emptyList()
            }
            .filter { it.isNotBlank() }

        val bodyText = doc.body().text()
        val type = MangaType.from(
            when {
                bodyText.contains("مانهوا كورية", true) || bodyText.contains("manhwa", true) -> "manhwa"
                bodyText.contains("مانهوا صينية", true) || bodyText.contains("manhua", true) -> "manhua"
                bodyText.contains("مانجا", true) || bodyText.contains("manga", true) -> "manga"
                else -> null
            }
        )

        // Try to get full chapter list via AJAX
        val chapters = tryAjaxChapters(doc, slug, url)

        val viewsText = ScraperText.extractViews(doc.body().text())?.toString()

        MangaDetail(
            id = "${sourceId}_$slug",
            slug = slug,
            title = title,
            coverUrl = coverUrl,
            source = SourceId(sourceId),
            alternativeTitles = alternativeTitles,
            authorName = authorName,
            artistName = artistName,
            description = description,
            genres = genres,
            tags = genres,
            status = status,
            type = type,
            views = viewsText,
            totalChapters = chapters.size,
            chapters = chapters,
            url = url
        )
    }

    // ─── Chapter Pages ────────────────────────────────────────────────────────

    override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> = suspendRunCatching {
        val doc = fetchDocument(chapterUrl, extraHeaders = mapOf("Referer" to resolvedBaseUrl + "/"))

        // Madara theme: .reading-content .page-break img
        doc.select(".reading-content .page-break img, .reading-content img, .page-break img, img.wp-manga-chapter-img")
            .mapNotNull { img ->
                // For lazy-loaded images, src may be a base64 placeholder or SVG.
                // Always prefer data-src if present, otherwise use abs:src but skip data: URIs.
                // Trim FIRST (audit 2026-12-12: live reader attrs carry
                // leading spaces/tabs/newlines; padded values defeat the
                // data:/startsWith guards below and poison stored page URLs).
                val dataSrc = img.attr("data-src").trim().ifEmpty { null }
                    ?.takeIf { !it.startsWith("data:") }
                val absSrc = img.attr("abs:src").trim().ifEmpty { null }
                val src = img.attr("src").trim().ifEmpty { null }
                val actualSrc = dataSrc
                    ?: absSrc?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                    ?: src?.takeIf { !it.startsWith("data:") && !it.contains("readerarea.svg") }
                if (actualSrc.isNullOrBlank()) return@mapNotNull null
                val fullSrc = if (actualSrc.startsWith("http")) actualSrc else actualSrc.absoluteUrl()
                fullSrc.encodeForUrl().takeIf {
                    it.isNotBlank() && !it.contains("logo") && !it.contains("avatar") &&
                    !it.contains("loading") && !it.contains("placeholder")
                }
            }
            .distinct()
            .mapIndexed { index, src ->
                ChapterPage(
                    index = index,
                    url = src,
                    headers = buildImageHeaders(src, chapterUrl)
                )
            }
    }

    // ─── Search ───────────────────────────────────────────────────────────────

    override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> = suspendRunCatching {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        // Try standard GET search first
        val url = "${resolvedBaseUrl}/?s=$encoded&post_type=wp-manga&paged=$page"
        // Probe, don't fail fast: a primary-shape failure (WAF 404 on the
        // paged query, or a CF interstitial on the root search path) must
        // not kill the search when the archive-path shape still serves —
        // on device the primary shape intermittently 404s/CFs while the
        // listPath shape returns 200 (Crashlytics 2026-12-12: asq3
        // SourceHttpException 404 recorded from the search fetch, its URL
        // query-stripped to the root). Both shapes failing surfaces the
        // PRIMARY failure, so CF stays typed for the solver routing.
        val primary = suspendRunCatching { fetchDocument(url) }
        val results = primary.getOrNull()?.let { parseMangaGrid(it) }.orEmpty()
        if (results.isNotEmpty()) return@suspendRunCatching results

        // Fallback: try /{listPath}/ path search — WP archives paginate via
        // /page/N/, not ?page= (which repeats page-1 results) (L-review).
        val url2 = if (page <= 1) {
            "${resolvedBaseUrl}${listPath}?s=$encoded"
        } else {
            "${resolvedBaseUrl}${listPath}page/$page/?s=$encoded"
        }
        val doc2 = suspendRunCatching { fetchDocument(url2) }.getOrNull()
        if (doc2 != null) {
            val results2 = parseMangaGrid(doc2)
            if (results2.isNotEmpty()) return@suspendRunCatching results2
        }
        primary.exceptionOrNull()?.let { throw it }
        results
    }

    // ─── Browse ───────────────────────────────────────────────────────────────

    override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> = suspendRunCatching {
        val url = "${resolvedBaseUrl}${listPath}?genre=${java.net.URLEncoder.encode(genre, "UTF-8")}&page=$page"
        val doc = fetchDocument(url)
        parseMangaGrid(doc)
    }

    override suspend fun getPopularManga(): Result<List<MangaItem>> = suspendRunCatching {
        val url = "${resolvedBaseUrl}${listPath}?m_orderby=views"
        val doc = fetchDocument(url)
        parseMangaGrid(doc)
    }

    override suspend fun browseManga(
        page: Int,
        genre: String?,
        status: MangaStatus?,
        type: MangaType?,
        sortBy: SortBy
    ): Result<List<MangaItem>> = suspendRunCatching {
        val order = when (sortBy) {
            SortBy.POPULARITY -> "views"
            SortBy.RATING -> "rating"
            SortBy.OLDEST -> "alphabet"
            SortBy.LATEST -> "latest"
        }
        val pagePart = if (page <= 1) "${resolvedBaseUrl}${listPath}" else "${resolvedBaseUrl}${listPath}page/$page/"
        val params = mutableListOf("m_orderby=$order")
        genre?.takeIf { it.isNotBlank() }?.let { params += "genre=${java.net.URLEncoder.encode(it, "UTF-8")}" }
        val doc = fetchDocument(pagePart + "?" + params.joinToString("&"))
        parseMangaGrid(doc)
    }

    override suspend fun getGenres(): Result<List<String>> = suspendRunCatching {
        val doc = fetchDocument("${resolvedBaseUrl}${listPath}")
        doc.select("ul.genre-scroll-list li a, .genres-content a, .madara-dropdown .genre-item a")
            .map { it.text().cleanText() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    protected open fun parseMadaraLatestChapters(doc: org.jsoup.nodes.Document): List<LatestChapterItem> {
        val latestItems = mutableListOf<LatestChapterItem>()

        doc.select("div.page-item-detail.manga, .c-blog-listing .page-item-detail").forEach { card ->
            val imgEl = card.selectFirst(".item-thumb img.img-responsive, .item-thumb img") ?: return@forEach
            val linkEl = card.selectFirst(".item-thumb a") ?: return@forEach
            val titleEl = card.selectFirst(".post-title a, .post-title h3 a, .item-summary .post-title a")

            val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
            // Works for /manga/, /comics/, /manhwa/ layouts: take the last path
            // segment (query-stripped). substringAfterLast("/manga/") returned the
            // whole URL when the delimiter was absent, corrupting slugs (H-review).
            val slug = href.substringBefore("?").trimEnd('/').substringAfterLast('/').trimEnd('/')
            if (slug.isEmpty()) return@forEach

            val coverUrl = imgEl.preferredImageUrl()?.absoluteUrl().orEmpty()
            val title = titleEl?.text()?.cleanText() ?: slug
            val mangaId = "${sourceId}_$slug"

            card.select("a.btn-link[href*='/manga/'], .chapter-item a, a.btn-link").take(2).forEach chLoop@{ chLink ->
                val chHref = chLink.attr("abs:href").ifEmpty { chLink.attr("href").absoluteUrl() }
                val chNum = chHref.trimEnd('/').substringAfterLast("/").toFloatOrNull()
                    ?: ScraperText.firstChapterNumber(chLink.text())
                    ?: return@chLoop

                val timeEl = chLink.closest(".chapter-item, .list-chapter, .item-summary")
                    ?.selectFirst(".post-on, .chapter-release-date")
                val timeText = timeEl?.text()?.cleanText().orEmpty()

                latestItems.add(
                    LatestChapterItem(
                        mangaId = mangaId,
                        mangaSlug = slug,
                        mangaTitle = title,
                        coverUrl = coverUrl,
                        chapterNumber = chNum,
                        chapterUrl = chHref,
                        timeAgo = timeText,
                        source = SourceId(sourceId),
                        isNew = timeText.contains("ساعة") || timeText.contains("hour") ||
                                timeText.contains("دقيقة") || timeText.contains("minute") ||
                                timeText.contains("ثانية") || timeText.contains("second") ||
                                timeText.contains("لحظات") || timeText.contains("moments")
                    )
                )
            }
        }
        return latestItems.distinctBy { it.chapterUrl }
    }

    protected open fun parseMadaraPopularManga(doc: org.jsoup.nodes.Document): List<MangaItem> {
        return doc.select(".widget-manga-recent .popular-item-wrap, .sidebar .popular-item-wrap").mapNotNull { item ->
            val img = item.selectFirst(".popular-img img, img") ?: return@mapNotNull null
            val link = item.selectFirst("a[href*='/manga/'], a[href*='/comics/'], a[href*='/manhwa/']") ?: return@mapNotNull null
            val title = item.selectFirst(".post-title a, .popular-title")?.text()?.cleanText()
                ?: link.attr("title").cleanText()
            val href = link.attr("abs:href").ifEmpty { link.attr("href").absoluteUrl() }
            // Works for /manga/, /comics/, /manhwa/ layouts: take the last path
            // segment (query-stripped). substringAfterLast("/manga/") returned the
            // whole URL when the delimiter was absent, corrupting slugs (H-review).
            val slug = href.substringBefore("?").trimEnd('/').substringAfterLast('/').trimEnd('/')
            if (slug.isBlank()) return@mapNotNull null
            MangaItem(
                id = "${sourceId}_$slug",
                slug = slug,
                title = title,
                coverUrl = img.preferredImageUrl()?.absoluteUrl().orEmpty(),
                source = SourceId(sourceId),
                url = href
            )
        }
    }

    protected open fun parseMangaGrid(doc: org.jsoup.nodes.Document): List<MangaItem> {
        val results = doc.select(
            "div.page-item-detail.manga, div.c-tabs-item__content, div.row.c-tabs-item__content, " +
            "div.c-image-hover, .c-blog-listing .page-item-detail, .page-item-detail"
        ).mapNotNull { card ->
            val imgEl = card.selectFirst("img.img-responsive, .item-thumb img, img[src], img[data-src]") ?: return@mapNotNull null
            val linkEl = card.selectFirst(".post-title a[href], .item-thumb a[href], a[href*=\"/manga/\"], a[href*=\"manga/\"]")
                ?: return@mapNotNull null
            val href = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href").absoluteUrl() }
            // Extract slug from various URL patterns: /manga/slug/, /comics/slug/
            // Strip query params first to avoid polluting identifiers
            val slug = href.substringBefore("?").trimEnd('/').let { url ->
                val lastSegment = url.substringAfterLast("/")
                if (lastSegment.isNotBlank() && !lastSegment.startsWith("page")) lastSegment else url.substringAfterLast("/manga/").substringAfterLast("/comics/")
            }.trimEnd('/')
            if (slug.isEmpty()) return@mapNotNull null
            val title = card.selectFirst(".post-title a, h3 a, .post-title h3 a, .item-summary .post-title a")?.text()?.cleanText()
                ?: linkEl.attr("title").cleanText().ifBlank { slug }
            if (title.isBlank()) return@mapNotNull null
            MangaItem(
                id = "${sourceId}_$slug",
                slug = slug,
                title = title,
                coverUrl = imgEl.preferredImageUrl()?.absoluteUrl().orEmpty(),
                source = SourceId(sourceId),
                url = href
            )
        }
        return results.distinctBy { it.id }
    }

    private suspend fun tryAjaxChapters(
        doc: org.jsoup.nodes.Document,
        slug: String,
        pageUrl: String
    ): List<Chapter> {
        val allChapters = mutableListOf<Chapter>()

        // Parse inline chapters first. The row selector is manifest-overridable
        // (`config[chapterListSelector]`, resolved by `remoteSelector` from the
        // signed manifest or the compiled default): a signed descriptor can
        // retarget chapter rows without an app release.
        // Default is byte-identical to the historical theme selector.
        doc.select(
            remoteSelector(
                "chapterListSelector",
                ".listing-chapters_wrap li, .wp-manga-chapter, li.wp-manga-chapter"
            )
        ).forEach { li ->
            parseChapterLi(li, slug)?.let { allChapters.add(it) }
        }

        // Try AJAX for full chapter list — use the /ajax/chapters/ pattern
        // (which is the standard Madara endpoint used by kotatsu parsers).
        // Strategy axis (slice 3): EMBEDDED means the inline rows above are
        // the complete list by site contract, so both ajax steps are skipped;
        // every other/absent value runs today's ladder unchanged.
        if (chapterListStrategy == com.exapps.mangaworld.core.source.plugins.ChapterListStrategy.EMBEDDED) {
            return allChapters.distinctBy { it.url }.sortedByDescending { it.number }
        }
        try {
            val ajaxUrl = "${pageUrl.trimEnd('/')}$chapterAjaxPath"
            // Cookie: clearance must reach AJAX (review 2026-11-07).
            val ajaxCookies = getCookiesForDomain(ajaxUrl)
            val ajaxRequest = Request.Builder()
                .url(ajaxUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .header("Accept-Language", "ar,en;q=0.9")
                .header("Referer", pageUrl.encodeForHeader())
                .header("X-Requested-With", "XMLHttpRequest")
                .apply { if (!ajaxCookies.isNullOrBlank()) header("Cookie", ajaxCookies) }
                .post(FormBody.Builder().build())
                .build()

            val body = withContext(Dispatchers.IO) {
                client.newCall(ajaxRequest).execute().use { response ->
                    response.body?.string() ?: ""
                }
            }

            if (body.isNotBlank() && body.contains("wp-manga-chapter")) {
                val chapDoc = Jsoup.parse(body, resolvedBaseUrl)
                val ajaxChapters = chapDoc.select("li.wp-manga-chapter, li")
                    .mapNotNull { li -> parseChapterLi(li, slug) }
                // U-21: never replace a longer inline list with a partial
                // AJAX payload (a truncated AJAX response used to drop
                // older chapters silently). Prefer the longer list.
                if (ajaxChapters.isNotEmpty() && ajaxChapters.size >= allChapters.size) {
                    allChapters.clear()
                    allChapters.addAll(ajaxChapters)
                }
            }
        } catch (e: Exception) {
            ScraperTelemetry.logFailure(sourceId, "chapters_ajax", e)
        }

        // Fallback: try wp-admin AJAX (some Madara sites use this instead)
        if (allChapters.isEmpty()) {
            try {
                val postId = doc.selectFirst("input.rating-post-id")?.attr("value")
                    ?: doc.selectFirst("body")?.let { body ->
                        body.classNames().firstOrNull { it.startsWith("postid-") }
                            ?.removePrefix("postid-")
                    }

                if (!postId.isNullOrBlank()) {
                    // Configured action first (slice 3); absent config keeps
                    // today's exact list and order (manga_get_chapters first).
                    val actions = listOfNotNull(chapterAction) +
                        NUMERIC_CHAPTER_ACTIONS.filter { it != chapterAction }
                    for (action in actions) {
                        val formBody = FormBody.Builder()
                            .add("action", action)
                            .add("manga", postId)
                            .build()
                        val adminCookies = getCookiesForDomain("${resolvedBaseUrl}/wp-admin/admin-ajax.php")
                        val ajaxRequest = Request.Builder()
                            .url("${resolvedBaseUrl}/wp-admin/admin-ajax.php")
                            .header("User-Agent", USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Referer", pageUrl.encodeForHeader())
                            .header("X-Requested-With", "XMLHttpRequest")
                            .apply { if (!adminCookies.isNullOrBlank()) header("Cookie", adminCookies) }
                            .post(formBody)
                            .build()
                        val body = withContext(Dispatchers.IO) {
                            val response = client.newCall(ajaxRequest).execute()
                            response.use { it.body?.string() ?: "" }
                        }
                        // mangalik-family returns RAW HTML (<ul class="main version-chap">),
                        // not JSON {success,data}. Parse whichever the site served.
                        val htmlPayload = if (body.trimStart().startsWith("{")) {
                            runCatching {
                                val json = JSONObject(body)
                                if (json.optBoolean("success", false)) json.optString("data", "") else ""
                            }.getOrDefault("")
                        } else {
                            // Raw HTML (or a CF interstitial — Jsoup yields no chapters
                            // and the loop continues; no telemetry noise for CF).
                            body
                        }
                        if (htmlPayload.isNotBlank()) {
                            val chapDoc = Jsoup.parse(htmlPayload, resolvedBaseUrl)
                            val ajaxChapters = chapDoc.select("li.wp-manga-chapter, li")
                                .mapNotNull { li -> parseChapterLi(li, slug) }
                            if (ajaxChapters.isNotEmpty()) {
                                allChapters.addAll(ajaxChapters)
                                break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                ScraperTelemetry.logFailure(sourceId, "chapters_admin_ajax", e)
            }
        }

        return allChapters.distinctBy { it.url }.sortedByDescending { it.number }
    }

    private companion object {
        /** Numeric admin-ajax actions in today's trial order (ladder step 3). */
        val NUMERIC_CHAPTER_ACTIONS = listOf(
            "manga_get_chapters", "wp_manga_get_chapters",
            "wp-manga-get-chapters", "manga-get-chapters"
        )
    }

    // internal (not private) so fixture tests drive the real parser (F1).
    internal fun parseChapterLi(li: org.jsoup.nodes.Element, slug: String): Chapter? {
        val chLink = li.selectFirst("a[href]") ?: return null
        val chHref = chLink.attr("abs:href").ifEmpty { chLink.attr("href").absoluteUrl() }
        val chText = chLink.text().cleanText()
        // Extract ONLY the first number — prevents "الفصل 12 : 3 وحوش" → 123
        val chNum = Regex("[0-9]+(?:\\.[0-9]+)?").find(chText)?.value?.toFloatOrNull()
            ?: chHref.trimEnd('/').substringAfterLast("/").substringBefore("?").toFloatOrNull()
            ?: return null
        val dateText = li.selectFirst(".chapter-release-date .timediff i, .chapter-release-date i, .chapter-release-date span, .post-on")?.text()?.cleanText()
        val dateLong = dateText?.let { parseArabicDate(it) }
        return Chapter(
            id = "${slug}_$chNum",
            mangaId = "${sourceId}_$slug",
            number = chNum,
            title = chText.replace(Regex("الفصل\\s*[0-9.,]+\\s*[:.]*\\s*"), "").trim().ifBlank { null },
            url = chHref,
            date = dateLong,
            dateText = dateText
        )
    }
}
