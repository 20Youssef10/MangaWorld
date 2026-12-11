package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.AzoraScraper
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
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
 * Wave 3 — azora Kotlin builtin → Rust/WASM guest parity gate.
 *
 * Oracle rule (project AGENTS.md): NEVER re-implement selectors in a test.
 * Both sides therefore run their REAL production paths against identical
 * fixture bytes:
 *
 * - oracle: the builtin `AzoraScraper` over an OkHttp interceptor stub
 *   (the DescriptorScraperTest pattern), no sockets;
 * - guest: `WasmScraper` over the Rust guest binary in test resources
 *   (`/wasm/azora/source.wasm`, built in CI from
 *   `dashboard/plugins/_incoming/azora/src/` — this test loads only the
 *   `.wasm` resource, never any `.rs`), executed by the real
 *   [WasmRunnerFactory] + Chicory test engine + bridge, with
 *   [WasmTestSupport.FakeWasmFetcher] serving the same bodies per URL.
 *
 * Every entry asserts DTO equality (data-class equality on the mapped
 * domain models), plus spot checks so a vacuous both-empty pass cannot
 * hide a dead guest — except `homeLiveParity`, where both-empty IS the
 * faithful expectation (see below).
 *
 * Fixtures (dated live captures, 2026-12-11, `scrapers/`): the live site
 * migrated from Astro to Next.js and its home/detail pages now contain
 * zero `<astro-island>` tags, so the builtin's island home returns empty
 * there and the guest must match. The island paths are therefore pinned
 * against synthetic wire-format fixtures (`azora_home_island_synthetic`,
 * `azora_detail_island_synthetic`, old 2024 dates so the builtin's 24h
 * `isNew` is deterministically false — the guest has no clock and never
 * emits it).
 *
 * Known frozen-validator divergences (asserted structurally, not via DTO
 * equality): `getPopularManga` has no WASM entry — `WasmScraper` projects
 * home.featured — so `popularProjection` pins that shape instead of
 * equality with the builtin's API-backed popular. Chapter `isPaid`
 * cannot be expressed by the frozen result schema; the fixtures here are
 * all unlocked, so strict equality holds.
 */
class AzoraWasmTest {

    private val base = "https://azorafly.com"
    private val apiBase = "https://api.azorafly.com"
    private val liveSlug = "reincarnation-of-the-suicidal-battle-god"

    // ─── fixture / oracle plumbing ──────────────────────────────────────────

    private fun fixture(name: String): ByteArray =
        javaClass.getResource("/scrapers/$name")?.readBytes()
            ?: error("fixture missing from test resources: $name")

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    /** OkHttp stub serving [bodies] by exact request URL (no sockets). */
    private fun stubClient(bodies: Map<String, ByteArray>): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req: Request = chain.request()
                // OkHttp canonicalises a bare-origin request URL to a
                // trailing slash ("https://host" -> "https://host/"), while
                // the builtin builds its home URL from the slash-less
                // resolvedBaseUrl. Without this fallback the stub 404s the
                // home fetch, fetchRawHtml returns "" and the builtin
                // throws "Azora home HTML unavailable" (AzoraScraper.kt:205)
                // before any island parsing — a harness routing miss, not
                // guest/builtin divergence. Path-bearing URLs are exact.
                val url = req.url.toString()
                val bytes = bodies[url] ?: bodies[url.trimEnd('/')]
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (bytes == null) 404 else 200)
                    .message("stub")
                    .body((bytes ?: ByteArray(0)).toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

    private fun oracle(bodies: Map<String, ByteArray>): MangaScraper =
        AzoraScraper(stubClient(bodies), settings)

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
        val expected = oracle(bodies).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(1, actual.featured.size)
        assertEquals("Solo Fixture", actual.featured.first().title)
        assertEquals(2, actual.latestChapters.size)
        assertEquals("solo-fixture", actual.latestChapters.first().mangaSlug)
        assertEquals(12f, actual.latestChapters.first().chapterNumber)
        assertEquals(1, actual.trending.size)
        assertEquals(expected, actual)
    }

    @Test
    fun homeLiveParity() = runBlocking {
        // Live capture (2026-12-11): zero astro-islands on the migrated
        // site, so BOTH engines return an empty home. This pins the
        // migration behaviour instead of leaving it implicit.
        val bodies = mapOf(base to fixture("azora_home_live_2026-12-11.html"))
        val expected = oracle(bodies).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue(actual.featured.isEmpty())
        assertTrue(actual.latestChapters.isEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun popularProjection() = runBlocking {
        // Frozen-ABI shape: WasmScraper.getPopularManga projects
        // home.featured (there is no popular entry). Pin that, not
        // equality with the builtin's API-backed getPopularManga.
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
        val expected = oracle(bodies).getMangaDetail("solo-fixture").getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail("solo-fixture").getOrThrow()

        assertEquals("Solo Fixture", actual.title)
        assertEquals("Some fixture description.", actual.description)
        assertTrue(actual.genres.contains("أكشن"))
        assertEquals(3, actual.chapters.size)
        assertEquals(3f, actual.chapters.first().number)
        assertEquals(3, actual.totalChapters)
        assertEquals(1, actual.relatedManga.size)
        assertEquals(expected, actual)
    }

    @Test
    fun detailStaticParity() = runBlocking {
        val bodies = mapOf(
            "$base/series/$liveSlug/" to fixture("azora_detail_live_2026-12-11.html")
        )
        val expected = oracle(bodies).getMangaDetail(liveSlug).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail(liveSlug).getOrThrow()

        assertEquals("Reincarnation of the Suicidal Battle God", actual.title)
        assertEquals(105, actual.totalChapters)
        assertTrue(
            "expected the RSC chapter list (>=100), got ${actual.chapters.size}",
            actual.chapters.size >= 100
        )
        assertEquals(102f, actual.chapters.first().number)
        assertEquals(expected, actual)
    }

    // ─── pages ──────────────────────────────────────────────────────────────

    @Test
    fun pagesParity() = runBlocking {
        val chapterUrl = "$base/series/$liveSlug/chapter-102"
        val bodies = mapOf(chapterUrl to fixture("azora_chapter_live_2026-12-11.html"))
        val expected = oracle(bodies).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        // The builtin's primary filter keeps only the two year-pathed
        // storage images on this capture (the /upload/series pages and
        // the logo fail its WP-manga/year/data-src test).
        assertEquals(2, actual.size)
        assertEquals(chapterUrl, actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    // ─── search ─────────────────────────────────────────────────────────────

    @Test
    fun searchParity() = runBlocking {
        val url = "$apiBase/api/query?searchTerm=one&perPage=30&page=1"
        val bodies = mapOf(url to fixture("azora_search_api_live_2026-12-11.json"))
        val expected = oracle(bodies).searchManga("one", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.searchManga("one", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals("everyone's-job-transfer:-shadow-lord-i'm-invincible-you-can-do-whatever-you-want",
            actual.first().slug)
        assertEquals(9.75f, actual.first().rating)
        assertEquals(expected, actual)
    }

    // ─── browse / genres ────────────────────────────────────────────────────

    @Test
    fun browseParity() = runBlocking {
        val bodies = mapOf(
            "$base/series/?page=1" to fixture("azora_series_live_2026-12-11.html")
        )
        val expected = oracle(bodies).browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        // The builtin spells getMangaByGenre as ?genres=...&page=... while
        // the WASM browse entry builds ?page=...&genres=... (WasmScraper
        // routes getMangaByGenre through browse). Same HTML stands in for
        // both spellings; DTO equality is the assertion that matters.
        val enc = java.net.URLEncoder.encode("أكشن", "UTF-8")
        val series = fixture("azora_series_live_2026-12-11.html")
        val bodies = mapOf(
            "$base/series/?genres=%2B$enc&page=1" to series,
            "$base/series/?page=1&genres=%2B$enc" to series
        )
        val expected = oracle(bodies).getMangaByGenre("أكشن", 1).getOrThrow()
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(
            "wasm guest never fetched the genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/series/?page=1&genres=%2B$enc" }
        )
        assertEquals(expected, actual)
    }

    @Test
    fun genresParity() = runBlocking {
        // The pre-existing selector fixture (live series pages no longer
        // render plain genre anchors; the builtin would return whatever
        // the same selectors find — pinned here on the audited shape).
        val bodies = mapOf("$base/series" to fixture("azora_genre_sample.html"))
        val expected = oracle(bodies).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
        assertEquals(expected, actual)
    }
}
