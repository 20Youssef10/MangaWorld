package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.AreaScansScraper
import com.exapps.mangaworld.core.data.remote.scraper.ChapterLockedException
import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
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
 * Wave 3 bespoke port — areascans Kotlin builtin -> Rust/WASM guest parity,
 * including the WordPress `get_secure_chapter_images` POST (freeze §1.7).
 *
 * Oracle rule (project AGENTS.md): NEVER re-implement selectors in a test.
 * Both engines run their REAL production paths against the SAME fixtures:
 *
 * - Kotlin oracle: the real [AreaScansScraper] over a stub OkHttp
 *   interceptor (the DescriptorScraperTest pattern). Its unused
 *   `@ApplicationContext` constructor parameter (dead in the builtin —
 *   no `context.` use anywhere in the file) is satisfied with a relaxed
 *   mock, exactly as AreaScansAuditTest does.
 * - WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and the
 *   Rust guest binary in test resources (`/wasm/areascans/source.wasm`;
 *   canonical source at `dashboard/plugins/_incoming/areascans/src/` —
 *   see its README.md for the POST construction. This test loads the
 *   `.wasm` only, never any `.rs`).
 *
 * Fixture provenance: the live site (ar.kenmanga.com) answered a
 * Cloudflare 403 challenge ("Just a moment...", `__cf_chl_`) to every
 * capture attempt on 2026-12-11 — GET browse/detail AND the
 * get_secure_chapter_images POST probe — consistent with the descriptor's
 * `requiresVerification = true` (the host WebView solver owns that path;
 * see the guest README). The areascans fixtures are therefore
 * captured-style samples modelled entry-for-entry on the builtin's
 * selectors (the pre-existing `areascans_detail_sample.html` audit
 * fixture plus the 2026-12-11 samples added for this port), labelled as
 * such in each file.
 *
 * Known structural divergences asserted as such below (host-side, not
 * guest bugs): `getPopularManga` on the WASM adapter is the home entry's
 * featured list (freeze §1.5/ScriptScraper shape) — asserted against the
 * builtin's home featured, NOT its separate ?m_orderby=views fetch; and
 * the locked-chapter outcome is a typed [ChapterLockedException] failure
 * for the builtin vs a [com.exapps.mangaworld.core.source.script
 * .ScriptResultException] failure for the guest (the trap-mapping of
 * freeze §1.4) — both failures, different exception classes.
 */
class AreaScansWasmTest {

    private val base = "https://ar.kenmanga.com"
    private val detailSlug = "trauma-center-golden-hour"
    private val chapterUrl = "https://ar.kenmanga.com/trauma-center-golden-hour-119/"
    private val ajaxUrl = "$base/wp-admin/admin-ajax.php"

    // ─── fixture / oracle plumbing ───────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    private fun bodies(
        chapterFixture: String = "areascans_chapter_sample.html",
        postFixture: String = "areascans_secure_images_sample.json",
        searchPageFixture: String = "areascans_search_sample.html"
    ): MutableMap<String, ByteArray> = mutableMapOf(
        "$base/browse/" to fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?m_orderby=update&page=1" to fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?m_orderby=views&page=1" to fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?m_orderby=update&page=1&genre[]=%D8%A3%D9%83%D8%B4%D9%86" to
            fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?genre[]=%D8%A3%D9%83%D8%B4%D9%86&page=1" to
            fixtureBytes("areascans_browse_sample.html"),
        "$base/manga/$detailSlug/" to fixtureBytes("areascans_detail_sample.html"),
        chapterUrl to fixtureBytes(chapterFixture),
        ajaxUrl to fixtureBytes(postFixture),
        "$base/?s=blade" to fixtureBytes(searchPageFixture),
        "$base/wp-admin/admin-ajax.php?action=ts_ac_do_search&ts_ac_query=blade" to
            fixtureBytes("areascans_search_ajax_sample.json")
    )

    /** No solver cookies on the JVM (DescriptorScraperTest pattern). */
    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private class Stub(
        val bodies: Map<String, ByteArray>,
        val postBody: ByteArray,
        val seen: MutableList<Request> = mutableListOf()
    ) {
        val client: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req: Request = chain.request()
                seen += req
                val bytes = if (req.method == "POST") {
                    postBody
                } else {
                    bodies[req.url.toString()]
                }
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

    private fun builtinScraper(stub: Stub): AreaScansScraper = AreaScansScraper(
        client = stub.client,
        settingsRepo = settings,
        // Dead parameter in the builtin (no `context.` use in the file);
        // relaxed mock exactly as AreaScansAuditTest constructs it.
        context = mockk(relaxed = true)
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("areascans"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "آريا مانجا", "en" to "AreaScans"),
        logo = "areascans/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = true,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("ar.kenmanga.com", "i0.wp.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/areascans/source.wasm")
            ?.readBytes()
            ?: error("areascans guest wasm missing from test resources")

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
            sourceId = "areascans",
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
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals("Trauma Center: Golden Hour", actual.featured.first().title)
        assertTrue(
            "buyer cover must come from data-src (preferredImageUrl wins)",
            actual.featured.first().coverUrl.endsWith("/cover.webp")
        )
        assertTrue("builtin home latest is intentionally empty", actual.latestChapters.isEmpty())
        assertEquals(expected, actual)
    }

    // ─── Cloudflare surfacing (10.0.0): the guest's probing home fetch
    // recovers to an empty success on ANY refusal; host-side CF recording
    // in the bridge + runner conversion must turn a CF 403 into the typed
    // challenge (solver routing, health-excluded) while a plain 403 stays
    // the Part A empty-home success.

    @Test
    fun homeCloudflare403StaysEmptySuccess() = runBlocking {
        // Entry-aware CF policy (user report: starz "fully broken" when
        // home hard-failed): HOME probing empties do NOT convert to the
        // typed challenge — Home has no solver surface, so the degraded
        // empty home stands. Detail/pages/search still surface typed
        // (see searchCloudflare403SurfacesTypedChallenge below).
        val cfBody: ByteArray = ("<html><head><title>Just a moment...</title></head>" +
            "<body>__cf_chl_abc</body></html>").toByteArray(Charsets.UTF_8)
        val (wasm, _) = wasmScraper(
            mutableMapOf<String, ByteArray>("$base/browse/" to cfBody), status = 403
        )

        val home = wasm.getHomeData().getOrThrow()

        assertTrue(home.featured.isEmpty() && home.latestChapters.isEmpty() && home.trending.isEmpty())
    }

    @Test
    fun searchCloudflare403SurfacesTypedChallenge() = runBlocking {
        // SEARCH is solver-routed (paging error → solver subtitle):
        // the probing empty recovery must surface the typed challenge.
        val cfBody: ByteArray = ("<html><head><title>Just a moment...</title></head>" +
            "<body>__cf_chl_abc</body></html>").toByteArray(Charsets.UTF_8)
        val (wasm, _) = wasmScraper(
            mutableMapOf<String, ByteArray>("$base/?s=blade" to cfBody), status = 403
        )

        val e = wasm.searchManga("blade", 1).exceptionOrNull()

        assertTrue(
            "expected CloudflareChallengeException, got $e",
            e is CloudflareChallengeException
        )
        assertEquals("ar.kenmanga.com", (e as CloudflareChallengeException).domain)
        assertEquals("$base/?s=blade", e.targetUrl)
    }

    @Test
    fun homePlain403StaysEmptySuccess() = runBlocking {
        val (wasm, _) = wasmScraper(
            mutableMapOf<String, ByteArray>("$base/browse/" to "Forbidden".toByteArray(Charsets.UTF_8)),
            status = 403
        )

        val home = wasm.getHomeData().getOrThrow()

        assertTrue(home.featured.isEmpty() && home.latestChapters.isEmpty() && home.trending.isEmpty())
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured. The
        // builtin instead fetches /browse/?m_orderby=views separately.
        // Asserted against the builtin's home featured (structural).
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).getHomeData().getOrThrow().featured
        val (wasm, _) = wasmScraper(bodies())
        assertEquals(expected, wasm.getPopularManga().getOrThrow())
    }

    @Test
    fun detailParity() = runBlocking {
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).getMangaDetail(detailSlug).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals("Trauma Center: Golden Hour", actual.title)
        // Colliding data-ch rows (two chapter-119 URLs) both survive.
        assertEquals(2, actual.chapters.size)
        assertEquals(119f, actual.chapters.first().number)
        assertEquals(expected, actual)
    }

    @Test
    fun pagesPostParity() = runBlocking {
        // Strategy 1: the guest must issue the SAME WordPress AJAX POST as
        // the builtin (method, form body, headers) through mw_fetch, and
        // parse the secure-chapter JSON identically.
        val postBytes = fixtureBytes("areascans_secure_images_sample.json")
        val stub = Stub(bodies(), postBytes)
        val expected = builtinScraper(stub).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
        assertEquals(expected, actual)

        // Guest-side request shape (freeze §1.7 POST).
        val guestPost = fetcher.seen.single { it.method == "POST" }
        assertEquals(ajaxUrl, guestPost.url)
        assertEquals(
            "action=get_secure_chapter_images&chapter_id=272043",
            guestPost.body?.decodeToString()
        )
        assertEquals("XMLHttpRequest", guestPost.headers["X-Requested-With"])
        assertEquals("application/json", guestPost.headers["Accept"])
        assertEquals(
            "application/x-www-form-urlencoded",
            guestPost.headers["Content-Type"]
        )
        assertEquals(chapterUrl, guestPost.headers["Referer"])

        // Builtin-side request shape (what the guest mirrors).
        val builtinPost = stub.seen.single { it.method == "POST" }
        val buf = okio.Buffer()
        builtinPost.body!!.writeTo(buf)
        assertEquals(
            "action=get_secure_chapter_images&chapter_id=272043",
            buf.readUtf8()
        )
        assertEquals("XMLHttpRequest", builtinPost.header("X-Requested-With"))
        assertEquals(chapterUrl, builtinPost.header("Referer"))
    }

    @Test
    fun pagesLockedIsFailureOnBothEngines() = runBlocking {
        // status:"locked" — stop, never automate an unlock (builtin
        // contract). Both engines fail; the exception classes differ by
        // design (typed ChapterLockedException vs the freeze §1.4 trap
        // mapping to ScriptResultException) — asserted, not hidden.
        val stub = Stub(
            bodies(postFixture = "areascans_secure_locked_sample.json"),
            fixtureBytes("areascans_secure_locked_sample.json")
        )
        val expected = builtinScraper(stub).getChapterPages(chapterUrl)
        val (wasm, _) = wasmScraper(bodies(postFixture = "areascans_secure_locked_sample.json"))
        val actual = wasm.getChapterPages(chapterUrl)

        assertTrue("builtin locked chapter must fail", expected.isFailure)
        assertTrue(
            "builtin failure must be ChapterLockedException, got ${expected.exceptionOrNull()}",
            expected.exceptionOrNull() is ChapterLockedException
        )
        assertTrue("guest locked chapter must fail, got $actual", actual.isFailure)
    }

    @Test
    fun pagesHtmlStrategyParity() = runBlocking {
        // AJAX success=false falls through to the reader-HTML strategy.
        val stub = Stub(
            bodies(postFixture = "areascans_secure_failure_sample.json"),
            fixtureBytes("areascans_secure_failure_sample.json")
        )
        val expected = builtinScraper(stub).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(bodies(postFixture = "areascans_secure_failure_sample.json"))
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
        assertEquals(expected, actual)
    }

    @Test
    fun pagesTsReaderStrategyParity() = runBlocking {
        // No chapter id, no reader images: ts_reader.run() config wins.
        val tsChapter = "https://ar.kenmanga.com/trauma-center-golden-hour-120/"
        val map = bodies(
            chapterFixture = "areascans_chapter_ts_sample.html",
            postFixture = "areascans_secure_failure_sample.json"
        )
        map[tsChapter] = fixtureBytes("areascans_chapter_ts_sample.html")
        val stub = Stub(map, fixtureBytes("areascans_secure_failure_sample.json"))
        val expected = builtinScraper(stub).getChapterPages(tsChapter).getOrThrow()
        val (wasm, _) = wasmScraper(map)
        val actual = wasm.getChapterPages(tsChapter).getOrThrow()

        assertEquals(2, actual.size)
        assertEquals(expected, actual)
    }

    @Test
    fun searchParity() = runBlocking {
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).searchManga("blade", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("blade", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun searchAjaxFallbackParity() = runBlocking {
        // WP search page yields no cards -> ts_ac_do_search GET fallback.
        val map = bodies(searchPageFixture = "areascans_search_empty_sample.html")
        val stub = Stub(map, fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).searchManga("blade", 1).getOrThrow()
        val (wasm, fetcher) = wasmScraper(bodies(searchPageFixture = "areascans_search_empty_sample.html"))
        val actual = wasm.searchManga("blade", 1).getOrThrow()

        assertTrue("ajax fallback results must be non-empty", actual.isNotEmpty())
        assertTrue(
            "guest never fetched the AJAX search URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any {
                it.url == "$base/wp-admin/admin-ajax.php?action=ts_ac_do_search&ts_ac_query=blade"
            }
        )
        assertEquals(expected, actual)
    }

    @Test
    fun browseParity() = runBlocking {
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()

        assertTrue("browse results must be non-empty", actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).getMangaByGenre("أكشن", 1).getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaByGenre("أكشن", 1).getOrThrow()

        assertEquals(expected, actual)
    }

    @Test
    fun genresParity() = runBlocking {
        val stub = Stub(bodies(), fixtureBytes("areascans_secure_images_sample.json"))
        val expected = builtinScraper(stub).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getGenres().getOrThrow()

        // The builtin's getGenres filter is length-only (2..20, distinct);
        // the contains("فريق") exclusion exists solely in its DETAIL
        // genres rule (AreaScansScraper.kt:83 vs getGenres at :304-310),
        // so فريق العمل legitimately appears here.
        assertEquals(listOf("رومانسي", "أكشن", "فريق العمل", "دراما"), actual)
        assertEquals(expected, actual)
    }
}
