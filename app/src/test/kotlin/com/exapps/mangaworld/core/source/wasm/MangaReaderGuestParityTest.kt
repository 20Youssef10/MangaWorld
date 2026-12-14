package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginConfigKeys
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.SortBy
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 generic MangaReader Rust guest golden suite: the
 * config-driven guest (identical source for hijala / lavascans /
 * stellarsaber) over the same captured fixtures as the retired
 * parity suite — home, detail (+chapters), chapter pages, search
 * and browse pinned entry-by-entry to fixture-derived goldens
 * (titles, covers, chapter counts/firsts, page counts/URLs,
 * first-card slugs). No selector is re-implemented in test code.
 *
 * Phase 8 deletion: the DescriptorScraper oracle was deleted with
 * the theme bases. Guest and oracle were CI-proven DTO-equal on
 * these fixtures (descriptor built from the exact signed published
 * manifests), so parity became goldens. Guest binaries are placed
 * at `app/src/test/resources/wasm/<id>/source.wasm` by CI
 * (`wasm-guest-build`); `guestBytes()` fails with a named
 * missing-resource error until placement. The ctx `config` plumbing
 * the guest reads — listPath / chapterOwnershipPrefix /
 * stellarFlavourReader — is carried in each spec's guest manifest.
 *
 * Stellarsaber flavour pages: the guest emits the `.bin` slots and
 * fetches NO key in this harness (keys never cross the bridge; the
 * app-side key-trigger hook needs a wired store/fetcher — covered
 * in WasmScraperTest). Pinned below: slot count/URLs + no POST.
 */
class MangaReaderGuestParityTest {

    private data class Spec(
        val id: String,
        val base: String,
        val slug: String,
        val detailPath: String,
        val chapterPath: String,
        val chapterUrl: String,
        val manifestRes: String,
        val listPath: String,
        val config: Map<String, String>,
        val allowedHosts: Set<String>,
        val names: Map<String, String>,
        val searchQuery: String,
        val flavour: Boolean = false,
    )

    private val hijala = Spec(
        id = "hijala", base = "https://hijala.com", slug = "solo-leveling",
        detailPath = "/solo-leveling/", chapterPath = "/solo-leveling-179/",
        chapterUrl = "https://hijala.com/solo-leveling-179/",
        manifestRes = "manifests/hijala_v4_plugin.json", listPath = "/manga/",
        config = mapOf(
            PluginConfigKeys.LIST_PATH to "/manga/",
            PluginConfigKeys.CHAPTER_OWNERSHIP_PREFIX to "slug"
        ),
        allowedHosts = setOf("hijala.com", "blogger.googleusercontent.com"),
        names = mapOf("ar" to "حجالة مانجا", "en" to "Hijala"),
        searchQuery = "Naruto"
    )

    private val lavascans = Spec(
        id = "lavascans", base = "https://lavascans.com",
        slug = "hello-griffin-the-fluffy-bird",
        detailPath = "/manga/hello-griffin-the-fluffy-bird/",
        chapterPath = "/hello-griffin-the-fluffy-bird-chapter-1/",
        chapterUrl = "https://lavascans.com/hello-griffin-the-fluffy-bird-chapter-1/",
        manifestRes = "manifests/lavascans_v4_plugin.json", listPath = "/browse-manga/",
        config = mapOf(PluginConfigKeys.LIST_PATH to "/browse-manga/"),
        allowedHosts = setOf("lavascans.com"),
        names = mapOf("ar" to "لاڤا سكانز", "en" to "LavaScans"),
        searchQuery = "Naruto"
    )

    private val stellarsaber = Spec(
        id = "stellarsaber", base = "https://stellarsaber.pro", slug = "kengan-ashura",
        detailPath = "/manga/kengan-ashura/",
        chapterPath = "/chapter/kengan-ashura-chapter-6-5/",
        chapterUrl = "https://stellarsaber.pro/chapter/kengan-ashura-chapter-6-5/",
        manifestRes = "manifests/stellarsaber_v1_plugin.json", listPath = "/manga/",
        config = mapOf(PluginConfigKeys.STELLAR_FLAVOUR_READER to "true"),
        allowedHosts = setOf("stellarsaber.pro", "cdn-stellarsaber.com"),
        names = mapOf("ar" to "StellarSaber", "en" to "StellarSaber"),
        searchQuery = "blue lock", flavour = true
    )

    private val specs = listOf(hijala, lavascans, stellarsaber)
    // ─── fixture-pinned goldens (from the captured fixtures via the deleted
    // oracle's selectors/axes; guest output was CI-proven equal) ─────────────

    private data class Golden(
        val homeFeaturedFirstSlug: String,
        val homeFeaturedFirstTitle: String,
        val homeLatestFirstSlug: String?,
        val homeLatestFirstChapter: Float?,
        val detailTitle: String,
        val detailCover: String,
        val chapterCount: Int,
        val firstChapterNumber: Float,
        val firstChapterUrl: String,
        val pageCount: Int,
        val firstPageUrl: String,
        val searchFirstSlug: String?,
        val searchFirstTitle: String?,
        val browseFirstSlug: String,
        // Full-metadata pass (browser-analysis 2026-12-14): hijala tsinfo
        // label rows + ratingValue from the captured detail fixture.
        val detailAuthor: String? = null,
        val detailArtist: String? = null,
        val detailRating: Float? = null
    )

    private val goldens = mapOf(
        "hijala" to Golden(
            homeFeaturedFirstSlug = "lookism",
            homeFeaturedFirstTitle = "Lookism",
            homeLatestFirstSlug = "lookism",
            homeLatestFirstChapter = 638f,
            detailTitle = "Solo Leveling",
            detailCover = "https://hijala.com/wp-content/uploads/2024/10/image.webp",
            chapterCount = 180,
            firstChapterNumber = 179f,
            firstChapterUrl = "https://hijala.com/solo-leveling-179/",
            pageCount = 34,
            firstPageUrl = "https://hijala.com/wp-content/uploads/manga/e505683f/image_0.jpg",
            searchFirstSlug = null,
            searchFirstTitle = null,
            browseFirstSlug = "lookism",
            detailAuthor = "تشوجونج 추공 (Chugong)",
            detailArtist = "GEE So-Lyung, Redice Studio",
            detailRating = 9.9f
        ),
        "lavascans" to Golden(
            homeFeaturedFirstSlug = "rise-of-the-god-slaying-master",
            homeFeaturedFirstTitle = "Rise of the God Slaying Master",
            homeLatestFirstSlug = null,
            homeLatestFirstChapter = null,
            detailTitle = "Hello, Griffin the Fluffy Bird!",
            detailCover = "https://lavascans.com/wp-content/uploads/2025/07/2025-07-22-08-48-00-1753217280729-789x1024.webp",
            chapterCount = 69,
            firstChapterNumber = 69f,
            firstChapterUrl = "https://lavascans.com/hello-griffin-the-fluffy-bird-chapter-69/",
            pageCount = 9,
            firstPageUrl = "https://lavascans.com/wp-content/uploads/manga/1d198ee1/00.jpg",
            searchFirstSlug = null,
            searchFirstTitle = null,
            browseFirstSlug = "rise-of-the-god-slaying-master"
        ),
        "stellarsaber" to Golden(
            homeFeaturedFirstSlug = "kengan-ashura",
            homeFeaturedFirstTitle = "Kengan Ashura",
            homeLatestFirstSlug = "kengan-ashura",
            homeLatestFirstChapter = 6.5f,
            detailTitle = "Kengan Ashura",
            detailCover = "https://cdn-stellarsaber.com/stellar-cdn/content/cover-kengan.webp",
            chapterCount = 3,
            firstChapterNumber = 6.5f,
            firstChapterUrl = "https://stellarsaber.pro/chapter/kengan-ashura-chapter-6-5/",
            pageCount = 3,
            firstPageUrl = "https://cdn-stellarsaber.com/stellar-cdn/pages/3544/page-001.bin",
            searchFirstSlug = "blue-lock",
            searchFirstTitle = "Blue Lock",
            browseFirstSlug = "kengan-ashura"
        )
    )


    // ─── fixture / guest plumbing ────────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    /** Exact-URL body map for the guest fetcher (only URLs the guest's
     *  entry shapes may request; detail probes off the real path stay
     *  unmapped so the fetcher answers empty, as a 404-shaped probe does
     *  after the shape check). */
    private fun guestBodies(spec: Spec): MutableMap<String, ByteArray> {
        val enc = URLEncoder.encode(spec.searchQuery, "UTF-8")
        return mutableMapOf(
            spec.base to fixtureBytes("${spec.id}_home.html"),
            spec.base + spec.detailPath to fixtureBytes("${spec.id}_detail.html"),
            spec.chapterUrl to fixtureBytes("${spec.id}_pages.html"),
            "${spec.base}/?s=$enc" to fixtureBytes("${spec.id}_search.html"),
            "${spec.base}${spec.listPath}?s=$enc" to fixtureBytes("${spec.id}_search.html"),
            "${spec.base}${spec.listPath}?order=update&page=1" to fixtureBytes("${spec.id}_home.html"),
            "${spec.base}${spec.listPath}?order=popular" to fixtureBytes("${spec.id}_home.html"),
            spec.base + spec.listPath to fixtureBytes("${spec.id}_home.html")
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun guestManifest(spec: Spec, wasmSha256: String) = PluginManifest(
        id = SourceId(spec.id),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-13T00:00:00Z",
        bridgeApi = null,
        names = spec.names,
        logo = "${spec.id}/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = spec.base,
        requiresVerification = true,
        enabledByDefault = true,
        requiresPermission = false,
        config = spec.config,
        apiPaths = emptyMap(),
        allowedHosts = spec.allowedHosts,
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(spec: Spec): ByteArray =
        javaClass.getResourceAsStream("/wasm/${spec.id}/source.wasm")
            ?.readBytes()
            ?: error(
                "${spec.id} guest wasm missing from test resources " +
                    "(expected-red until CI wasm-guest-build placement at " +
                    "/wasm/${spec.id}/source.wasm — see class KDoc)"
            )

    private fun wasmScraper(
        spec: Spec,
        bodies: MutableMap<String, ByteArray> = guestBodies(spec)
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies)
        val bytes = guestBytes(spec)
        val m = guestManifest(spec, sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = spec.id,
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    /** Surfaces the guest's mw_log checkpoints on failure (the bridge
     *  records only the freeze error code, so CI traps otherwise carry no
     *  location). Assertions/module behaviour are unchanged. */
    private suspend fun <T> withGuestLogs(spec: Spec, block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw AssertionError(
            "${spec.id} guest call failed; guest logs=${WasmTestSupport.logs.takeLast(30)}", e
        )
    }

    // ─── load gate ───────────────────────────────────────────────────────────

    @Test
    fun guestsPassRunnerLoadGate() {
        for (spec in specs) {
            val bytes = guestBytes(spec)
            assertTrue(
                "${spec.id} guest exceeds WASM_MAX_BYTES (${bytes.size} > ${WasmContract.WASM_MAX_BYTES})",
                bytes.size <= WasmContract.WASM_MAX_BYTES
            )
            val fetcher = WasmTestSupport.FakeWasmFetcher()
            val factory = WasmRunnerFactory(
                WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
                ChicoryGuestEngineFactory()
            )
            val m = guestManifest(spec, sha256Hex(bytes))
            val result = factory.create(m, bytes, sha256Hex(bytes))
            assertTrue("${spec.id}: expected load-gate success, got $result", result.isSuccess)
        }
    }

    // ─── entry-by-entry DTO parity ───────────────────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        for (spec in specs) {
            val g = goldens.getValue(spec.id)
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) { wasm.getHomeData().getOrThrow() }
            assertTrue("${spec.id} home featured must be non-empty", actual.featured.isNotEmpty())
            assertEquals("${spec.id} home featured first slug", g.homeFeaturedFirstSlug, actual.featured.first().slug)
            assertEquals("${spec.id} home featured first title", g.homeFeaturedFirstTitle, actual.featured.first().title)
            if (g.homeLatestFirstSlug == null) {
                assertTrue("${spec.id} home latest empty (fixture premise)", actual.latestChapters.isEmpty())
            } else {
                assertEquals("${spec.id} home latest first slug", g.homeLatestFirstSlug, actual.latestChapters.first().mangaSlug)
                assertEquals("${spec.id} home latest first chapter", g.homeLatestFirstChapter, actual.latestChapters.first().chapterNumber)
            }
        }
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured
        // (structural adapter contract, guest-side).
        for (spec in specs) {
            val (wasm, _) = wasmScraper(spec)
            assertEquals(
                "${spec.id} popular (adapter shape)",
                withGuestLogs(spec) { wasm.getHomeData().getOrThrow().featured },
                withGuestLogs(spec) { wasm.getPopularManga().getOrThrow() }
            )
        }
    }

    @Test
    fun detailParity() = runBlocking {
        for (spec in specs) {
            val g = goldens.getValue(spec.id)
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) { wasm.getMangaDetail(spec.slug).getOrThrow() }
            assertEquals("${spec.id} detail title", g.detailTitle, actual.title)
            assertEquals("${spec.id} detail cover", g.detailCover, actual.coverUrl)
            assertEquals("${spec.id} detail chapter count", g.chapterCount, actual.chapters.size)
            assertEquals("${spec.id} detail first chapter number", g.firstChapterNumber, actual.chapters.first().number)
            assertEquals("${spec.id} detail first chapter url", g.firstChapterUrl, actual.chapters.first().url)
            g.detailAuthor?.let {
                assertEquals("${spec.id} detail author (tsinfo label row)", it, actual.authorName)
            }
            g.detailArtist?.let {
                assertEquals("${spec.id} detail artist (tsinfo label row)", it, actual.artistName)
            }
            g.detailRating?.let {
                assertEquals("${spec.id} detail rating (ratingValue)", it, actual.rating)
            }
        }
    }

    @Test
    fun pagesParity() = runBlocking {
        for (spec in specs) {
            val g = goldens.getValue(spec.id)
            val (wasm, fetcher) = wasmScraper(spec)
            val actual = wasm.getChapterPages(spec.chapterUrl).getOrThrow()
            assertEquals("${spec.id} page count", g.pageCount, actual.size)
            assertEquals("${spec.id} first page url", g.firstPageUrl, actual.first().url)
            if (spec.flavour) {
                // Flavour slots emit with NO key fetch in this harness:
                // keys never cross the bridge (the app-side hook with a
                // wired store is covered in WasmScraperTest).
                assertTrue(actual.all { it.url.endsWith(".bin") })
                assertTrue(
                    "guest must never fetch the CDN key",
                    fetcher.seen.none { it.method == "POST" }
                )
            }
        }
    }

    @Test
    fun searchParity() = runBlocking {
        for (spec in specs) {
            val g = goldens.getValue(spec.id)
            val (wasm, _) = wasmScraper(spec)
            val actual = wasm.searchManga(spec.searchQuery, 1).getOrThrow()
            if (g.searchFirstSlug == null) {
                // Empty-search premises, parity-proven (guest==oracle at
                // 49119827227, both vacuous-empty there): the lavascans
                // capture carries no result cards, and the hijala capture
                // is a no-results page (.listupd "nothing found"; its
                // .serieslist sidebar links lack the /manga/ href the
                // P3 pattern requires), so neither engine yields cards.
                assertTrue("${spec.id} search empty (fixture premise)", actual.isEmpty())
            } else {
                assertTrue("${spec.id} search must be non-empty", actual.isNotEmpty())
                assertEquals("${spec.id} search first slug", g.searchFirstSlug, actual.first().slug)
                g.searchFirstTitle?.let { assertEquals("${spec.id} search first title", it, actual.first().title) }
            }
        }
    }

    @Test
    fun browseParity() = runBlocking {
        for (spec in specs) {
            val g = goldens.getValue(spec.id)
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) {
                wasm.browseManga(
                    page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
                ).getOrThrow()
            }
            assertTrue("${spec.id} browse must be non-empty", actual.isNotEmpty())
            assertEquals("${spec.id} browse first slug", g.browseFirstSlug, actual.first().slug)
        }
    }

    @Test
    fun genresParity() = runBlocking {
        for (spec in specs) {
            val (wasm, _) = wasmScraper(spec)
            val actual = wasm.getGenres().getOrThrow()
            // The listPath fixtures carry no genre-label markup under
            // the theme selector (verified premise), so the guest
            // list is empty on every spec.
            assertTrue("${spec.id} genres empty (fixture premise)", actual.isEmpty())
        }
    }

    /**
     * The hijala ownership axis through the guest: the same synthetic
     * detail document DescriptorParityTest uses for the v4 manifest —
     * the foreign row is filtered guest-side (config-enabled) exactly as
     * the descriptor filters it.
     */
    @Test
    fun hijalaOwnershipFiltersForeignChapterRows() = runBlocking {
        val body = """
            <html><head><title>Solo Leveling</title></head><body>
            <h1 class="entry-title">Solo Leveling</h1>
            <div class="manga-info"><div class="thumb"><img src="https://hijala.com/cover.jpg"></div></div>
            <div id="chapterlist"><ul>
            <li data-num="2"><div class="chbox"><div class="eph-num">
            <a href="https://hijala.com/solo-leveling-2/"><span class="chapternum">فصل 2</span></a>
            </div></div></li>
            <li data-num="1"><div class="chbox"><div class="eph-num">
            <a href="https://hijala.com/foreign-title-1/"><span class="chapternum">فصل 1</span></a>
            </div></div></li>
            </ul></div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val bodies = guestBodies(hijala)
        bodies["https://hijala.com/solo-leveling/"] = body
        bodies["https://hijala.com/manga/solo-leveling/"] = body
        val (wasm, _) = wasmScraper(hijala, bodies)
        val numbers = wasm.getMangaDetail("solo-leveling").getOrThrow().chapters.map { it.number }
        assertEquals("guest must filter the foreign row like hijalaOwnsChapter", listOf(2f), numbers)
    }

    /**
     * Hijala browse pagination (browser-analysis hijala.md site map +
     * 2026-12-14 closure): manifest listPath /manga/ is a Discord
     * redirector, not a listing; real pagination is WP root /page/<n>/.
     * List-family forms stay unmapped here (empty answers, as the bridge
     * refusal of the redirect hop produces); page 2 must come from the
     * root form with the page-2 fixture's own first card.
     */
    @Test
    fun hijalaBrowseUsesRootPagination() = runBlocking {
        val bodies = guestBodies(hijala)
        bodies["https://hijala.com/page/2/?order=update"] =
            fixtureBytes("hijala_page2_sample.html")
        val (wasm, fetcher) = wasmScraper(hijala, bodies)
        val actual = withGuestLogs(hijala) {
            wasm.browseManga(
                page = 2, genre = null, status = null, type = null, sortBy = SortBy.LATEST
            ).getOrThrow()
        }
        assertTrue(
            "guest must fetch the root /page/2/ form: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "https://hijala.com/page/2/?order=update" }
        )
        assertEquals("berserk", actual.first().slug)
    }

    /**
     * Lavascans browse pagination is ignored live (browser-analysis
     * lavascans.md closure 2026-12-14: ?page=2 renders page 1,
     * /browse-manga/page/2/ 301s to base). The guest must return empty
     * for page 2 instead of fabricating duplicate page-1 cards.
     */
    @Test
    fun lavascansBrowsePage2IgnoredReturnsEmpty() = runBlocking {
        val bodies = guestBodies(lavascans)
        bodies["https://lavascans.com/browse-manga/?order=update&page=2"] =
            fixtureBytes("lavascans_home.html")
        val (wasm, _) = wasmScraper(lavascans, bodies)
        val actual = withGuestLogs(lavascans) {
            wasm.browseManga(
                page = 2, genre = null, status = null, type = null, sortBy = SortBy.LATEST
            ).getOrThrow()
        }
        assertTrue("lavascans page 2 must not fabricate page-1 duplicates", actual.isEmpty())
    }

    /**
     * Coin-locked lavascans chapter (derived fixture, see
     * lavascans_locked_sample.html provenance): the guest emits the
     * {"locked":true} sentinel instead of empty pages. Until the host
     * locked-mapping lands (orchestrator follow-up), ScriptResultMapping
     * rejects the object shape, so the DTO result is a typed failure —
     * asserted here as the interim contract (update to
     * ChapterLockedException when the mapping lands).
     */
    @Test
    fun lavascansLockedChapterSurfacesFailureNotEmptyPages() = runBlocking {
        val lockedUrl = "https://lavascans.com/the-chosen-hunter-returns-to-the-top-chapter-20/"
        val bodies = guestBodies(lavascans)
        bodies[lockedUrl] = fixtureBytes("lavascans_locked_sample.html")
        val (wasm, fetcher) = wasmScraper(lavascans, bodies)
        val result = withGuestLogs(lavascans) { wasm.getChapterPages(lockedUrl) }
        assertTrue(
            "locked chapter must fetch its document: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == lockedUrl }
        )
        assertTrue(
            "locked chapter must fail typed, not return empty pages: $result",
            result.isFailure
        )
    }

    /**
     * Lavascans page ≥2 via the live load-more AJAX contract
     * (browser-analysis lavascans.md addendum 2026-12-14): POST
     * admin-ajax action=ts_homepage_load_more with page/genre/orderby
     * form keys returns the next HTML card batch. The guest must POST
     * page=2 and emit only that batch (descriptor-era page-n contract).
     */
    @Test
    fun lavascansBrowsePage2UsesLoadMorePost() = runBlocking {
        val bodies = guestBodies(lavascans)
        bodies["https://lavascans.com/wp-admin/admin-ajax.php"] =
            fixtureBytes("lavascans_loadmore_sample.html")
        val (wasm, fetcher) = wasmScraper(lavascans, bodies)
        val actual = withGuestLogs(lavascans) {
            wasm.browseManga(
                page = 2, genre = null, status = null, type = null, sortBy = SortBy.LATEST
            ).getOrThrow()
        }
        val post = fetcher.seen.singleOrNull { it.method == "POST" }
        assertTrue("guest must POST the load-more action: ${fetcher.seen.map { it.method + " " + it.url }}", post != null)
        val form = post!!.body!!.decodeToString()
        assertTrue("load-more form carries the action: $form", form.contains("action=ts_homepage_load_more"))
        assertTrue("load-more form carries page=2: $form", form.contains("page=2"))
        assertEquals("load-more-alpha", actual.first().slug)
    }

    /**
     * Stellarsaber populated-meta extraction (derived fixture, see
     * stellarsaber_meta_sample.html provenance): `.detail-meta`
     * label/value span pairs (المؤلف/الرسّام with shadda/الحالة) and
     * `.detail-genres` anchors surface as author/artist/status/genres;
     * FlavoUr chapter rows parse number/title/date from the
     * chapter-item__* spans.
     */
    @Test
    fun stellarsaberPopulatedMetaExtraction() = runBlocking {
        val bodies = guestBodies(stellarsaber)
        // NOTE: key must be the probe URL for the slug actually called
        // below (/manga/mahoutsukai-no-yoru/), NOT spec.detailPath
        // (/manga/kengan-ashura/) — an unmapped probe answers an empty
        // 200, the guest parses the substituted empty document, and
        // every field falls back (author null). Harness bug, fixed here.
        bodies["https://stellarsaber.pro/manga/mahoutsukai-no-yoru/"] =
            fixtureBytes("stellarsaber_meta_sample.html")
        val (wasm, _) = wasmScraper(stellarsaber, bodies)
        val actual = withGuestLogs(stellarsaber) {
            wasm.getMangaDetail("mahoutsukai-no-yoru").getOrThrow()
        }
        try {
            assertEquals("detail author (detail-meta pair)", "Koyama Hirokazu", actual.authorName)
            assertEquals("detail artist (detail-meta pair)", "Maki Keigo", actual.artistName)
            assertEquals("detail status (الحالة pair)", MangaStatus.ONGOING, actual.status)
            assertTrue("genres from /genre/ anchors: ${actual.genres}", actual.genres.contains("أكشن"))
            assertEquals(2, actual.chapters.size)
            assertEquals(2f, actual.chapters.first().number)
            assertEquals("الفصل 2: بداية", actual.chapters.first().title)
            assertEquals("منذ يومين", actual.chapters.first().dateText)
        } catch (e: AssertionError) {
            // Attach guest checkpoints even when the call itself succeeded
            // (withGuestLogs only wraps exceptions from the call).
            throw AssertionError("${e.message} [guest logs=${WasmTestSupport.logs.takeLast(30)}]", e)
        }
    }
}
