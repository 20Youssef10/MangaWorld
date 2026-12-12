package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
import com.exapps.mangaworld.core.data.remote.scraper.StarzScraper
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
 * Wave 3 completion — starz Kotlin builtin -> Rust/WASM guest parity.
 * (Wave 2 verdict B: not descriptor-convertible; StarzScraper overrides
 * every entry point — see tmp/review/wave2-descriptor-conversions.md.)
 *
 * Oracle rule (project AGENTS.md): NEVER re-implement selectors in a
 * test. Both engines run their REAL production paths against the SAME
 * fixtures:
 *
 * - Kotlin oracle: the real [StarzScraper] over a stub OkHttp
 *   interceptor (the DescriptorScraperTest pattern; no sockets, cookies
 *   resolve to null);
 * - WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and
 *   the Rust guest binary in test resources (`/wasm/starz/source.wasm`;
 *   canonical source at `dashboard/plugins/_incoming/starz/src/` — see
 *   its README.md. The binary is CI-built later; this test is written
 *   against it, not run locally).
 *
 * Fixtures are LIVE captures dated 2026-12-11 (`starz_*_live.html`): the
 * site 301s starzmanga.com -> starzmanga.org, covers come from
 * starz.starzmanga.org and chapter pages from tempmanhwa.starzmanga.org
 * (hence those hosts in the test manifest — the shared validator
 * confines page/cover URLs to the declared hosts). The detail AJAX
 * primary POST is served the captured live fragment
 * (`starz_ajax_chapters_live.htmlfrag`) on both sides; admin-ajax is
 * stubbed to `{}` (unreached while the primary yields chapters).
 *
 * Known structural divergence asserted as such: `getPopularManga` on
 * the WASM adapter is the home entry's featured list (freeze
 * §1.5/ScriptScraper shape: popular widget take(8) there, the builtin's
 * own ?m_orderby=views grid here) — asserted against the builtin's home
 * featured. Genres on the live /manga/ capture are empty on both
 * engines (no genre list markup live), so the non-empty genres case
 * runs over the pre-existing captured-style sample.
 */
class StarzWasmTest {

    private val base = "https://starzmanga.com"
    private val slug = "the-return-of-the-crazy-demon"
    private val chapterUrl = "https://starzmanga.org/manga/$slug/224/"

    // ─── fixture / oracle plumbing ───────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    private fun bodies(
        genresFixture: String = "starz_manga_live.html"
    ): MutableMap<String, ByteArray> = mutableMapOf(
        base to fixtureBytes("starz_home_live.html"),
        "$base/" to fixtureBytes("starz_home_live.html"),
        "$base/manga/$slug/" to fixtureBytes("starz_detail_live.html"),
        "$base/manga/$slug/ajax/chapters/" to fixtureBytes("starz_ajax_chapters_live.htmlfrag"),
        "$base/wp-admin/admin-ajax.php" to "{}".toByteArray(Charsets.UTF_8),
        chapterUrl to fixtureBytes("starz_chapter_live.html"),
        "$base/manga/$slug/224/" to fixtureBytes("starz_chapter_live.html"),
        "$base/?s=demon&post_type=wp-manga&paged=1" to fixtureBytes("starz_search_live.html"),
        "$base/manga/?m_orderby=latest" to fixtureBytes("starz_manga_live.html"),
        "$base/manga/?m_orderby=views" to fixtureBytes("starz_manga_live.html"),
        "$base/manga/?genre=%D8%A3%D9%83%D8%B4%D9%86&page=1" to
            fixtureBytes("starz_manga_live.html"),
        "$base/manga/?m_orderby=latest&genre=%D8%A3%D9%83%D8%B4%D9%86" to
            fixtureBytes("starz_manga_live.html"),
        "$base/manga/" to fixtureBytes(genresFixture)
    )

    /** No solver cookies on the JVM (DescriptorScraperTest pattern). */
    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private class Stub(
        val bodies: Map<String, ByteArray>,
        val seen: MutableList<Request> = mutableListOf()
    ) {
        val client: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req: Request = chain.request()
                seen += req
                val bytes = bodies[req.url.toString()]
                if (bytes == null) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("stub-missing")
                        .body(ByteArray(0).toResponseBody("text/html".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("stub")
                        .body(bytes.toResponseBody("text/html".toMediaType()))
                        .build()
                }
            }
            .build()
    }

    private fun builtinScraper(stub: Stub): StarzScraper =
        StarzScraper(stub.client, settings)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("starz"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "مانجا ستارز", "en" to "Starz"),
        logo = "starz/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = true,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        // Descriptor verbatim (starzmanga.com, starz.starzmanga.com) +
        // fixture-proven live hosts: the .org domain the site now 301s
        // to, its image CDN, and the chapter-page CDN.
        allowedHosts = setOf(
            "starzmanga.com", "starz.starzmanga.com",
            "starzmanga.org", "starz.starzmanga.org", "tempmanhwa.starzmanga.org"
        ),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/starz/source.wasm")
            ?.readBytes()
            ?: error("starz guest wasm missing from test resources")

    private fun wasmScraper(
        bodies: MutableMap<String, ByteArray>,
        status: Int = 200
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies, defaultStatus = status)
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "starz",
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

    // ─── entry-by-entry DTO parity against the REAL builtin ──────────────────

    @Test
    fun homeParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertTrue("home latest must be non-empty", actual.latestChapters.isNotEmpty())
        assertEquals(expected, actual)
    }

    // ─── Cloudflare surfacing (10.0.0): home recovers to an empty success
    // on refusal (probing fetch) and detail traps after its probe ladder —
    // both must surface the typed challenge, not empty/generic failures.

    @Test
    fun homeCloudflare403StaysEmptySuccess() = runBlocking {
        // Entry-aware CF policy (user report: starz "fully broken" when
        // home hard-failed with no solver route on Home): HOME probing
        // empties keep the degraded empty success; detail (below) still
        // surfaces the typed challenge.
        val cfBody: ByteArray = ("<html><head><title>Just a moment...</title></head>" +
            "<body>__cf_chl_abc</body></html>").toByteArray(Charsets.UTF_8)
        val (wasm, _) = wasmScraper(
            bodies().keys.associateWith { cfBody }.toMutableMap(), status = 403
        )

        val home = wasm.getHomeData().getOrThrow()

        assertTrue(home.featured.isEmpty() && home.latestChapters.isEmpty() && home.trending.isEmpty())
    }

    @Test
    fun detailCloudflare403SurfacesTypedChallenge() = runBlocking {
        val cfBody: ByteArray = ("<html><head><title>Just a moment...</title></head>" +
            "<body>__cf_chl_abc</body></html>").toByteArray(Charsets.UTF_8)
        val (wasm, _) = wasmScraper(
            bodies().keys.associateWith { cfBody }.toMutableMap(), status = 403
        )

        val e = wasm.getMangaDetail(slug).exceptionOrNull()

        assertTrue(
            "expected CloudflareChallengeException, got $e",
            e is CloudflareChallengeException
        )
        // First probe candidate (/manga/<slug>/ on the .com base) is the
        // recorded challenge target.
        assertEquals("starzmanga.com", (e as CloudflareChallengeException).domain)
        assertEquals("$base/manga/$slug/", e.targetUrl)
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured (popular
        // widget take(8) via the builtin's home derivation). The builtin's
        // own getPopularManga fetches ?m_orderby=views through the grid.
        // Asserted against the builtin's home featured (structural).
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getHomeData().getOrThrow().featured
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(expected, wasm.getPopularManga().getOrThrow())
    }

    @Test
    fun detailParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getMangaDetail(slug).getOrThrow()
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.getMangaDetail(slug).getOrThrow()

        assertTrue(
            "merged chapter list must be large, got ${actual.chapters.size}",
            actual.chapters.size > 200
        )
        assertEquals(224f, actual.chapters.first().number)
        // The guest must have probed the primary AJAX chapters POST
        // (empty form body) exactly as the builtin does.
        assertTrue(
            "guest never POSTed the primary chapters AJAX: ${fetcher.seen.map { it.method + " " + it.url }}",
            fetcher.seen.any {
                it.method == "POST" && it.url == "$base/manga/$slug/ajax/chapters/"
            }
        )
        assertEquals(expected, actual)
    }

    @Test
    fun pagesParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertTrue("chapter pages must be non-empty", actual.isNotEmpty())
        assertTrue(
            actual.all { it.url.startsWith("https://tempmanhwa.starzmanga.org/") }
        )
        assertEquals(chapterUrl, actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    @Test
    fun searchParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).searchManga("demon", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("demon", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browseParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue("browse results must be non-empty", actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browsePopularityParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()

        assertEquals(expected, actual)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getMangaByGenre("أكشن", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaByGenre("أكشن", 1).getOrThrow()

        assertEquals(expected, actual)
    }

    @Test
    fun genresParityLiveEmpty() = runBlocking {
        // The live /manga/ capture carries no genre-list markup, so both
        // engines return empty — equality holds but is vacuous here;
        // see the synthetic case below for the non-empty path.
        val stub = Stub(bodies())
        val expected = builtinScraper(stub).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(expected, wasm.getGenres().getOrThrow())
    }

    @Test
    fun genresParitySynthetic() = runBlocking {
        // Pre-existing captured-style genre sample over the real parsers.
        val stub = Stub(bodies(genresFixture = "starz_genre_sample.html"))
        val expected = builtinScraper(stub).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies(genresFixture = "starz_genre_sample.html"))
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
        assertEquals(expected, actual)
    }
}
