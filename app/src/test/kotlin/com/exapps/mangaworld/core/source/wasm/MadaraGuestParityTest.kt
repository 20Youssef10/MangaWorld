package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.ScriptTestSupport
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.LatestChapterItem
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.SortBy
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 — generic Madara Rust/WASM guest golden suite over the
 * REAL captured fixtures for all seven Madara ids (asq3, lekmanga,
 * lekmangaonline, likemanga, linkmanga, mangaleko, mangalionz).
 *
 * Phase 8 deletion: the DescriptorScraper/MadaraBaseScraper oracle
 * was deleted (all ids serve WASM guests). Guest and oracle were
 * CI-proven DTO-equal entry-by-entry on these fixtures (percent-
 * decoding of host-encoded non-ASCII URL bytes excepted — retained
 * below), so parity became fixture-pinned goldens per id: detail
 * title/cover, chapter-list count and first chapter (ladder outcome
 * incl. slugAjax/numericAction), page count and first page URL with
 * chapter Referer, search first card, home latest first card. No
 * selector is re-implemented in test code.
 *
 * Guest binaries live at `app/src/test/resources/wasm/<id>/source.wasm`
 * (workflow `wasm-guest-build`; sources at
 * `dashboard/plugins/_incoming/<id>/src/`), served to [WasmScraper]
 * over the real [WasmRunner] + bridge by
 * [WasmTestSupport.FakeWasmFetcher] keyed by exact guest URLs.
 * lekmanga's fixture predates its mangaleknet.com repoint, so its
 * case base is the fixture host mangalik.net with the live host list.
 */
class MadaraGuestParityTest {

    private data class Case(
        val id: String,
        val baseUrl: String,
        val hosts: Set<String>,
        val config: Map<String, String>,
        val slug: String,
        val detailPath: String,
        val chapterUrl: String,
        val listPath: String
    )

    private val cases = listOf(
        Case(
            id = "asq3",
            baseUrl = "https://3asq.online",
            hosts = setOf("3asq.online"),
            config = mapOf(
                "chapterAjaxPath" to "/ajax/chapters/",
                "chapterListStrategy" to "slugAjax",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "one-piece",
            detailPath = "/manga/one-piece/",
            chapterUrl = "https://3asq.online/manga/one-piece/1201-1/",
            listPath = "/manga/"
        ),
        Case(
            // Fixture predates the live v2 repoint to mangaleknet.com;
            // base is the fixture host, hosts/config are the live v2 set.
            id = "lekmanga",
            baseUrl = "https://mangalik.net",
            hosts = setOf(
                "mangaleknet.com", "mangalek.mangaleknet.com",
                "tempsolo.mangalik.net", "mangalik.net", "io.mangalik.net"
            ),
            config = mapOf(
                "chapterAction" to "manga_get_chapters",
                "chapterListStrategy" to "numericAction",
                "imageRefererPolicy" to "chapter",
                "listPath" to "/manga/",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "wanna-go-grocery-shopping-together",
            detailPath = "/manga/wanna-go-grocery-shopping-together/",
            chapterUrl = "https://mangalik.net/manga/wanna-go-grocery-shopping-together/58/",
            listPath = "/manga/"
        ),
        Case(
            id = "lekmangaonline",
            baseUrl = "https://lekmanga.online",
            hosts = setOf("lekmanga.online", "sky.lekmanga.online", "tempmore.lekmanga.online"),
            config = mapOf(
                "imageRefererPolicy" to "chapter",
                "listPath" to "/comics/",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "wanna-go-grocery-shopping-together",
            detailPath = "/comics/wanna-go-grocery-shopping-together/",
            chapterUrl = "https://lekmanga.online/comics/wanna-go-grocery-shopping-together/59/",
            listPath = "/comics/"
        ),
        Case(
            id = "likemanga",
            baseUrl = "https://like-manga.net",
            hosts = setOf("like-manga.net", "likehua.like-manga.net", "templikey.like-manga.net"),
            config = mapOf(
                "imageRefererPolicy" to "chapter",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "wanna-go-grocery-shopping-together",
            detailPath = "/manga/wanna-go-grocery-shopping-together/",
            chapterUrl = "https://like-manga.net/manga/wanna-go-grocery-shopping-together/57/",
            listPath = "/manga/"
        ),
        Case(
            id = "linkmanga",
            baseUrl = "https://link-manga.net",
            // link-manga.com occurs in the fixture (logo-grade host);
            // widened test-side so fixture parity is not host-blocked.
            hosts = setOf(
                "link-manga.net", "link.link-manga.net",
                "tempdarko.link-manga.net", "link-manga.com"
            ),
            config = mapOf(
                "imageRefererPolicy" to "chapter",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "the-cruelty-of-salvation",
            detailPath = "/manga/the-cruelty-of-salvation/",
            chapterUrl = "https://link-manga.net/manga/the-cruelty-of-salvation/33/",
            listPath = "/manga/"
        ),
        Case(
            id = "mangaleko",
            baseUrl = "https://mangaleknet.com",
            hosts = setOf(
                "mangaleknet.com", "mangalek.mangaleknet.com",
                "tempsolo.mangalik.net", "manga-leko.site",
                "moon.manga-leko.site", "templuner.manga-leko.site"
            ),
            config = mapOf(
                "chapterAction" to "manga_get_chapters",
                "chapterListStrategy" to "numericAction",
                "imageRefererPolicy" to "chapter",
                "listPath" to "/manga/",
                "searchAction" to "wp-manga-search-manga"
            ),
            slug = "ceres-the-time-healer",
            detailPath = "/manga/ceres-the-time-healer/",
            chapterUrl = "https://mangaleknet.com/manga/ceres-the-time-healer/40/",
            listPath = "/manga/"
        ),
        Case(
            id = "mangalionz",
            baseUrl = "https://lionzmanga.com",
            // manga-lionz.org is the fixture's undeclared canonical/og
            // host (audit §18 — parsers must not follow it); widened
            // test-side only so a fixture og:image cannot host-block.
            hosts = setOf(
                "lionzmanga.com", "lionz.lionzmanga.com",
                "tempmanhwa.starzmanga.org", "manga-lionz.org",
                "lionz.manga-lionz.org"
            ),
            config = emptyMap(),
            slug = "ceres-the-time-healer",
            detailPath = "/manga/ceres-the-time-healer/",
            chapterUrl = "https://lionzmanga.com/manga/ceres-the-time-healer/40/",
            listPath = "/manga/"
        )
    )

    // ─── fixture-pinned goldens (derived from the captured fixtures via the
    // deleted oracle's selectors/axes; guest output was CI-proven equal) ──────

    private data class Golden(
        val detailTitle: String,
        val detailCover: String,
        // `.post-total-rating .score` average when positive (live-verified
        // on asq3 2026-12-14: score 4.5 live / 4.7 fixture); unrated
        // widgets (score 0: lekmanga/lekmangaonline/likemanga fixtures)
        // stay null — never a false 0.0. The deleted descriptor oracle
        // emitted no rating; goldens carry the fixture truth.
        val detailRating: Float?,
        // First chapter's `<span class="views">` count where the source
        // carries one (asq3 slugAjax payload rows only; null elsewhere).
        val firstChapterViews: Int?,
        val chapterCount: Int,
        val firstChapterNumber: Float,
        val firstChapterUrl: String,
        val pageCount: Int,
        val firstPageUrl: String,
        val searchFirstSlug: String,
        val searchFirstTitle: String,
        val homeLatestFirstSlug: String,
        val homeLatestFirstChapter: Float,
        // Browse (parseMangaGrid) first card — NOT always the latest-rail
        // first card: grid validity is looser than the latest rail's
        // (.item-thumb required there), so asq3's browse leads with
        // one-piece while its latest rail leads with tower-of-god-s3-2
        // (CI run 49134853631; guest==oracle parity-proven values).
        val browseFirstSlug: String
    )

    private val goldens = mapOf(
        "asq3" to Golden(
            detailTitle = "One Piece",
            detailCover = "https://3asq.online/wp-content/uploads/2019/04/v1-1.jpg",
            detailRating = 4.7f,
            firstChapterViews = 142557,
            chapterCount = 50,
            firstChapterNumber = 1201.1f,
            firstChapterUrl = "https://3asq.online/manga/one-piece/1201-1/",
            pageCount = 18,
            firstPageUrl = "https://3asq.online/wp-content/uploads/WP-manga/data/manga_5ca2daf920c76/fde60640f1c48808e73c3faa45f862ea/00a.png",
            searchFirstSlug = "naruto-digital-colored",
            searchFirstTitle = "Naruto – Digital Colored",
            homeLatestFirstSlug = "tower-of-god-s3-2",
            homeLatestFirstChapter = 223f,
            browseFirstSlug = "one-piece"
        ),
        "lekmanga" to Golden(
            detailTitle = "Wanna Go Grocery Shopping Together",
            detailCover = "https://io.mangalik.net/wp-content/uploads/2026/09/images-9-193x278.jpg",
            detailRating = null,
            firstChapterViews = null,
            chapterCount = 59,
            firstChapterNumber = 59f,
            firstChapterUrl = "https://mangalik.net/manga/wanna-go-grocery-shopping-together/59/",
            pageCount = 29,
            firstPageUrl = "https://tempsolo.mangalik.net/manga/arb1/data/manga_6aac22f49a44c/19a3d6a055f493f2f675040ed2666c82/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "wanna-go-grocery-shopping-together",
            homeLatestFirstChapter = 59f,
            browseFirstSlug = "wanna-go-grocery-shopping-together"
        ),
        "lekmangaonline" to Golden(
            detailTitle = "Wanna Go Grocery Shopping Together",
            detailCover = "https://sky.lekmanga.online/wp-content/uploads/2026/09/images-9-193x278.jpg",
            detailRating = null,
            firstChapterViews = null,
            chapterCount = 59,
            firstChapterNumber = 59f,
            firstChapterUrl = "https://lekmanga.online/comics/wanna-go-grocery-shopping-together/59/",
            pageCount = 21,
            firstPageUrl = "https://tempmore.lekmanga.online/manga/arb1/data/manga_6aac22f49a44c/e95cec4d71dc8ea218e9c14c16b6aed0/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "wanna-go-grocery-shopping-together",
            homeLatestFirstChapter = 58f,
            browseFirstSlug = "wanna-go-grocery-shopping-together"
        ),
        "likemanga" to Golden(
            detailTitle = "Wanna Go Grocery Shopping Together",
            detailCover = "https://likehua.like-manga.net/wp-content/uploads/2026/09/images-9-193x278.jpg",
            detailRating = null,
            firstChapterViews = null,
            chapterCount = 59,
            firstChapterNumber = 59f,
            firstChapterUrl = "https://like-manga.net/manga/wanna-go-grocery-shopping-together/59/",
            pageCount = 29,
            firstPageUrl = "https://templikey.like-manga.net/manga/arb1/data/manga_6aac22f49a44c/b7e5786a24f975554263aa1868e456bf/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "wanna-go-grocery-shopping-together",
            homeLatestFirstChapter = 59f,
            browseFirstSlug = "wanna-go-grocery-shopping-together"
        ),
        "linkmanga" to Golden(
            detailTitle = "The Cruelty Of Salvation",
            detailCover = "https://link.link-manga.net/wp-content/uploads/2025/08/IMG_9582-193x278.jpg",
            detailRating = 4.8f,
            firstChapterViews = null,
            chapterCount = 33,
            firstChapterNumber = 33f,
            firstChapterUrl = "https://link-manga.net/manga/the-cruelty-of-salvation/33/",
            pageCount = 44,
            firstPageUrl = "https://tempdarko.link-manga.net/manga/arb1/data/manga_68a418c3ed24e/25627a10ddbd0ee58ade23541bba4cbb/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "the-cruelty-of-salvation",
            homeLatestFirstChapter = 33f,
            browseFirstSlug = "the-cruelty-of-salvation"
        ),
        "mangaleko" to Golden(
            detailTitle = "Ceres, the Time Healer",
            detailCover = "https://mangalek.mangaleknet.com/wp-content/uploads/2026/08/images-3.jpg",
            detailRating = 4f,
            firstChapterViews = null,
            chapterCount = 40,
            firstChapterNumber = 40f,
            firstChapterUrl = "https://mangaleknet.com/manga/ceres-the-time-healer/40/",
            pageCount = 41,
            firstPageUrl = "https://tempsolo.mangalik.net/manga/arb1/data/manga_6a79653386d3b/da18297f9ca011d9d07ac670d5bf816f/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "ceres-the-time-healer",
            homeLatestFirstChapter = 40f,
            browseFirstSlug = "ceres-the-time-healer"
        ),
        "mangalionz" to Golden(
            detailTitle = "Ceres, the Time Healer",
            detailCover = "https://lionz.lionzmanga.com/wp-content/uploads/2026/08/images-3.jpg",
            detailRating = 4f,
            firstChapterViews = null,
            chapterCount = 40,
            firstChapterNumber = 40f,
            firstChapterUrl = "https://lionzmanga.com/manga/ceres-the-time-healer/40/",
            pageCount = 41,
            firstPageUrl = "https://tempmanhwa.starzmanga.org/manga/arb1/data/manga_6a79653386d3b/da18297f9ca011d9d07ac670d5bf816f/image-01.jpg",
            searchFirstSlug = "naruto-kakashi-x-mina-manga",
            searchFirstTitle = "Naruto : kakashi x Mina manga",
            homeLatestFirstSlug = "ceres-the-time-healer",
            homeLatestFirstChapter = 40f,
            browseFirstSlug = "ceres-the-time-healer"
        )
    )

    // ─── fixture / guest plumbing ─────────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    private fun manifestFor(c: Case, engine: SourceEngine): PluginManifest =
        ScriptTestSupport.manifest(
            id = c.id,
            engine = engine,
            baseUrl = c.baseUrl,
            allowedHosts = c.hosts,
            timeoutMs = 30_000,
            bridgeApi = null,
            scriptSha256 = null,
            config = c.config
        )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun guestBytes(c: Case): ByteArray =
        javaClass.getResourceAsStream("/wasm/${c.id}/source.wasm")
            ?.readBytes()
            ?: error(
                "Madara guest binary missing at /wasm/${c.id}/source.wasm — " +
                    "expected-red until CI wasm-guest-build placement (see class KDoc)"
            )

    /** Exact-URL fixture map for the guest fetcher (guest URL shapes). */
    /**
     * Synthetic genre-archive HTML derived from the 2026-12-14 addenda's
     * DOM descriptions (mangaleko/lekmangaonline/likemanga/linkmanga:
     * canonical `/manga-genre/<arabic-slug>/`, title `<genre> مانجا - …`,
     * page-item-detail cards; asq3 live-verified the same shape with
     * title `أكشن Archives - …`). Mangalionz is served its HOME fixture
     * at the archive URL instead — the post-redirect body the live
     * leo theme returns — so the guest's archive-signature detection
     * must yield empty, never the unfiltered home cards.
     */
    private fun genreArchiveHtml(c: Case, genreName: String): ByteArray {
        if (c.id == "mangalionz") return fixtureBytes("mangalionz_home.html")
        val slugEnc = java.net.URLEncoder.encode(genreName.replace(" ", "-"), "UTF-8")
        val baseHost = java.net.URI(c.baseUrl).host
        val coverHost = c.hosts.firstOrNull { it != baseHost } ?: baseHost
        fun card(slug: String, title: String): String =
            """
            <div class="page-item-detail manga">
              <div class="item-thumb">
                <a href="${c.baseUrl}/manga/$slug/"><img class="img-responsive" src="https://$coverHost/wp-content/uploads/$slug-193x278.jpg"></a>
              </div>
              <div class="item-summary">
                <div class="post-title"><h3><a href="${c.baseUrl}/manga/$slug/">$title</a></h3></div>
              </div>
            </div>
            """.trimIndent()
        val html = """
            <html><head>
            <title>$genreName مانجا - ${c.id}</title>
            <link rel="canonical" href="${c.baseUrl}/manga-genre/$slugEnc/">
            </head><body>
            ${card("genre-first-series", "Genre First Series")}
            ${card("genre-second-series", "Genre Second Series")}
            </body></html>
        """.trimIndent()
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun guestBodies(c: Case): MutableMap<String, ByteArray> {
        fun genreUrl(genreName: String): String {
            val slugEnc = java.net.URLEncoder.encode(genreName.replace(" ", "-"), "UTF-8")
            return "${c.baseUrl}/manga-genre/$slugEnc/?m_orderby=latest"
        }
        return mutableMapOf(
            "${c.baseUrl}/" to fixtureBytes("${c.id}_home.html"),
            "${c.baseUrl}${c.detailPath}" to fixtureBytes("${c.id}_detail.html"),
            "${c.baseUrl}${c.detailPath}ajax/chapters/" to fixtureBytes("${c.id}_chapters.html"),
            "${c.baseUrl}/wp-admin/admin-ajax.php" to fixtureBytes("${c.id}_chapters.html"),
            c.chapterUrl to fixtureBytes("${c.id}_pages.html"),
            // Primary search shape (base): /?s=...&post_type=wp-manga&paged=1.
            "${c.baseUrl}/?s=Naruto&post_type=wp-manga&paged=1" to
                fixtureBytes("${c.id}_search.html"),
            // listPath fallback shape (post_type preserved — asq3
            // addendum: without it the archive pagination 404s).
            "${c.baseUrl}${c.listPath}?s=Naruto&post_type=wp-manga" to
                fixtureBytes("${c.id}_search.html"),
            "${c.baseUrl}${c.listPath}?m_orderby=latest" to fixtureBytes("${c.id}_home.html"),
            // Genre archives (live shape /manga-genre/<slug>/, addenda
            // 2026-12-14; mangalionz serves its home body — redirect-home).
            genreUrl("Action") to genreArchiveHtml(c, "Action"),
            genreUrl("حياة مدرسية") to genreArchiveHtml(c, "حياة مدرسية"),
            "${c.baseUrl}${c.listPath}" to fixtureBytes("${c.id}_home.html")
        )
    }

    private fun wasmScraper(c: Case): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(guestBodies(c))
        val bytes = guestBytes(c)
        val sha = sha256Hex(bytes)
        val m = manifestFor(c, SourceEngine.WASM).copy(wasmApi = 1, wasmSha256 = sha)
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha).getOrThrow()
        val scraper = WasmScraper(
            sourceId = c.id,
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    // ─── load gate ───────────────────────────────────────────────────────────

    @Test
    fun guestsPassRunnerLoadGate() {
        for (c in cases) {
            val bytes = guestBytes(c)
            assertTrue(
                "${c.id} guest exceeds WASM_MAX_BYTES (${bytes.size} > ${WasmContract.WASM_MAX_BYTES})",
                bytes.size <= WasmContract.WASM_MAX_BYTES
            )
            val m = manifestFor(c, SourceEngine.WASM)
                .copy(wasmApi = 1, wasmSha256 = sha256Hex(bytes))
            val factory = WasmRunnerFactory(
                WasmTestSupport.newDispatcher(), WasmTestSupport.FakeWasmFetcher(),
                WasmTestSupport.logger, ChicoryGuestEngineFactory()
            )
            val result = factory.create(m, bytes, sha256Hex(bytes))
            assertTrue("${c.id}: expected load-gate success, got $result", result.isSuccess)
        }
    }

    // ─── non-ASCII percent-encoding normalisation (guest side only) ──────────
    //
    // The host bridge absolutises URL attributes with
    // `URI.resolve(...).toASCIIString()`, percent-encoding non-ASCII
    // bytes (Arabic-Indic digits, curly quotes in cover file names)
    // where Jsoup `abs:src`/`abs:href` in the oracle keep them raw.
    // This is host-bridge behaviour shared by every WASM guest; the
    // guest cannot tell host-encoded %XX from source-literal %XX, so
    // it forwards them. CI run 49106857219 first divergences were
    // exactly this (mangalionz/lekmangaonline/mangaleko/linkmanga
    // covers). Decoding only maximal %XX runs whose bytes are all
    // >= 0x80 and valid UTF-8 inverts precisely the host encoding;
    // ASCII escapes (%20 etc.) and oracle strings are untouched.
    // Documented in each guest README (divergence 12).

    private fun decodeNonAsciiPercent(s: String): String {
        if (!s.contains('%')) return s
        val out = StringBuilder(s.length)
        val run = mutableListOf<Byte>()
        fun flush() {
            if (run.isEmpty()) return
            val bytes = run.toByteArray()
            val decoded = String(bytes, Charsets.UTF_8)
            val roundTrips = decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)
            if (roundTrips && decoded.any { it.code > 127 }) {
                out.append(decoded)
            } else {
                for (b in bytes) out.append("%%%02X".format(b.toInt() and 0xFF))
            }
            run.clear()
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    val v = hi * 16 + lo
                    if (v >= 0x80) {
                        run += v.toByte()
                        i += 3
                        continue
                    }
                }
            }
            flush()
            out.append(c)
            i++
        }
        flush()
        return out.toString()
    }

    private fun decodeGuestItem(item: MangaItem): MangaItem = item.copy(
        coverUrl = decodeNonAsciiPercent(item.coverUrl),
        url = decodeNonAsciiPercent(item.url)
    )

    private fun decodeGuestLatest(item: LatestChapterItem): LatestChapterItem = item.copy(
        coverUrl = decodeNonAsciiPercent(item.coverUrl),
        chapterUrl = decodeNonAsciiPercent(item.chapterUrl)
    )

    private fun decodeGuestHome(home: HomeData): HomeData = home.copy(
        featured = home.featured.map { decodeGuestItem(it) },
        latestChapters = home.latestChapters.map { decodeGuestLatest(it) },
        trending = home.trending.map { decodeGuestItem(it) }
    )

    private fun decodeGuestDetail(detail: MangaDetail): MangaDetail = detail.copy(
        coverUrl = decodeNonAsciiPercent(detail.coverUrl),
        chapters = detail.chapters.map { ch ->
            ch.copy(
                url = decodeNonAsciiPercent(ch.url),
                coverUrl = decodeNonAsciiPercent(ch.coverUrl)
            )
        }
    )

    private fun decodeGuestList(list: List<MangaItem>): List<MangaItem> =
        list.map { decodeGuestItem(it) }

    private fun decodeGuestPages(pages: List<ChapterPage>): List<ChapterPage> =
        pages.map { it.copy(url = decodeNonAsciiPercent(it.url)) }

    // ─── per-id golden assertions ────────────────────────────────────────────

    private fun assertGoldens(c: Case) = runBlocking {
        val g = goldens.getValue(c.id)
        val (wasm, _) = wasmScraper(c)

        // Home: latest rail exists in every fixture (20-40 cards); the
        // popular widget markup does not (featured/trending empty by
        // fixture premise, as in the retired parity suite).
        val home = decodeGuestHome(wasm.getHomeData().getOrThrow())
        assertTrue("${c.id} home latest must be non-empty", home.latestChapters.isNotEmpty())
        assertEquals("${c.id} home latest first slug", g.homeLatestFirstSlug, home.latestChapters.first().mangaSlug)
        assertEquals("${c.id} home latest first chapter", g.homeLatestFirstChapter, home.latestChapters.first().chapterNumber)
        assertTrue("${c.id} home featured empty (fixture premise)", home.featured.isEmpty())

        // Popular is structural (adapter reuses home featured).
        assertEquals(
            "${c.id} popular == home featured (adapter shape)",
            home.featured,
            decodeGuestList(wasm.getPopularManga().getOrThrow())
        )

        // Detail: title, sequential-priority cover, ladder chapter count
        // and first chapter.
        val detail = decodeGuestDetail(wasm.getMangaDetail(c.slug).getOrThrow())
        assertEquals("${c.id} detail title", g.detailTitle, detail.title)
        assertEquals("${c.id} detail cover", g.detailCover, detail.coverUrl)
        assertEquals("${c.id} detail rating", g.detailRating, detail.rating)
        assertEquals("${c.id} first chapter views", g.firstChapterViews, detail.chapters.first().views)
        assertEquals("${c.id} detail chapter count", g.chapterCount, detail.chapters.size)
        assertEquals("${c.id} detail first chapter number", g.firstChapterNumber, detail.chapters.first().number)
        assertEquals("${c.id} detail first chapter url", g.firstChapterUrl, detail.chapters.first().url)

        // Pages: count, first URL, chapter Referer policy on every page.
        val pages = decodeGuestPages(wasm.getChapterPages(c.chapterUrl).getOrThrow())
        assertEquals("${c.id} page count", g.pageCount, pages.size)
        assertEquals("${c.id} first page url", g.firstPageUrl, pages.first().url)
        assertTrue("${c.id} page Referers", pages.all { it.headers["Referer"] == c.chapterUrl })

        // Search: first card slug/title.
        val search = decodeGuestList(wasm.searchManga("Naruto", 1).getOrThrow())
        assertTrue("${c.id} search must be non-empty", search.isNotEmpty())
        assertEquals("${c.id} search first slug", g.searchFirstSlug, search.first().slug)
        assertEquals("${c.id} search first title", g.searchFirstTitle, search.first().title)

        // Browse (LATEST): first grid card is the home latest first card.
        val browse = decodeGuestList(
            wasm.browseManga(page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST).getOrThrow()
        )
        assertTrue("${c.id} browse must be non-empty", browse.isNotEmpty())
        assertEquals("${c.id} browse first slug", g.browseFirstSlug, browse.first().slug)

        // getMangaByGenre is structural (adapter browse-with-LATEST).
        val byGenre = decodeGuestList(wasm.getMangaByGenre("Action", 1).getOrThrow())
        val browseGenre = decodeGuestList(
            wasm.browseManga(page = 1, genre = "Action", status = null, type = null, sortBy = SortBy.LATEST).getOrThrow()
        )
        // Genre browse: forks serve real /manga-genre/ archives
        // (addenda 2026-12-14); mangalionz has NO working archive shape
        // (leo theme redirects home) — empty, never unfiltered cards.
        if (c.id == "mangalionz") {
            assertTrue("${c.id} genre browse must be empty (no archive shape)", byGenre.isEmpty())
        } else {
            assertTrue("${c.id} genre browse must be non-empty", byGenre.isNotEmpty())
        }
        assertEquals("${c.id} getMangaByGenre == browse(LATEST, genre)", browseGenre, byGenre)

        // Genres: the home/list fixtures carry no genre-scroll markup
        // (verified premise), so the guest list is empty.
        assertTrue("${c.id} genres empty (fixture premise)", wasm.getGenres().getOrThrow().isEmpty())
        Unit
    }

    @Test
    fun asq3Golden() = assertGoldens(cases.first { it.id == "asq3" })

    @Test
    fun lekmangaGolden() = assertGoldens(cases.first { it.id == "lekmanga" })

    @Test
    fun lekmangaonlineGolden() = assertGoldens(cases.first { it.id == "lekmangaonline" })

    @Test
    fun likemangaGolden() = assertGoldens(cases.first { it.id == "likemanga" })

    @Test
    fun linkmangaGolden() = assertGoldens(cases.first { it.id == "linkmanga" })

    @Test
    fun mangalekoGolden() = assertGoldens(cases.first { it.id == "mangaleko" })

    @Test
    fun mangalionzGolden() = assertGoldens(cases.first { it.id == "mangalionz" })

    /**
     * Genre-archive shape (addenda 2026-12-14): forks serve
     * `/manga-genre/<arabic-slug>/` archives (200, cards, title carries
     * the genre name); mangalionz redirects home in every probed shape
     * and the guest must return empty rather than unfiltered cards.
     * Archive bodies are synthetic-from-report templates (see
     * [genreArchiveHtml]); mangalionz is served its home fixture at the
     * archive URL (post-redirect body simulation).
     */
    @Test
    fun genreBrowseArchiveShapePerId() = runBlocking {
        for (c in cases) {
            val (wasm, _) = wasmScraper(c)
            val res = decodeGuestList(
                wasm.browseManga(
                    page = 1, genre = "حياة مدرسية", status = null, type = null,
                    sortBy = SortBy.LATEST
                ).getOrThrow()
            )
            if (c.id == "mangalionz") {
                assertTrue(
                    "mangalionz genre browse must be empty (redirect-home detected)",
                    res.isEmpty()
                )
            } else {
                assertEquals("${c.id} genre archive card count", 2, res.size)
                assertEquals(
                    "${c.id} genre archive first slug",
                    "genre-first-series", res.first().slug
                )
            }
        }
        Unit
    }
}
