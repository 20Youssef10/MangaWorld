package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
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
 * Wave 3 bespoke port — areascans Rust/WASM guest golden suite,
 * including the WordPress `get_secure_chapter_images` POST (freeze §1.7).
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Its DTOs were CI-proven equal to the guest's
 * on these fixtures, so the parity assertions became fixture-pinned
 * goldens (titles, covers, chapter counts, the secure-images POST
 * shape, locked-chapter failure, search/browse first slugs) — never
 * selector re-implementations in test code.
 *
 * WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and the
 * Rust guest binary in test resources (`/wasm/areascans/source.wasm`;
 * canonical source at `dashboard/plugins/_incoming/areascans/src/` —
 * see its README.md for the POST construction. This test loads the
 * `.wasm` only, never any `.rs`).
 *
 * Fixture provenance: the live site (ar.kenmanga.com) answered a
 * Cloudflare 403 challenge ("Just a moment...", `__cf_chl_`) to every
 * capture attempt on 2026-12-11 — GET browse/detail AND the
 * get_secure_chapter_images POST probe — consistent with the
 * descriptor's `requiresVerification = true` (the host WebView solver
 * owns that path; see the guest README). The areascans fixtures are
 * therefore captured-style samples labelled as such in each file.
 *
 * Known structural divergence asserted as such below (host-side, not
 * a guest bug): `getPopularManga` on the WASM adapter is the home
 * entry's featured list (freeze §1.5/ScriptScraper shape), asserted
 * structurally against the guest's own home featured.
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
        // Page 1 is the bare /browse/ listing (the site ignores a
        // `&page=N` query param — live-proven 2026-12-19); page 2+
        // live at /browse/page/<n>/.
        "$base/browse/?m_orderby=update" to fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?m_orderby=views" to fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/?m_orderby=update&genre[]=%D8%A3%D9%83%D8%B4%D9%86" to
            fixtureBytes("areascans_browse_sample.html"),
        "$base/browse/page/2/?m_orderby=update" to fixtureBytes("areascans_browse_sample.html"),
        "$base/manga/$detailSlug/" to fixtureBytes("areascans_detail_sample.html"),
        chapterUrl to fixtureBytes(chapterFixture),
        ajaxUrl to fixtureBytes(postFixture),
        "$base/?s=blade" to fixtureBytes(searchPageFixture),
        "$base/wp-admin/admin-ajax.php?action=ts_ac_do_search&ts_ac_query=blade" to
            fixtureBytes("areascans_search_ajax_sample.json")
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

    // ─── entry-by-entry guest golden assertions ─────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals("Trauma Center: Golden Hour", actual.featured.first().title)
        assertTrue(
            "buyer cover must come from data-src (preferredImageUrl wins)",
            actual.featured.first().coverUrl.endsWith("/cover.webp")
        )
        assertTrue("guest home latest is intentionally empty", actual.latestChapters.isEmpty())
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
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured
        // (structural adapter contract, guest-side).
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

        assertEquals("Trauma Center: Golden Hour", actual.title)
        // Colliding data-ch rows (two chapter-119 URLs) both survive.
        assertEquals(2, actual.chapters.size)
        assertEquals(119f, actual.chapters.first().number)
    }

    @Test
    fun pagesPostParity() = runBlocking {
        // Strategy 1: the guest issues the WordPress AJAX POST (method,
        // form body, headers) through mw_fetch and parses the
        // secure-chapter JSON (golden request shape pinned below).
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)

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

    }

    @Test
    fun pagesLockedChapterFails() = runBlocking {
        // status:"locked" — stop, never automate an unlock. The guest
        // surfaces it as a failure (freeze §1.4 trap mapping).
        val (wasm, _) = wasmScraper(bodies(postFixture = "areascans_secure_locked_sample.json"))
        val actual = wasm.getChapterPages(chapterUrl)

        assertTrue("guest locked chapter must fail, got $actual", actual.isFailure)
    }

    @Test
    fun pagesHtmlStrategyParity() = runBlocking {
        // AJAX success=false falls through to the reader-HTML strategy.
        val (wasm, _) = wasmScraper(bodies(postFixture = "areascans_secure_failure_sample.json"))
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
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
        val (wasm, _) = wasmScraper(map)
        val actual = wasm.getChapterPages(tsChapter).getOrThrow()

        assertEquals(2, actual.size)
    }

    @Test
    fun searchParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("blade", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertEquals("search-blade", actual.first().slug)
        assertEquals("Search Blade", actual.first().title)
    }

    @Test
    fun searchAjaxFallbackParity() = runBlocking {
        // WP search page yields no cards -> ts_ac_do_search GET fallback.
        val (wasm, fetcher) = wasmScraper(bodies(searchPageFixture = "areascans_search_empty_sample.html"))
        val actual = wasm.searchManga("blade", 1).getOrThrow()

        assertTrue("ajax fallback results must be non-empty", actual.isNotEmpty())
        assertTrue(
            "guest never fetched the AJAX search URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any {
                it.url == "$base/wp-admin/admin-ajax.php?action=ts_ac_do_search&ts_ac_query=blade"
            }
        )
        assertEquals("ajax-blade", actual.first().slug)
        assertEquals("Ajax Blade", actual.first().title)
    }

    @Test
    fun browseParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()

        assertTrue("browse results must be non-empty", actual.isNotEmpty())
        assertEquals("trauma-center-golden-hour", actual.first().slug)
    }

    @Test
    fun browsePage2UsesPathPagination() = runBlocking {
        // Live-proven 2026-12-19: `&page=2` on /browse/ returns page
        // 1's listing unchanged; /browse/page/2/ serves page 2. The
        // guest must fetch the path form (fetcher stubbed by URL —
        // the query form would miss the stub and parse empty).
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 2, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(
            "guest never fetched the page-2 path URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/browse/page/2/?m_orderby=update" }
        )
        assertTrue("page-2 browse results must be non-empty", actual.isNotEmpty())
        assertEquals("trauma-center-golden-hour", actual.first().slug)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaByGenre("أكشن", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals("trauma-center-golden-hour", actual.first().slug)
    }

    @Test
    fun genresParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getGenres().getOrThrow()

        // Length-only filter (2..20, distinct): فريق العمل legitimately
        // appears here (the contains("فريق") exclusion was a DETAIL-only
        // rule in the deleted builtin, preserved guest-side).
        assertEquals(listOf("رومانسي", "أكشن", "فريق العمل", "دراما"), actual)
    }
}
