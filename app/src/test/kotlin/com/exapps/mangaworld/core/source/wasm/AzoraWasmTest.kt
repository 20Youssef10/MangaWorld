package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.ChapterLockedException
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.SortBy
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 — azora Rust/WASM guest golden suite.
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Its DTOs were CI-proven equal to the
 * guest's on these fixtures, so parity became fixture-pinned
 * goldens (featured/latest sizes and titles, detail fields, page
 * counts and Referer, search first slug/rating, browse first slug,
 * exact genres) — never selector re-implementations in test code.
 *
 * guest: `WasmScraper` over the Rust guest binary in test resources
 * (`/wasm/azora/source.wasm`, built in CI from
 * `dashboard/plugins/_incoming/azora/src/` — this test loads only the
 * `.wasm` resource, never any `.rs`), executed by the real
 * [WasmRunnerFactory] + Chicory test engine + bridge, with
 * [WasmTestSupport.FakeWasmFetcher] serving bodies per URL.
 *
 * Fixtures (dated live captures, 2026-12-11, `scrapers/`): the live
 * site migrated from Astro to Next.js and its home/detail pages now
 * contain zero `<astro-island>` tags. Home is API-first since the v4
 * guest (`homeApiParity` drives the real guest against live
 * `/api/query` captures, 2026-12-19); a live HTML page alone (no API
 * bodies) still yields an empty home (`homeLiveHtmlOnlyStaysEmpty`).
 * The island paths are pinned against synthetic wire-format fixtures
 * (`azora_home_island_synthetic`, `azora_detail_island_synthetic`,
 * old 2024 dates so `isNew` is deterministically false — the guest
 * has no clock and never emits it).
 *
 * Known frozen-validator divergence (asserted structurally):
 * `getPopularManga` has no WASM entry — `WasmScraper` projects
 * home.featured — pinned by `popularProjection`.
 */
class AzoraWasmTest {

    private val base = "https://azorafly.com"
    private val apiBase = "https://api.azorafly.com"
    private val liveSlug = "reincarnation-of-the-suicidal-battle-god"

    // ─── fixture / oracle plumbing ──────────────────────────────────────────

    private fun fixture(name: String): ByteArray =
        javaClass.getResource("/scrapers/$name")?.readBytes()
            ?: error("fixture missing from test resources: $name")

    // ─── wasm plumbing ──────────────────────────────────────────────────────

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("azora"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "ازورا مانجا", "en" to "Azora Manga"),
        logo = "azora/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("azorafly.com", "api.azorafly.com", "storage.azorafly.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/azora/source.wasm")
            ?.readBytes()
            ?: error("azora guest wasm missing from test resources (built in CI)")

    private fun wasmScraper(
        bodies: Map<String, ByteArray>
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies.toMutableMap())
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "azora",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    // ─── load gate ──────────────────────────────────────────────────────────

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

    // ─── home ───────────────────────────────────────────────────────────────

    @Test
    fun homeIslandParity() = runBlocking {
        val bodies = mapOf(base to fixture("azora_home_island_synthetic.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(1, actual.featured.size)
        assertEquals("Solo Fixture", actual.featured.first().title)
        assertEquals(2, actual.latestChapters.size)
        assertEquals("solo-fixture", actual.latestChapters.first().mangaSlug)
        assertEquals(12f, actual.latestChapters.first().chapterNumber)
        assertEquals(1, actual.trending.size)
    }

    @Test
    fun homeApiParity() = runBlocking {
        // Live /api/query captures (2026-12-19, trimmed to 5 posts):
        // featured+trending <- orderBy=totalViews desc, latest <-
        // orderBy=latest (newest-chapter-first). The guest must fetch
        // exactly those URLs and parse the real posts shape.
        val viewsUrl =
            "$apiBase/api/query?orderBy=totalViews&orderDirection=desc&perPage=30&page=1"
        val latestUrl =
            "$apiBase/api/query?orderBy=latest&orderDirection=desc&perPage=30&page=1"
        val bodies = mapOf(
            viewsUrl to fixture("azora_home_views_api_live_2026-12-19.json"),
            latestUrl to fixture("azora_home_latest_api_live_2026-12-19.json")
        )
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue(
            "guest never fetched the totalViews query: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == viewsUrl }
        )
        assertTrue(
            "guest never fetched the latest query: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == latestUrl }
        )
        assertEquals(5, actual.featured.size)
        assertEquals("nano-machine-s", actual.featured.first().slug)
        assertEquals("Nano machine", actual.featured.first().title)
        assertEquals(9.58f, actual.featured.first().rating)
        assertEquals(actual.featured, actual.trending)
        assertEquals(5, actual.latestChapters.size)
        assertEquals("a-fortune-telling-princess", actual.latestChapters.first().mangaSlug)
        assertEquals(184f, actual.latestChapters.first().chapterNumber)
        assertTrue(
            actual.latestChapters.first().coverUrl.startsWith("https://storage.azorafly.com/"),
            actual.latestChapters.first().coverUrl
        )
    }

    @Test
    fun homeLiveHtmlOnlyStaysEmpty() = runBlocking {
        // Live capture (2026-12-11): zero astro-islands on the migrated
        // site; with no API bodies stubbed the API-first home also
        // comes back empty (per-shelf island fallback finds nothing).
        val bodies = mapOf(base to fixture("azora_home_live_2026-12-11.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue(actual.featured.isEmpty())
        assertTrue(actual.latestChapters.isEmpty())
        assertTrue(actual.trending.isEmpty())
    }

    @Test
    fun popularProjection() = runBlocking {
        // Frozen-ABI shape: WasmScraper.getPopularManga projects
        // home.featured (there is no popular entry).
        val bodies = mapOf(base to fixture("azora_home_island_synthetic.html"))
        val (wasm, _) = wasmScraper(bodies)
        val home = wasm.getHomeData().getOrThrow()
        assertTrue(home.featured.isNotEmpty())
        assertEquals(home.featured, wasm.getPopularManga().getOrThrow())
    }

    // ─── detail ─────────────────────────────────────────────────────────────

    @Test
    fun detailIslandParity() = runBlocking {
        val bodies = mapOf(
            "$base/series/solo-fixture/" to
                fixture("azora_detail_island_synthetic.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail("solo-fixture").getOrThrow()

        assertEquals("Solo Fixture", actual.title)
        assertEquals("Some fixture description.", actual.description)
        assertTrue(actual.genres.contains("أكشن"))
        assertEquals(3, actual.chapters.size)
        assertEquals(3f, actual.chapters.first().number)
        assertEquals(3, actual.totalChapters)
        assertEquals(1, actual.relatedManga.size)
    }

    @Test
    fun detailStaticParity() = runBlocking {
        val bodies = mapOf(
            "$base/series/$liveSlug/" to fixture("azora_detail_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail(liveSlug).getOrThrow()

        assertEquals("Reincarnation of the Suicidal Battle God", actual.title)
        assertEquals(105, actual.totalChapters)
        assertTrue(
            "expected the RSC chapter list (>=100), got ${actual.chapters.size}",
            actual.chapters.size >= 100
        )
        assertEquals(102f, actual.chapters.first().number)
        // Island rows carry isLocked:!1 (free) throughout this fixture —
        // no chapter may surface as paid (true-path is pinned at the
        // mapping seam in WasmScraperTest; the guest emits isPaid only
        // from the evidenced island field).
        assertTrue(
            "fixture chapters are all free (isLocked:!1)",
            actual.chapters.none { it.isPaid }
        )
    }

    // ─── pages ──────────────────────────────────────────────────────────────

    @Test
    fun pagesParity() = runBlocking {
        val chapterUrl = "$base/series/$liveSlug/chapter-102"
        val bodies = mapOf(chapterUrl to fixture("azora_chapter_live_2026-12-11.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        // Primary filter keeps only the two year-pathed storage images
        // on this capture (the /upload/series pages and the logo fail
        // the WP-manga/year/data-src test).
        assertEquals(2, actual.size)
        assertEquals(chapterUrl, actual.first().headers["Referer"])
    }

    @Test
    fun lockedChapterFailsTypedInsteadOfSellingCoverAsPage() = runBlocking {
        // Live locked shape (browser-analysis azora): lock text
        // ("فصل مقفل … تكلفة الفتح") + cover/placeholder imgs only, no
        // WP-manga page imgs. The guest emits the {"locked":true}
        // sentinel; the host mapping translates it to the typed
        // ChapterLockedException (reader locked UI) — never the storage
        // fallback selling the cover as a one-page chapter.
        // REQUIRES rebuilt guest (azora lock-sentinel build).
        val lockedUrl = "$base/series/$liveSlug/chapter-76"
        val html = """
            <html><head><title>Azora Chapter 76</title></head><body>
            <div>فصل مقفل — تكلفة الفتح: 50 عملات — سجل الدخول لفتح هذا الفصل</div>
            <img src="https://storage.azorafly.com/upload/series/featured/cover.jpg">
            </body></html>
        """.trimIndent()
        val (wasm, _) = wasmScraper(
            mapOf<String, ByteArray>(lockedUrl to html.toByteArray(Charsets.UTF_8))
        )

        val result = wasm.getChapterPages(lockedUrl)

        assertTrue("locked chapter must fail, got $result", result.isFailure)
        assertTrue(
            "locked sentinel must surface typed ChapterLockedException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is ChapterLockedException
        )
    }

    // ─── search ─────────────────────────────────────────────────────────────

    @Test
    fun searchParity() = runBlocking {
        val url = "$apiBase/api/query?searchTerm=one&perPage=30&page=1"
        val bodies = mapOf(url to fixture("azora_search_api_live_2026-12-11.json"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.searchManga("one", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals("everyone's-job-transfer:-shadow-lord-i'm-invincible-you-can-do-whatever-you-want",
            actual.first().slug)
        assertEquals(9.75f, actual.first().rating)
    }

    // ─── browse / genres ────────────────────────────────────────────────────

    @Test
    fun browseParity() = runBlocking {
        val bodies = mapOf(
            "$base/series/?page=1" to fixture("azora_series_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals("the-seventh-prince-wants-to-bail", actual.first().slug)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        // The WASM browse entry builds ?page=...&genres=... (WasmScraper
        // routes getMangaByGenre through browse); the guest must fetch
        // exactly that URL (asserted below via the fetcher log).
        val enc = java.net.URLEncoder.encode("أكشن", "UTF-8")
        val series = fixture("azora_series_live_2026-12-11.html")
        val bodies = mapOf(
            "$base/series/?genres=%2B$enc&page=1" to series,
            "$base/series/?page=1&genres=%2B$enc" to series
        )
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(
            "wasm guest never fetched the genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/series/?page=1&genres=%2B$enc" }
        )
        assertTrue(actual.isNotEmpty())
        assertEquals("the-seventh-prince-wants-to-bail", actual.first().slug)
    }

    @Test
    fun genresParity() = runBlocking {
        // The pre-existing selector fixture (live series pages no longer
        // render plain genre anchors; pinned here on the audited shape).
        val bodies = mapOf("$base/series" to fixture("azora_genre_sample.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
    }
}
