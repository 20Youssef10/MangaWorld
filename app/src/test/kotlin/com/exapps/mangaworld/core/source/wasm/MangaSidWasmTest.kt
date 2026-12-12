package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.MangaSidScraper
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
 * Wave 3 — mangasid Kotlin builtin → Rust/WASM guest parity gate.
 *
 * Oracle rule (project AGENTS.md): NEVER re-implement selectors in a test.
 * Both sides run their REAL production paths against identical fixture
 * bytes:
 *
 * - oracle: the builtin `MangaSidScraper` over an OkHttp interceptor stub
 *   (the DescriptorScraperTest pattern), no sockets;
 * - guest: `WasmScraper` over the Rust guest binary in test resources
 *   (`/wasm/mangasid/source.wasm`, built in CI from
 *   `dashboard/plugins/_incoming/mangasid/src/` — this test loads only the
 *   `.wasm` resource, never any `.rs`), executed by the real
 *   [WasmRunnerFactory] + Chicory test engine + bridge, with
 *   [WasmTestSupport.FakeWasmFetcher] serving the same bodies per URL.
 *
 * Every entry asserts DTO equality (data-class equality on the mapped
 * domain models) plus spot checks so a vacuous both-empty pass cannot
 * hide a dead guest.
 *
 * Fixtures: dated live captures, 2026-12-11 (`scrapers/`), detail slug
 * `murim-login`, chapter `/reader/murim-login/257`.
 *
 * Known frozen-validator divergences (asserted structurally, not via DTO
 * equality): `getPopularManga` has no WASM entry — `WasmScraper` projects
 * home.featured — so `popularProjection` pins that shape instead of
 * equality with the builtin's full first page. Chapter `isPaid` cannot be
 * expressed by the frozen result schema; every chapter in the live
 * fixture is price 0, so strict equality holds.
 */
class MangaSidWasmTest {

    private val base = "https://mangasid.com"
    private val detailSlug = "murim-login"
    private val chapter257 = "$base/reader/murim-login/257"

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
                val bytes = bodies[req.url.toString()]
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
        MangaSidScraper(stubClient(bodies), settings)

    // ─── wasm plumbing ──────────────────────────────────────────────────────

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("mangasid"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "مانجا سيد", "en" to "MangaSid"),
        logo = "mangasid/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("mangasid.com", "api.mangasid.com", "img.mangasid.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/mangasid/source.wasm")
            ?.readBytes()
            ?: error("mangasid guest wasm missing from test resources (built in CI)")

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
            sourceId = "mangasid",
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
    fun homeParity() = runBlocking {
        val bodies = mapOf(
            "$base/manga-list" to fixture("mangasid_list_live_2026-12-11.html")
        )
        val expected = oracle(bodies).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(8, actual.featured.size)
        assertTrue(actual.latestChapters.isNotEmpty())
        assertEquals("want-to-go-grocery-shopping-together", actual.latestChapters.first().mangaSlug)
        assertEquals(59f, actual.latestChapters.first().chapterNumber)
        assertEquals(20, actual.trending.size)
        assertEquals(expected, actual)
    }

    @Test
    fun popularProjection() = runBlocking {
        // Frozen-ABI shape: WasmScraper.getPopularManga projects
        // home.featured (there is no popular entry). Pin that, not
        // equality with the builtin's full-page popular list.
        val bodies = mapOf(
            "$base/manga-list" to fixture("mangasid_list_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val home = wasm.getHomeData().getOrThrow()
        assertTrue(home.featured.isNotEmpty())
        assertEquals(home.featured, wasm.getPopularManga().getOrThrow())
    }

    // ─── detail ─────────────────────────────────────────────────────────────

    @Test
    fun detailParity() = runBlocking {
        val bodies = mapOf(
            "$base/manga/$detailSlug" to fixture("mangasid_detail_live_2026-12-11.html")
        )
        val expected = oracle(bodies).getMangaDetail(detailSlug).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals("Murim Login", actual.title)
        assertEquals(264, actual.chapters.size)
        assertEquals(257f, actual.chapters.first().number)
        assertEquals(264, actual.totalChapters)
        assertTrue(actual.genres.contains("أكشن"))
        assertEquals(expected, actual)
    }

    // ─── pages ──────────────────────────────────────────────────────────────

    @Test
    fun pagesParity() = runBlocking {
        val bodies = mapOf(chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"))
        val expected = oracle(bodies).getChapterPages(chapter257).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        // The builtin returns THREE pages on this capture: the two
        // data-url images plus the chapter URL itself, from Jsoup
        // abs:src resolving the third reader img's empty src against
        // the document base (prior CI run: the oracle list itself has
        // 3 entries). Derive the size from the oracle, never a literal.
        assertEquals(expected.size, actual.size)
        assertTrue(
            actual.all { it.url.startsWith("https://img.mangasid.com/") || it.url == chapter257 }
        )
        assertEquals(chapter257, actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    // ─── pages reader-unlock (POST /api/reader/pages) ───────────────────────

    @Test
    fun pagesUnlockViaPost() = runBlocking {
        val unlockUrl = "https://api.mangasid.com/api/reader/pages"
        val unlocked = (1..13).map { i ->
            "https://img.mangasid.com/public-mangatek/uploads/arabic/deadbeef/page%02d.webp?v=1".format(i)
        }
        val unlockBody = unlocked
            .joinToString(prefix = "{\"success\":true,\"data\":[", postfix = "]}") { "\"$it\"" }
            .toByteArray()
        val bodies = mapOf(
            chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"),
            unlockUrl to unlockBody
        )
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        assertEquals(unlocked, actual.map { it.url })
        // The guest must POST the island unlock fields; proof is a 64-char
        // lowercase-hex SHA-256 (its value is pinned by the live 2026-12-12
        // capture, not re-derived here — the fixture token is dated).
        val post = fetcher.seen.single { it.method == "POST" && it.url == unlockUrl }
        val sent = String(post.body!!, Charsets.UTF_8)
        assertTrue(sent.contains("\"chapterId\":332440"))
        assertTrue(sent.contains("\"mangaSlug\":\"murim-login\""))
        assertTrue(sent.contains("\"chapterNumber\":\"257\""))
        assertTrue(sent.contains("\"token\":\""))
        val proof = Regex("\"proof\":\"([0-9a-f]{64})\"").find(sent)?.groupValues?.get(1)
        assertTrue("proof missing or not 64-hex", proof != null)
    }

    @Test
    fun pagesFallbackWhenUnlockFails() = runBlocking {
        val unlockUrl = "https://api.mangasid.com/api/reader/pages"
        val bodies = mapOf(
            chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"),
            unlockUrl to "{\"success\":false,\"message\":\"denied\"}".toByteArray()
        )
        val expected = oracle(bodies).getChapterPages(chapter257).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        assertEquals(expected, actual)
    }

    // ─── search / browse / genres ───────────────────────────────────────────

    @Test
    fun searchParity() = runBlocking {
        val url = "$base/manga-list?search=murim&page=1"
        val bodies = mapOf(url to fixture("mangasid_search_live_2026-12-11.html"))
        val expected = oracle(bodies).searchManga("murim", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.searchManga("murim", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertTrue(actual.any { it.slug == "murim-login" })
        assertEquals(expected, actual)
    }

    @Test
    fun browseParity() = runBlocking {
        val url = "$base/manga-list?page=1&sort=latest"
        val bodies = mapOf(url to fixture("mangasid_browse_live_2026-12-11.html"))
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
        // the WASM browse entry builds ?page=...&sort=latest&genres=...
        // (WasmScraper routes getMangaByGenre through browse). Same HTML
        // stands in for both spellings; DTO equality is the assertion.
        val enc = java.net.URLEncoder.encode("أكشن", "UTF-8")
        val list = fixture("mangasid_browse_live_2026-12-11.html")
        val bodies = mapOf(
            "$base/manga-list?genres=$enc&page=1" to list,
            "$base/manga-list?page=1&sort=latest&genres=$enc" to list
        )
        val expected = oracle(bodies).getMangaByGenre("أكشن", 1).getOrThrow()
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(
            "wasm guest never fetched the genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/manga-list?page=1&sort=latest&genres=$enc" }
        )
        assertEquals(expected, actual)
    }

    @Test
    fun genresParity() = runBlocking {
        val bodies = mapOf(
            "$base/genres" to fixture("mangasid_genres_live_2026-12-11.html")
        )
        val expected = oracle(bodies).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals(expected, actual)
    }
}
