package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.ScriptTestSupport
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.script.ScriptContextFactory
import com.exapps.mangaworld.core.source.script.ScriptLogger
import com.exapps.mangaworld.core.source.script.ScriptRunnerFactory
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 6 — manonga JS → Rust/WASM canary parity gate.
 *
 * The oracle rule (project AGENTS.md): NEVER re-implement selectors in a
 * test. Both engines therefore run their REAL production paths against the
 * SAME audited v11 fixtures
 * (`dashboard/plugins/_incoming/manonga/fixtures/`):
 *
 * - JS oracle: `ScriptRunnerFactory` + Rhino `source.js` (v11 bytes,
 *   sha-pinned exactly as `ScriptCanaryTest` does);
 * - WASM guest: `WasmRunnerFactory` + `WasmScraper` over the Rust guest
 *   binary in test resources (`/wasm/manonga/source.wasm`; canonical
 *   source is the multi-file project at
 *   `dashboard/plugins/_incoming/manonga/src/` — see its README.md.
 *   This test loads the `.wasm` only, never any `.rs` resource).
 *
 * Every entry the fixtures cover asserts DTO EQUALITY between the two
 * engines (data-class equality on the mapped domain models), plus the same
 * spot checks `ScriptCanaryTest` pins, so a vacuous both-empty pass cannot
 * hide a dead guest. Fetchers are fakes serving identical bytes per URL —
 * no sockets, no network-shaped assumptions.
 *
 * Fixture URL map mirrors `ScriptCanaryTest.runner()` (the genres entry
 * reuses the browse capture at `/manga-list`, as there).
 */
class ManongaWasmTest {

    private val base = "https://manonga.online"
    private val detailSlug = "a-dimwitted-monk-fell-from-heaven"
    private val chapter44 = "$base/manga/$detailSlug/44"

    // ─── fixture / payload plumbing (mirrors ScriptCanaryTest) ──────────────

    private fun dashboardFile(vararg parts: String): File {
        val anchored = System.getProperty("canary.dashboard.dir")
            ?.takeIf { it.isNotBlank() }
            ?.let { File(it, parts.joinToString("/")) }
        if (anchored != null) {
            if (anchored.isFile) return anchored
            error("canary file missing: ${anchored.path} (repo-anchored)")
        }
        val start = runCatching { File(System.getProperty("user.dir")).canonicalFile }
            .getOrElse { File(".").absoluteFile }
        val chain = generateSequence(start) { it.parentFile }.take(6).toList()
        val rel = "dashboard/" + parts.joinToString("/")
        val candidates = chain.map { File(it, rel) } + File(rel)
        return candidates.firstOrNull { it.isFile }
            ?: error("canary file missing: $rel (tried ${candidates.map { it.path }})")
    }

    private fun fixture(name: String): ByteArray =
        dashboardFile("plugins", "_incoming", "manonga", "fixtures", name).readBytes()

    private fun bodies(): MutableMap<String, ByteArray> = mutableMapOf(
        "$base/" to fixture("home.html"),
        "$base/manga-list?page=1" to fixture("browse-p1.html"),
        // Genre browse appends ?cat=<id>; the same capture stands in
        // (ScriptCanaryTest does the equivalent for /manga-list).
        "$base/manga-list?page=1&cat=1" to fixture("browse-p1.html"),
        "$base/search?query=naruto" to fixture("search-naruto.json"),
        "$base/manga/$detailSlug/" to fixture("detail-a-dimwitted-monk.html"),
        chapter44 to fixture("pages-ch44.html"),
        "$base/manga-list" to fixture("browse-p1.html")
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(
        engine: SourceEngine,
        scriptSha256: String? = null,
        wasmSha256: String? = null
    ) = PluginManifest(
        id = SourceId("manonga"),
        version = if (engine == SourceEngine.WASM) 12 else 11,
        minAppVersion = if (engine == SourceEngine.WASM) "9.9.0" else "9.1.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = if (engine == SourceEngine.SCRIPT) 1 else null,
        names = mapOf("ar" to "مانجا اون لاين", "en" to "Manonga"),
        logo = null,
        engine = engine,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = false,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("manonga.online", "www.onma.me", "www.onma.top"),
        timeoutMs = 15_000,
        maxResponseMb = 10,
        scriptSha256 = scriptSha256,
        wasmApi = if (engine == SourceEngine.WASM) 1 else null,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/manonga/source.wasm")
            ?.readBytes()
            ?: error("manonga guest wasm missing from test resources")

    /** The JS oracle: real Rhino runner over the real v11 source.js. */
    private fun scriptScraper(): com.exapps.mangaworld.core.data.remote.scraper.MangaScraper {
        val js = dashboardFile("plugins", "_incoming", "manonga", "source.js").readBytes()
        val factory = ScriptRunnerFactory(
            ScriptContextFactory(),
            ScriptTestSupport.FakeFetcher(bodies()),
            ScriptLogger { _, _, _ -> },
            RecordingPluginTelemetry(),
            Dispatchers.Unconfined
        )
        return factory.create(manifest(SourceEngine.SCRIPT, scriptSha256 = sha256Hex(js)), js)
            .getOrThrow()
    }

    /** The WASM guest under test, over the real [WasmRunner] + bridge. */
    private fun wasmScraper(): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies())
        val bytes = guestBytes()
        val m = manifest(SourceEngine.WASM, wasmSha256 = sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "manonga",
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
        val m = manifest(SourceEngine.WASM, wasmSha256 = sha256Hex(bytes))
        val result = factory.create(m, bytes, sha256Hex(bytes))
        assertTrue("expected load-gate success, got $result", result.isSuccess)
    }

    // ─── entry-by-entry DTO parity against the JS oracle ─────────────────────

    @Test
    fun homeParity() = runBlocking {
        val expected = scriptScraper().getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals("One Piece", actual.featured.first().title)
        assertEquals("one-piece-", actual.featured.first().slug)
        assertTrue(actual.latestChapters.isNotEmpty())
        assertEquals("one-piece-", actual.latestChapters.first().mangaSlug)
        assertEquals(expected, actual)
    }

    @Test
    fun popularParity() = runBlocking {
        val expected = scriptScraper().getPopularManga().getOrThrow()
        val (wasm, _) = wasmScraper()
        assertEquals(expected, wasm.getPopularManga().getOrThrow())
    }

    @Test
    fun browseParity() = runBlocking {
        val expected = scriptScraper().browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(itemsNotEmpty(actual))
        assertEquals("2-jikanme-hoken-taiiku", actual.first().slug)
        assertTrue(actual.first().coverUrl.startsWith("https://www.onma.top/"))
        assertEquals(expected, actual)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val expected = scriptScraper().browseManga(
            page = 1, genre = "أكشن", status = MangaStatus.ONGOING,
            type = MangaType.MANGA, sortBy = SortBy.POPULARITY
        ).getOrThrow()
        val (wasm, fetcher) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = MangaStatus.ONGOING,
            type = MangaType.MANGA, sortBy = SortBy.POPULARITY
        ).getOrThrow()

        // The guest must map the Arabic genre to the audited ?cat=1 route
        // (status/type/sort are ctx-carried but the JS oracle ignores them).
        assertTrue(
            "wasm guest never fetched the cat=1 genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/manga-list?page=1&cat=1" }
        )
        assertEquals(expected, actual)
        // getMangaByGenre is browse with genre set + LATEST (same guest path).
        val byGenre = wasm.getMangaByGenre("أكشن", 1).getOrThrow()
        assertEquals(expected, byGenre)
    }

    @Test
    fun searchParity() = runBlocking {
        val expected = scriptScraper().searchManga("naruto", 1).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.searchManga("naruto", 1).getOrThrow()

        assertTrue(actual.any { it.title == "Naruto" && it.slug == "naruto_" })
        assertEquals(expected, actual)
    }

    @Test
    fun detailParity() = runBlocking {
        val expected = scriptScraper().getMangaDetail(detailSlug).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals("A \"Dimwitted\" Monk fell from Heaven", actual.title)
        assertEquals(44, actual.chapters.size)
        assertEquals(44f, actual.chapters.first().number)
        assertTrue(actual.chapters.first().url.startsWith("https://manonga.online/"))
        assertTrue(actual.genres.contains("كوميدي"))
        assertEquals(expected, actual)
    }

    @Test
    fun pagesParity() = runBlocking {
        val expected = scriptScraper().getChapterPages(chapter44).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getChapterPages(chapter44).getOrThrow()

        // 9 page images in the fixture, one duplicate + one logo: 8 unique.
        assertEquals(8, actual.size)
        assertTrue(actual.all { it.url.startsWith("https://www.onma.top/uploads/manga/") })
        assertEquals(chapter44, actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    @Test
    fun genresParity() = runBlocking {
        val expected = scriptScraper().getGenres().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.contains("أكشن"))
        assertTrue("expected >= 30 genres, got ${actual.size}", actual.size >= 30)
        assertEquals(expected, actual)
    }

    private fun itemsNotEmpty(items: List<com.exapps.mangaworld.domain.model.MangaItem>) =
        items.isNotEmpty()

    // ─── Issue 3/4: fetch-failure degradation + cover http normalisation ─────
    // REQUIRES rebuilt guest binaries (wasm-guest-build workflow) placed at
    // /wasm/manonga/source.wasm — against stale prebuilt bytes these fail by
    // design (the old guest traps, the old cover path passes http through).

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
            throw com.exapps.mangaworld.core.source.script.ScriptHttpException("fetch failed (simulated)")
    }

    private fun wasmScraperWith(fetcher: WasmFetcher): WasmScraper {
        val bytes = guestBytes()
        val m = manifest(SourceEngine.WASM, wasmSha256 = sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        return WasmScraper(
            sourceId = "manonga",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
    }

    @Test
    fun listEntriesDegradeToEmptyOnFetchFailure() = runBlocking {
        val wasm = wasmScraperWith(ThrowingWasmFetcher())
        val home = wasm.getHomeData().getOrThrow()
        assertTrue(home.featured.isEmpty() && home.latestChapters.isEmpty() && home.trending.isEmpty())
        assertTrue(wasm.searchManga("naruto", 1).getOrThrow().isEmpty())
        assertTrue(
            wasm.browseManga(page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST)
                .getOrThrow().isEmpty()
        )
        assertTrue(wasm.getGenres().getOrThrow().isEmpty())
    }

    @Test
    fun detailAndPagesStillSurfaceFetchFailure() = runBlocking {
        val wasm = wasmScraperWith(ThrowingWasmFetcher())
        assertTrue(wasm.getMangaDetail(detailSlug).isFailure)
        assertTrue(wasm.getChapterPages(chapter44).isFailure)
    }

    @Test
    fun httpCoversNormalisedSameHostUpgradedForeignBlanked() = runBlocking {
        val homeHtml = """
            <html><head><title>Manonga</title></head><body>
            <div class="manga-item">
              <div class="manga-heading"><a href="/manga/one-piece/">One Piece</a></div>
              <div class="right-image"><img data-src="http://manonga.online/covers/onepiece.jpg"></div>
            </div>
            <div class="manga-item">
              <div class="manga-heading"><a href="/manga/naruto/">Naruto</a></div>
              <div class="right-image"><img data-src="http://foreign.example/naruto.jpg"></div>
            </div>
            </body></html>
        """.trimIndent()
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            mutableMapOf("$base/" to homeHtml.toByteArray(Charsets.UTF_8))
        )
        val wasm = wasmScraperWith(fetcher)
        val covers = wasm.getHomeData().getOrThrow().featured.associate { it.slug to it.coverUrl }
        assertEquals("https://manonga.online/covers/onepiece.jpg", covers["one-piece"])
        assertEquals("", covers["naruto"])
    }
}
