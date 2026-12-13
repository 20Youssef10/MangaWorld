package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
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
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import java.security.MessageDigest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 — generic Madara Rust/WASM guest vs the DescriptorScraper
 * (MadaraBaseScraper) oracle, entry-by-entry DTO parity over the REAL
 * captured fixtures for all seven Madara ids (asq3, lekmanga,
 * lekmangaonline, likemanga, linkmanga, mangaleko, mangalionz).
 *
 * EXPECTED-RED until the orchestrator places the CI-built guest
 * binaries at `app/src/test/resources/wasm/<id>/source.wasm`
 * (workflow `wasm-guest-build`, GUEST_IDS includes these ids; sources
 * at `dashboard/plugins/_incoming/<id>/src/`). Until placement,
 * [guestBytes] fails with an explicit missing-binary error. This test
 * loads `.wasm` only — never any `.rs`, never a selector re-implementation.
 *
 * Oracle rule (project AGENTS.md): both engines run their REAL
 * production paths against the SAME fixture bytes:
 * - Kotlin oracle: [DescriptorScraper] over a stub OkHttp interceptor
 *   keyed by path (the DescriptorAxesTest pattern), with each id's LIVE
 *   manifest config (see cases; lekmanga's fixture predates its
 *   mangaleknet.com repoint, so its case base is the fixture host
 *   mangalik.net with the live v2 host list).
 * - WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and
 *   the per-id guest binary, fetches served by
 *   [WasmTestSupport.FakeWasmFetcher] keyed by the exact guest URLs.
 *
 * Two structural normalisations are applied (both documented in the
 * guest README): ctx carries no sourceId, so guest-minted ids are bare
 * slugs where the Kotlin DTOs bear `<sourceId>_<slug>` — [normalise]
 * strips exactly that prefix from the oracle's `MangaItem.id`,
 * `LatestChapterItem.mangaId` and `MangaDetail.id`; and the host bridge
 * percent-encodes non-ASCII URL bytes (guest covers/pages) where Jsoup
 * keeps them raw — guest URL fields are percent-decoded for non-ASCII
 * sequences only before comparison (CI run 49106857219). Every other
 * field (cover bytes, title, chapters incl. dates, pages incl. Referer
 * headers, search cards, genres) is compared strictly. Adapter-structural
 * entries are asserted structurally per the areascans precedent:
 * guest `getPopularManga` == oracle home `featured`; guest
 * `getMangaByGenre` == oracle `browseManga(LATEST, genre)`.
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

    // ─── fixture / oracle plumbing ───────────────────────────────────────────

    private fun fixtureText(name: String): String =
        javaClass.getResource("/scrapers/$name")!!.readText()

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    /** No solver cookies on the JVM (DescriptorScraperTest pattern). */
    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private fun oracleManifest(c: Case, engine: SourceEngine): PluginManifest =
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

    /** Stub OkHttp serving fixture bytes by path (+ query `s` at root). */
    private fun stubClient(c: Case): OkHttpClient {
        val home = fixtureText("${c.id}_home.html")
        val detail = fixtureText("${c.id}_detail.html")
        val chapters = fixtureText("${c.id}_chapters.html")
        val pages = fixtureText("${c.id}_pages.html")
        val search = fixtureText("${c.id}_search.html")
        val chapterPath = c.chapterUrl.removePrefix(c.baseUrl)
        return OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val (code, body) = when {
                    req.method == "POST" -> 200 to chapters
                    path == c.chapterUrl.removePrefix(c.baseUrl) ||
                        path == chapterPath -> 200 to pages
                    path == c.detailPath -> 200 to detail
                    path == "/" && req.url.queryParameter("s") != null -> 200 to search
                    path == "/" -> 200 to home
                    path == c.listPath || path.startsWith(c.listPath) -> 200 to home
                    else -> 404 to ""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("stub")
                    .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
    }

    private fun oracleScraper(c: Case): DescriptorScraper =
        DescriptorScraper(oracleManifest(c, SourceEngine.MADARA), stubClient(c), settings)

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
    private fun guestBodies(c: Case): MutableMap<String, ByteArray> {
        val genre = java.net.URLEncoder.encode("Action", "UTF-8")
        return mutableMapOf(
            "${c.baseUrl}/" to fixtureBytes("${c.id}_home.html"),
            "${c.baseUrl}${c.detailPath}" to fixtureBytes("${c.id}_detail.html"),
            "${c.baseUrl}${c.detailPath}ajax/chapters/" to fixtureBytes("${c.id}_chapters.html"),
            "${c.baseUrl}/wp-admin/admin-ajax.php" to fixtureBytes("${c.id}_chapters.html"),
            c.chapterUrl to fixtureBytes("${c.id}_pages.html"),
            // Primary search shape (base): /?s=...&post_type=wp-manga&paged=1.
            "${c.baseUrl}/?s=Naruto&post_type=wp-manga&paged=1" to
                fixtureBytes("${c.id}_search.html"),
            // listPath fallback shape + browse + genres all serve home-shaped HTML.
            "${c.baseUrl}${c.listPath}?s=Naruto" to fixtureBytes("${c.id}_search.html"),
            "${c.baseUrl}${c.listPath}?m_orderby=latest" to fixtureBytes("${c.id}_home.html"),
            "${c.baseUrl}${c.listPath}?m_orderby=latest&genre=$genre" to
                fixtureBytes("${c.id}_home.html"),
            "${c.baseUrl}${c.listPath}" to fixtureBytes("${c.id}_home.html")
        )
    }

    private fun wasmScraper(c: Case): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(guestBodies(c))
        val bytes = guestBytes(c)
        val sha = sha256Hex(bytes)
        val m = oracleManifest(c, SourceEngine.WASM).copy(wasmApi = 1, wasmSha256 = sha)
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
            val m = oracleManifest(c, SourceEngine.WASM)
                .copy(wasmApi = 1, wasmSha256 = sha256Hex(bytes))
            val factory = WasmRunnerFactory(
                WasmTestSupport.newDispatcher(), WasmTestSupport.FakeWasmFetcher(),
                WasmTestSupport.logger, ChicoryGuestEngineFactory()
            )
            val result = factory.create(m, bytes, sha256Hex(bytes))
            assertTrue("${c.id}: expected load-gate success, got $result", result.isSuccess)
        }
    }

    // ─── id-prefix normalisation (structural, see KDoc) ──────────────────────

    private fun stripPrefix(id: String, sourceId: String): String =
        id.removePrefix("${sourceId}_")

    private fun normItem(item: MangaItem, sourceId: String): MangaItem =
        item.copy(id = stripPrefix(item.id, sourceId))

    private fun normLatest(item: LatestChapterItem, sourceId: String): LatestChapterItem =
        item.copy(mangaId = stripPrefix(item.mangaId, sourceId))

    private fun normHome(home: HomeData, sourceId: String): HomeData = home.copy(
        featured = home.featured.map { normItem(it, sourceId) },
        latestChapters = home.latestChapters.map { normLatest(it, sourceId) },
        trending = home.trending.map { normItem(it, sourceId) }
    )

    private fun normDetail(detail: MangaDetail, sourceId: String): MangaDetail =
        detail.copy(id = stripPrefix(detail.id, sourceId))

    private fun normList(list: List<MangaItem>, sourceId: String): List<MangaItem> =
        list.map { normItem(it, sourceId) }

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

    // ─── per-id parity ───────────────────────────────────────────────────────

    private fun assertFullParity(c: Case) = runBlocking {
        val oracle = oracleScraper(c)
        val (wasm, _) = wasmScraper(c)

        // Home (featured/latest/trending incl. covers + chapter urls).
        val expectedHome = oracle.getHomeData().getOrThrow()
        val actualHome = decodeGuestHome(wasm.getHomeData().getOrThrow())
        // Sanity premise: the home fixtures carry NO `.popular-item-wrap`
        // rail elements (the string occurs only inside CSS), so the
        // base's parseMadaraPopularManga legitimately yields an empty
        // featured/trending on BOTH engines — a featured non-empty
        // assertion would be false for the oracle too (CI run
        // 49105267134 failed exactly there, guest-side only). The
        // latest-chapters rail DOES exist in every home fixture
        // (20-40 page-item-detail cards), so latest non-empty on both
        // sides is the correct proof the home fetch+parse actually ran;
        // featured parity itself stays gated by the equality below.
        assertTrue(
            "${c.id} oracle home latest must be non-empty (fixture premise)",
            expectedHome.latestChapters.isNotEmpty()
        )
        assertTrue(
            "${c.id} guest home latest must be non-empty (fetch+parse ran)",
            actualHome.latestChapters.isNotEmpty()
        )
        assertEquals("${c.id} home", normHome(expectedHome, c.id), actualHome)

        // Popular is structural (adapter reuses home featured).
        assertEquals(
            "${c.id} popular == oracle home featured",
            normList(expectedHome.featured, c.id),
            decodeGuestList(wasm.getPopularManga().getOrThrow())
        )

        // Detail (cover/title/dates/chapters incl. ladder outcome).
        val expectedDetail = oracle.getMangaDetail(c.slug).getOrThrow()
        val actualDetail = decodeGuestDetail(wasm.getMangaDetail(c.slug).getOrThrow())
        assertEquals(
            "${c.id} detail cover (sequential priority, never the header logo)",
            expectedDetail.coverUrl, actualDetail.coverUrl
        )
        assertEquals("${c.id} detail title", expectedDetail.title, actualDetail.title)
        assertEquals(
            "${c.id} detail",
            normDetail(expectedDetail, c.id), actualDetail
        )

        // Pages (urls + Referer policy headers).
        val expectedPages: List<ChapterPage> =
            oracle.getChapterPages(c.chapterUrl).getOrThrow()
        val actualPages = decodeGuestPages(wasm.getChapterPages(c.chapterUrl).getOrThrow())
        assertTrue("${c.id} pages must be non-empty", actualPages.isNotEmpty())
        assertEquals("${c.id} pages", expectedPages, actualPages)

        // Search (primary shape serves the search fixture on both sides).
        val expectedSearch = oracle.searchManga("Naruto", 1).getOrThrow()
        val actualSearch = decodeGuestList(wasm.searchManga("Naruto", 1).getOrThrow())
        assertTrue("${c.id} search must be non-empty", actualSearch.isNotEmpty())
        assertEquals("${c.id} search", normList(expectedSearch, c.id), actualSearch)

        // Browse (LATEST shape; status/type unused by the base).
        val expectedBrowse = oracle.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        val actualBrowse = decodeGuestList(
            wasm.browseManga(
                page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
            ).getOrThrow()
        )
        assertEquals("${c.id} browse", normList(expectedBrowse, c.id), actualBrowse)

        // getMangaByGenre is structural (adapter browse-with-LATEST).
        val expectedGenreBrowse = oracle.browseManga(
            page = 1, genre = "Action", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        assertEquals(
            "${c.id} getMangaByGenre == oracle browse(LATEST, genre)",
            normList(expectedGenreBrowse, c.id),
            decodeGuestList(wasm.getMangaByGenre("Action", 1).getOrThrow())
        )

        // Genres (theme nav lists on the listPath page).
        assertEquals(
            "${c.id} genres",
            oracle.getGenres().getOrThrow(),
            wasm.getGenres().getOrThrow()
        )
        Unit
    }

    @Test
    fun asq3Parity() = assertFullParity(cases.first { it.id == "asq3" })

    @Test
    fun lekmangaParity() = assertFullParity(cases.first { it.id == "lekmanga" })

    @Test
    fun lekmangaonlineParity() = assertFullParity(cases.first { it.id == "lekmangaonline" })

    @Test
    fun likemangaParity() = assertFullParity(cases.first { it.id == "likemanga" })

    @Test
    fun linkmangaParity() = assertFullParity(cases.first { it.id == "linkmanga" })

    @Test
    fun mangalekoParity() = assertFullParity(cases.first { it.id == "mangaleko" })

    @Test
    fun mangalionzParity() = assertFullParity(cases.first { it.id == "mangalionz" })
}
