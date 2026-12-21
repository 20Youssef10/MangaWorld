package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 bespoke port — olympus Rust/WASM guest golden suite.
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Its DTOs were CI-proven equal to the
 * guest's on these fixtures, so parity became fixture-pinned
 * goldens (featured/latest first entries, detail chapter merge,
 * page Referer, browse/search first slugs) — never selector
 * re-implementations in test code.
 *
 * WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and
 * the Rust guest binary in test resources
 * (`/wasm/olympus/source.wasm`; canonical source at
 * `dashboard/plugins/_incoming/olympus/src/` — see its README.md.
 * This test loads the `.wasm` only, never any `.rs`).
 *
 * Live captures dated 2026-12-11 (`*_live.html`): the site answered
 * via its olympustaff.com -> fareeqx.com redirect, hence the fareeqx
 * hosts in the test manifest (see the guest README's host audit).
 * Detail pagination is covered for real: page 1 + the captured
 * `?page=2` merge, then the fake fetchers answer empty/404 and the
 * guest stops.
 *
 * Known structural divergence asserted as such below (host-side,
 * not a guest bug): `getPopularManga` on the WASM adapter is the
 * home entry's featured list (freeze §1.5/ScriptScraper shape),
 * asserted structurally guest-side.
 */
class OlympusWasmTest {

    private val base = "https://olympustaff.com"
    private val detailSlug = "martial-peak"
    private val chapterUrl = "https://fareeqx.com/series/martial-peak/3862"

    // ─── fixture / oracle plumbing ───────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    private fun bodies(genresFixture: String = "olympus_series_live.html"): MutableMap<String, ByteArray> =
        mutableMapOf(
            base to fixtureBytes("olympus_home_live.html"),
            "$base/" to fixtureBytes("olympus_home_live.html"),
            "$base/series/$detailSlug" to fixtureBytes("olympus_detail_live.html"),
            "$base/series/$detailSlug?page=2" to fixtureBytes("olympus_detail_p2_live.html"),
            chapterUrl to fixtureBytes("olympus_chapter_live.html"),
            "$base/series/martial-peak/3862" to fixtureBytes("olympus_chapter_live.html"),
            "$base/search?keyword=martial&page=1" to fixtureBytes("olympus_search_live.html"),
            "$base/series?page=1" to fixtureBytes("olympus_series_live.html"),
            "$base/series?genre=%D8%A3%D9%83%D8%B4%D9%86&page=1" to
                fixtureBytes("olympus_genre_live.html"),
            "$base/series?page=1&genre=%D8%A3%D9%83%D8%B4%D9%86" to
                fixtureBytes("olympus_genre_live.html"),
            "$base/series?page=1&state=%D9%85%D8%B3%D8%AA%D9%85%D8%B1%D8%A9" to
                fixtureBytes("olympus_series_live.html"),
            "$base/series" to fixtureBytes(genresFixture)
        )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("olympus"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "تيم اكس", "en" to "Olympus"),
        logo = "olympus/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        // Descriptor verbatim (olympustaff.com) + the audited live hosts:
        // the site 301s to fareeqx.com and serves covers/pages/covers from
        // cdn.fareeqx.com (2026-12-11 capture). Without them the shared
        // validator confines every cover/page/chapter URL out. i.ibb.co
        // also serves one genuine .reading-content page image on the live
        // chapter fixture (the builtin cascade returns it); the host must
        // be declared or the validator rejects the whole pages result.
        allowedHosts = setOf("olympustaff.com", "fareeqx.com", "cdn.fareeqx.com", "i.ibb.co"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/olympus/source.wasm")
            ?.readBytes()
            ?: error("olympus guest wasm missing from test resources")

    private fun wasmScraper(
        bodies: MutableMap<String, ByteArray>
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies)
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "olympus",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    // ─── load gate ───────────────────────────────────────────────────────────

    @Test
    fun guestPassesRunnerLoadGate() {
        val bytes = guestBytes()
        assertTrue(
            "guest exceeds WASM_MAX_BYTES (${bytes.size} > ${WasmContract.WASM_MAX_BYTES})",
            bytes.size <= WasmContract.WASM_MAX_BYTES
        )
        val fetcher = WasmTestSupport.FakeWasmFetcher()
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val m = manifest(sha256Hex(bytes))
        val result = factory.create(m, bytes, sha256Hex(bytes))
        assertTrue("expected load-gate success, got $result", result.isSuccess)
    }

    // ─── entry-by-entry guest golden assertions ─────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals("martial-peak", actual.featured.first().slug)
        assertEquals("Martial Peak", actual.featured.first().title)
        assertTrue("home latest must be non-empty", actual.latestChapters.isNotEmpty())
        assertEquals("space-cheon-ma-3077", actual.latestChapters.first().mangaSlug)
        assertEquals(12f, actual.latestChapters.first().chapterNumber)
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured (the
        // ScriptScraper/freeze shape) — asserted guest-side.
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(
            wasm.getHomeData().getOrThrow().featured,
            wasm.getPopularManga().getOrThrow()
        )
    }

    @Test
    fun detailParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals(3858, actual.totalChapters)
        assertTrue(
            "detail must merge page 1 + captured page 2 (>40 chapters), got ${actual.chapters.size}",
            actual.chapters.size > 40
        )
        assertEquals(3862f, actual.chapters.first().number)
    }

    @Test
    fun detailSkipsLockedHashChapter() = runBlocking {
        // Live fareeqx.com capture 2026-12-19
        // (olympus_detail_locked_live.html): chapter 36 is coin-locked —
        // its .chapter-link is href="#" + buy-modal trigger, absolutised
        // by the host to "<series-url>#". The guest must skip it rather
        // than emit the series page as a chapter.
        val slug = "the-return-of-the-scorned-genius"
        val bodiesMap = mutableMapOf(
            "$base/series/$slug" to fixtureBytes("olympus_detail_locked_live.html")
        )
        val (wasm, _) = wasmScraper(bodiesMap)
        val actual = wasm.getMangaDetail(slug).getOrThrow()

        assertEquals(listOf(35f, 34f), actual.chapters.map { it.number })
        assertTrue(actual.chapters.none { it.url.endsWith("#") })
    }

    @Test
    fun pagesParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertTrue("chapter pages must be non-empty", actual.isNotEmpty())
        // The list includes one genuine i.ibb.co page image alongside
        // the cdn.fareeqx.com pages, so no single-host assumption.
        assertTrue(actual.any { it.url.contains("i.ibb.co") })
        assertEquals(chapterUrl, actual.first().headers["Referer"])
    }

    @Test
    fun searchParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("martial", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertTrue(actual.any { it.slug == "martial-peak" })
    }

    @Test
    fun searchTxGridParity() = runBlocking {
        // Live fareeqx.com capture 2026-12-19
        // (olympus_search_tx_live.html): /search now renders .tx-grid
        // cards (a.tx-card anchors) instead of the .listupd/.box markup
        // the Dec-11 search fixture carries, so parse_grid needs its
        // tx-card branch or search silently returns [].
        val bodiesMap = mutableMapOf(
            "$base/search?keyword=one&page=1" to fixtureBytes("olympus_search_tx_live.html")
        )
        val (wasm, _) = wasmScraper(bodiesMap)
        val actual = wasm.searchManga("one", 1).getOrThrow()

        assertEquals(
            listOf(
                "one-hundred-thousand-years-of-tribulation-by-heavenly-thunder",
                "one-hundred-million-inspirations",
                "one-skeleton-per-second-i-unleashed-an-undead-calamity-during-the-college-entrance-exam"
            ),
            actual.map { it.slug }
        )
        assertEquals(
            "One Hundred Thousand Years of Tribulation by Heavenly Thunder",
            actual.first().title
        )
        // Poster src loses its thumbnail_ prefix, branch-A style.
        assertEquals(
            "https://cdn.fareeqx.com/images/manga/12697811831143998906.jpg",
            actual.first().coverUrl
        )
    }

    @Test
    fun homeTxCardFallback() = runBlocking {
        // Home-markup hardening: the live /search tx-card capture served
        // as the home page body. The direct BOX/popular selectors yield
        // nothing on tx markup, so entry_home falls back to parse_grid
        // (Branch C) for featured/trending. Unreachable on the live home
        // fixture (homeParity above pins the primary selectors).
        val bodiesMap = mutableMapOf(
            base to fixtureBytes("olympus_search_tx_live.html"),
            "$base/" to fixtureBytes("olympus_search_tx_live.html")
        )
        val (wasm, _) = wasmScraper(bodiesMap)
        val actual = wasm.getHomeData().getOrThrow()

        val expectedSlugs = listOf(
            "one-hundred-thousand-years-of-tribulation-by-heavenly-thunder",
            "one-hundred-million-inspirations",
            "one-skeleton-per-second-i-unleashed-an-undead-calamity-during-the-college-entrance-exam"
        )
        assertEquals(expectedSlugs, actual.featured.map { it.slug })
        assertEquals(expectedSlugs, actual.trending.map { it.slug })
        assertEquals(
            "One Hundred Thousand Years of Tribulation by Heavenly Thunder",
            actual.featured.first().title
        )
        // Poster src loses its thumbnail_ prefix, branch-C style.
        assertEquals(
            "https://cdn.fareeqx.com/images/manga/12697811831143998906.jpg",
            actual.featured.first().coverUrl
        )
        // tx-cards carry no chapter href: latest stays empty
        // (it is box-derived only; the fallback fills featured/trending).
        assertTrue(
            "expected empty latest on tx home, got ${actual.latestChapters.size}",
            actual.latestChapters.isEmpty()
        )
    }

    @Test
    fun browseParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue("browse results must be non-empty", actual.isNotEmpty())
        assertEquals("fast-break", actual.first().slug)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        // The guest browse route carries the genre the same way (form
        // encoding byte-identical to java.net.URLEncoder's).
        assertTrue(
            "wasm guest never fetched the genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/series?page=1&genre=%D8%A3%D9%83%D8%B4%D9%86" }
        )
        assertTrue(actual.isNotEmpty())
        assertEquals("villain-is-here", actual.first().slug)
        assertEquals(actual, wasm.getMangaByGenre("أكشن", 1).getOrThrow())
    }

    @Test
    fun browseStatusTypeSortParity() = runBlocking {
        // Exercises the browse axes the WASM ctx carries: status state=
        // param (Arabic, form-encoded), type filter, OLDEST sort. The
        // series fixture stands in for every axis spelling.
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = MangaStatus.ONGOING,
            type = MangaType.MANGA, sortBy = SortBy.OLDEST
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        // OLDEST sorts by title.lowercase() (deleted oracle applyBrowseSort,
        // mirrored guest-side); every card's type text maps UNKNOWN so the
        // MANGA filter keeps all — alphabetically first title wins.
        assertEquals("eternal-club", actual.first().slug)
    }

    @Test
    fun genresParityLiveEmpty() = runBlocking {
        // The 2026-12-11 live /series capture carries no a.subtitle
        // genre links, so the guest returns empty on this fixture;
        // see the synthetic case below for the non-empty path.
        val (wasm, _) = wasmScraper(bodies())
        assertTrue(wasm.getGenres().getOrThrow().isEmpty())
    }

    // ─── Issue 3: fetch-failure degradation (requires rebuilt guest binary) ──

    private class ThrowingWasmFetcher : WasmFetcher {
        override suspend fun fetch(
            method: String,
            url: String,
            body: ByteArray?,
            headers: Map<String, String>,
            maxBytes: Long,
            timeoutMs: Int,
            allowedHosts: Set<String>
        ): WasmFetcher.Response =
            throw com.exapps.mangaworld.core.source.guesthost.ScriptHttpException("fetch failed (simulated)")
    }

    @Test
    fun listEntriesDegradeToEmptyOnFetchFailure() = runBlocking {
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), ThrowingWasmFetcher(), WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val wasm = WasmScraper(
            sourceId = "olympus",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        val home = wasm.getHomeData().getOrThrow()
        assertTrue(home.featured.isEmpty() && home.latestChapters.isEmpty() && home.trending.isEmpty())
        assertTrue(wasm.searchManga("x", 1).getOrThrow().isEmpty())
        assertTrue(
            wasm.browseManga(page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST)
                .getOrThrow().isEmpty()
        )
        assertTrue(wasm.getGenres().getOrThrow().isEmpty())
        // Detail/pages primary fetches still surface (no blanket swallow).
        assertTrue(wasm.getMangaDetail(detailSlug).isFailure)
    }

    @Test
    fun genresParitySynthetic() = runBlocking {
        // The pre-existing captured-style genre sample exercises the
        // non-empty path.
        val (wasm, _) = wasmScraper(bodies("olympus_genre_sample.html"))
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
    }
}
