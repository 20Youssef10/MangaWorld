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
 * Wave 3 completion — starz Rust/WASM guest golden suite.
 * (Wave 2 verdict B: not descriptor-convertible; the deleted
 * builtin overrode every entry point.)
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Its DTOs were CI-proven equal to the
 * guest's on these fixtures, so parity became fixture-pinned
 * goldens (home featured/latest first entries, detail title and
 * merged chapter count/first number, AJAX POST probe, page hosts
 * and Referer, search/browse first slugs, exact synthetic genres).
 *
 * WASM guest: [WasmScraper] over the real [WasmRunner] + bridge and
 * the Rust guest binary in test resources (`/wasm/starz/source.wasm`;
 * canonical source at `dashboard/plugins/_incoming/starz/src/` — see
 * its README.md. This test loads the `.wasm` only, never any `.rs`).
 *
 * Fixtures are LIVE captures dated 2026-12-11 (`starz_*_live.html`):
 * the site 301s starzmanga.com -> starzmanga.org, covers come from
 * starz.starzmanga.org and chapter pages from
 * tempmanhwa.starzmanga.org (hence those hosts in the test manifest).
 * The detail AJAX primary POST is served the captured live fragment.
 *
 * Known structural divergence asserted as such: `getPopularManga`
 * on the WASM adapter is the home entry's featured list (freeze
 * §1.5/ScriptScraper shape), asserted structurally guest-side.
 * Genres on the live /manga/ capture are empty (no genre markup
 * live), so the non-empty genres case runs the captured-style
 * sample.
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

    // ─── entry-by-entry guest golden assertions ─────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals(slug, actual.featured.first().slug)
        assertTrue("home latest must be non-empty", actual.latestChapters.isNotEmpty())
        assertEquals(slug, actual.latestChapters.first().mangaSlug)
        assertEquals(224f, actual.latestChapters.first().chapterNumber)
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
        val (wasm, fetcher) = wasmScraper(bodies())
        val actual = wasm.getMangaDetail(slug).getOrThrow()

        assertEquals("The Return Of The Crazy Demon", actual.title)
        assertTrue(
            "merged chapter list must be large, got ${actual.chapters.size}",
            actual.chapters.size > 200
        )
        assertEquals(224f, actual.chapters.first().number)
        // The guest must have probed the primary AJAX chapters POST
        // (empty form body).
        assertTrue(
            "guest never POSTed the primary chapters AJAX: ${fetcher.seen.map { it.method + " " + it.url }}",
            fetcher.seen.any {
                it.method == "POST" && it.url == "$base/manga/$slug/ajax/chapters/"
            }
        )
    }

    @Test
    fun pagesParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertTrue("chapter pages must be non-empty", actual.isNotEmpty())
        assertTrue(
            actual.all { it.url.startsWith("https://tempmanhwa.starzmanga.org/") }
        )
        assertEquals(chapterUrl, actual.first().headers["Referer"])
    }

    @Test
    fun searchParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.searchManga("demon", 1).getOrThrow()

        assertTrue("search results must be non-empty", actual.isNotEmpty())
        assertEquals("the-heavenly-demon-wrecks-the-tower", actual.first().slug)
    }

    @Test
    fun browseParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue("browse results must be non-empty", actual.isNotEmpty())
        assertEquals(slug, actual.first().slug)
    }

    @Test
    fun browsePopularityParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.POPULARITY
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals(slug, actual.first().slug)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val (wasm, _) = wasmScraper(bodies())
        val actual = wasm.getMangaByGenre("أكشن", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals(slug, actual.first().slug)
    }

    @Test
    fun genresParityLiveEmpty() = runBlocking {
        // The live /manga/ capture carries no genre-list markup, so
        // the guest returns empty here; see the synthetic case below.
        val (wasm, _) = wasmScraper(bodies())
        assertTrue(wasm.getGenres().getOrThrow().isEmpty())
    }

    @Test
    fun genresParitySynthetic() = runBlocking {
        // Pre-existing captured-style genre sample.
        val (wasm, _) = wasmScraper(bodies(genresFixture = "starz_genre_sample.html"))
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "رومانسي", "كوميدي"), actual)
    }
}
