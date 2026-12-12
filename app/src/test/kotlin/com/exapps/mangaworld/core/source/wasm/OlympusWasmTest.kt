package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.OlympusScraper
import com.exapps.mangaworld.core.firebase.RemoteSelectorOverridesStore
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SourceDomainOverrides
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
import org.junit.Before
import org.junit.Test

/**
 * Wave 3 bespoke port — olympus Kotlin builtin -> Rust/WASM guest parity.
 *
 * Oracle rule (project AGENTS.md): NEVER re-implement selectors in a test.
 * Both engines run their REAL production paths against the SAME fixtures:
 *
 * - Kotlin oracle: the real [OlympusScraper] over a stub OkHttp interceptor
 *   (the DescriptorScraperTest pattern; no sockets, no solver cookies);
 * - WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and the
 *   Rust guest binary in test resources (`/wasm/olympus/source.wasm`;
 *   canonical source at `dashboard/plugins/_incoming/olympus/src/` — see
 *   its README.md. This test loads the `.wasm` only, never any `.rs`).
 *
 * Live captures dated 2026-12-11 (`*_live.html`): the site answered via its
 * olympustaff.com -> fareeqx.com redirect, hence the fareeqx hosts in the
 * test manifest (see the guest README's host audit). Detail pagination is
 * covered for real: page 1 + the captured `?page=2` merge, then the fake
 * fetchers answer empty/404 and both engines stop identically.
 *
 * Known structural divergences asserted as such below (host-side, not
 * guest bugs): `getPopularManga` on the WASM adapter is the home entry's
 * featured list (freeze §1.5/ScriptScraper shape), so popular parity is
 * asserted against the builtin's home featured, NOT its separate
 * getPopularManga fetch. Chapter `isPaid` has no field in the shared
 * result validator at all (OlympusWasmTest fixtures carry no locked
 * chapter cards — verified 2026-12-11), so it cannot be ported.
 */
class OlympusWasmTest {

    private val base = "https://olympustaff.com"
    private val detailSlug = "martial-peak"
    private val chapterUrl = "https://fareeqx.com/series/martial-peak/3862"

    @Before
    fun resetRemoteStores() {
        // JVM tests must not inherit another suite's RC/session state: the
        // builtin resolves its base URL and remote selectors through these.
        SourceDomainOverrides.replaceAll(emptyMap())
        RemoteSelectorOverridesStore.replaceAll(emptyMap())
    }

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
            "$base/?search=martial&page=1" to fixtureBytes("olympus_search_live.html"),
            "$base/series?page=1" to fixtureBytes("olympus_series_live.html"),
            "$base/series?genre=%D8%A3%D9%83%D8%B4%D9%86&page=1" to
                fixtureBytes("olympus_genre_live.html"),
            "$base/series?page=1&genre=%D8%A3%D9%83%D8%B4%D9%86" to
                fixtureBytes("olympus_genre_live.html"),
            "$base/series?page=1&state=%D9%85%D8%B3%D8%AA%D9%85%D8%B1%D8%A9" to
                fixtureBytes("olympus_series_live.html"),
            "$base/series" to fixtureBytes(genresFixture)
        )

    /** No solver cookies on the JVM (DescriptorScraperTest pattern). */
    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private fun builtinScraper(
        bodies: Map<String, ByteArray>,
        seen: MutableList<String> = mutableListOf()
    ): OlympusScraper {
        val client: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req: Request = chain.request()
                seen += req.url.toString()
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
        return OlympusScraper(client, settings)
    }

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

    // ─── entry-by-entry DTO parity against the REAL builtin ──────────────────

    @Test
    fun homeParity() = runBlocking {
        val expected = builtinScraper(bodies()).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertTrue("home latest must be non-empty", actual.latestChapters.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured (the
        // ScriptScraper/freeze shape). The builtin instead re-fetches home
        // and re-selects popular cards (no take(5)/take(10) cap, covers
        // without encodeForUrl). Equality therefore holds against the
        // builtin's HOME featured — asserted here, divergence documented.
        val expected = builtinScraper(bodies()).getHomeData().getOrThrow().featured
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(expected, wasm.getPopularManga().getOrThrow())
    }

    @Test
    fun detailParity() = runBlocking {
        val expected = builtinScraper(bodies()).getMangaDetail(detailSlug).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals(3858, actual.totalChapters)
        assertTrue(
            "detail must merge page 1 + captured page 2 (>40 chapters), got ${actual.chapters.size}",
            actual.chapters.size > 40
        )
        assertEquals(3862f, actual.chapters.first().number)
        assertEquals(expected, actual)
    }

    @Test
    fun pagesParity() = runBlocking {
        val expected = builtinScraper(bodies()).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertTrue("chapter pages must be non-empty", actual.isNotEmpty())
        // Full DTO equality (self-describing diff on failure): the builtin
        // list includes one genuine i.ibb.co page image alongside the
        // cdn.fareeqx.com pages, so no single-host assumption may be made.
        assertEquals(expected, actual)
        assertEquals(chapterUrl, actual.first().headers["Referer"])
    }

    @Test
    fun searchParity() = runBlocking {
        val expected = builtinScraper(bodies()).searchManga("martial", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("martial", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browseParity() = runBlocking {
        val expected = builtinScraper(bodies()).browseManga(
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
    fun browseGenreParity() = runBlocking {
        val expected = builtinScraper(bodies()).getMangaByGenre("أكشن", 1).getOrThrow()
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
        assertEquals(expected, actual)
        assertEquals(expected, wasm.getMangaByGenre("أكشن", 1).getOrThrow())
    }

    @Test
    fun browseStatusTypeSortParity() = runBlocking {
        // Exercises the builtin browse axes the WASM ctx carries: status
        // state= param (Arabic, form-encoded), type filter, OLDEST sort.
        val expected = builtinScraper(bodies()).browseManga(
            page = 1, genre = null, status = MangaStatus.ONGOING,
            type = MangaType.MANGA, sortBy = SortBy.OLDEST
        ).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = MangaStatus.ONGOING,
            type = MangaType.MANGA, sortBy = SortBy.OLDEST
        ).getOrThrow()

        assertEquals(expected, actual)
    }

    @Test
    fun genresParityLiveEmpty() = runBlocking {
        // The 2026-12-11 live /series capture carries no a.subtitle genre
        // links, so both engines return empty — equality holds but is
        // vacuous on this fixture; see the synthetic case below.
        val expected = builtinScraper(bodies()).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(expected, wasm.getGenres().getOrThrow())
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
            throw com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException("fetch failed (simulated)")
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
        // non-empty path through both real parsers.
        val expected = builtinScraper(bodies("olympus_genre_sample.html"))
            .getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies("olympus_genre_sample.html"))
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
        assertEquals(expected, actual)
    }
}
