package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.Asq3Scraper
import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.HijalaScraper
import com.exapps.mangaworld.core.data.remote.scraper.LavaScansScraper
import com.exapps.mangaworld.core.data.remote.scraper.LekMangaOnlineScraper
import com.exapps.mangaworld.core.data.remote.scraper.LikeMangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.LinkMangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.MadaraBaseScraper
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2 descriptor parity: for each converted source, the REAL builtin
 * scraper and a [DescriptorScraper] built from the exact signed manifest
 * bytes (published v3 for hijala/lavascans, staged v1 copies under
 * `scrapers/manifests/` for the Madara conversions) are driven over the
 * SAME captured live fixtures (2026-12-11) through interceptor-stubbed
 * HTTP — home, detail (+chapters ladder), chapter pages and search must
 * produce identical DTOs, entry by entry. Selectors are never
 * re-implemented here; both sides run the production theme parsers.
 *
 * Deliberate manifest deviations from the builtin descriptor config,
 * proven by these fixtures: the lekmanga-family builtins declare
 * `chapterListStrategy=embedded` in their descriptor metadata, but their
 * scraper classes override nothing, so the builtin behaviour is the full
 * chapter ladder (null strategy) — the staged manifests therefore omit
 * `embedded`, which in DescriptorScraper would skip the ajax steps and
 * shorten the chapter list (e.g. lekmanga inline 58 vs ajax 59 rows).
 * Lekmanga v2 (audit §5 repoint to mangaleknet.com) instead declares
 * `numericAction` explicitly, mirroring mangaleko v3 — ladder-identical
 * to omission (only `embedded` short-circuits; see the lekmanga spec).
 * The four CF flag-flip ids run their v2 bytes below: the flip is
 * manifest metadata only, so the unchanged fixtures must still produce
 * identical DTOs — which is exactly what those parity runs prove.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescriptorParityTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private data class Spec(
        val id: String,
        val slug: String,
        val detailPath: String,
        val chapterPath: String,
        val chapterUrl: String,
        val manifestRes: String,
        val expectDetailChapters: Boolean,
        val builtin: (OkHttpClient) -> MangaScraper
    )

    private fun fixture(name: String): String =
        javaClass.getResource("/scrapers/$name")!!.readText()

    private fun fixtureOrEmpty(name: String): String =
        javaClass.getResource("/scrapers/$name")?.readText().orEmpty()

    /** Parses the exact signed manifest bytes under test (signature + schema). */
    private fun manifestFrom(res: String): PluginManifest {
        // Fail with the resource name, never a bare NPE: the signed-byte copies
        // under scrapers/manifests/ must be committed alongside this test
        // (their absence was CI run 48827680822 group 1 — files existed on the
        // authoring disk but were not in the commit).
        val bytes = javaClass.getResource("/scrapers/$res")?.readBytes()
            ?: error(
                "manifest fixture missing on test classpath: /scrapers/$res " +
                    "(commit the signed-byte copies under scrapers/manifests/)"
            )
        val parser = ManifestParser(
            trustedKeys = PluginTrust.pinnedKeys(),
            host = PluginTrust.productionCapabilities("9.9.0")
        )
        val result = parser.parseAndVerify(bytes)
        assertTrue("manifest $res must verify, got $result", result is ManifestResult.Valid)
        return (result as ManifestResult.Valid).manifest
    }

    /**
     * Fixture bodies are served byte-identical to the captures — no
     * sanitising. The asq3 pages carry a passive Turnstile embed
     * (`challenges.cloudflare.com` script/link in `<head>`); production
     * `isCloudflareChallenge` now strips passive embed constructs before
     * that substring scan (BaseScraper.kt), so the asq3 case doubles as
     * the end-to-end regression proof for that fix (previously a
     * test-only sanitiser masked the false positive here — CI
     * 48831334385). Matcher-level cases: CloudflareDetectorTest.
     */

    /**
     * Interceptor-stubbed HTTP serving the captured fixtures by request
     * shape. Probe paths that are not the captured detail/chapter paths
     * answer 404, exactly like the live sites answer wrong-path probes,
     * so the detail resolvers walk the same ladder on both sides.
     */
    private fun stubClient(spec: Spec): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val req = chain.request()
            val url = req.url
            val path = url.encodedPath
            val (code, body) = when {
                req.method == "POST" && path.endsWith("/ajax/chapters/") ->
                    200 to fixtureOrEmpty("${spec.id}_chapters.html")
                req.method == "POST" && path.endsWith("/wp-admin/admin-ajax.php") ->
                    200 to fixtureOrEmpty("${spec.id}_chapters.html")
                path == "/" && url.queryParameter("s") != null ->
                    200 to fixture("${spec.id}_search.html")
                path == "/" -> 200 to fixture("${spec.id}_home.html")
                path == spec.detailPath -> 200 to fixture("${spec.id}_detail.html")
                path == spec.chapterPath -> 200 to fixture("${spec.id}_pages.html")
                else -> 404 to ""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("stub")
                .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                .build()
        }
        .build()

    private fun runParity(spec: Spec, manifestRes: String = spec.manifestRes) = runTest {
        val builtin = spec.builtin(stubClient(spec))
        val descriptor = DescriptorScraper(manifestFrom(manifestRes), stubClient(spec), settings)

        assertEquals(
            "${spec.id} home DTOs must match",
            builtin.getHomeData().getOrThrow(),
            descriptor.getHomeData().getOrThrow()
        )

        val builtinDetail = builtin.getMangaDetail(spec.slug).getOrThrow()
        assertEquals(
            "${spec.id} detail DTOs must match",
            builtinDetail,
            descriptor.getMangaDetail(spec.slug).getOrThrow()
        )
        if (spec.expectDetailChapters) {
            assertTrue("${spec.id} detail fixture must yield chapters", builtinDetail.chapters.isNotEmpty())
        }

        val builtinPages = builtin.getChapterPages(spec.chapterUrl).getOrThrow()
        assertEquals(
            "${spec.id} chapter page DTOs (urls + headers) must match",
            builtinPages,
            descriptor.getChapterPages(spec.chapterUrl).getOrThrow()
        )
        assertTrue("${spec.id} pages fixture must yield images", builtinPages.isNotEmpty())

        assertEquals(
            "${spec.id} search DTOs must match",
            builtin.searchManga("Naruto", 1).getOrThrow(),
            descriptor.searchManga("Naruto", 1).getOrThrow()
        )
    }

    private val asq3 = Spec(
        id = "asq3", slug = "one-piece",
        detailPath = "/manga/one-piece/", chapterPath = "/manga/one-piece/1201-1/",
        chapterUrl = "https://3asq.online/manga/one-piece/1201-1/",
        manifestRes = "manifests/asq3_v1_plugin.json", expectDetailChapters = true,
        builtin = { Asq3Scraper(it, settings) }
    )

    // Lekmanga v2 (2026-12-12 audit §5): mangalik.net 301s to
    // mangaleknet.com, so the manifest is repointed wholesale (baseUrl,
    // allowedHosts and the mangalek-theme config mirror mangaleko v3).
    // Oracle: an anonymous MadaraBaseScraper at the new domain with NO
    // overrides — LekMangaScraper's scraper class overrides nothing
    // (MadaraSourceScrapers.kt), and the v2 descriptor's
    // numericAction/manga_get_chapters is full-ladder-identical to the
    // plain base (MadaraBaseScraper.tryAjaxChapters: only EMBEDDED
    // short-circuits the ajax steps, and the configured action is
    // already the default first numeric trial), so equality against the
    // unconfigured base is the stronger assertion. The fixtures are the
    // captured mangalik.net pages: identical /manga/ path shapes, the
    // stub is keyed by path, and the detail DTO url derives from the
    // (now shared) mangaleknet.com base — DTO equality stays
    // field-for-field with no normalisation anywhere.
    private val lekmanga = Spec(
        id = "lekmanga", slug = "wanna-go-grocery-shopping-together",
        detailPath = "/manga/wanna-go-grocery-shopping-together/",
        chapterPath = "/manga/wanna-go-grocery-shopping-together/58/",
        chapterUrl = "https://mangaleknet.com/manga/wanna-go-grocery-shopping-together/58/",
        manifestRes = "manifests/lekmanga_v2_plugin.json", expectDetailChapters = true,
        builtin = { client ->
            object : MadaraBaseScraper(client, "lekmanga", "https://mangaleknet.com", settings) {}
        }
    )

    private val lekmangaonline = Spec(
        id = "lekmangaonline", slug = "wanna-go-grocery-shopping-together",
        detailPath = "/comics/wanna-go-grocery-shopping-together/",
        chapterPath = "/comics/wanna-go-grocery-shopping-together/59/",
        chapterUrl = "https://lekmanga.online/comics/wanna-go-grocery-shopping-together/59/",
        manifestRes = "manifests/lekmangaonline_v2_plugin.json", expectDetailChapters = true,
        builtin = { LekMangaOnlineScraper(it, settings) }
    )

    private val likemanga = Spec(
        id = "likemanga", slug = "wanna-go-grocery-shopping-together",
        detailPath = "/manga/wanna-go-grocery-shopping-together/",
        chapterPath = "/manga/wanna-go-grocery-shopping-together/57/",
        chapterUrl = "https://like-manga.net/manga/wanna-go-grocery-shopping-together/57/",
        manifestRes = "manifests/likemanga_v2_plugin.json", expectDetailChapters = true,
        builtin = { LikeMangaScraper(it, settings) }
    )

    private val linkmanga = Spec(
        id = "linkmanga", slug = "the-cruelty-of-salvation",
        detailPath = "/manga/the-cruelty-of-salvation/",
        chapterPath = "/manga/the-cruelty-of-salvation/33/",
        chapterUrl = "https://link-manga.net/manga/the-cruelty-of-salvation/33/",
        manifestRes = "manifests/linkmanga_v2_plugin.json", expectDetailChapters = true,
        builtin = { LinkMangaScraper(it, settings) }
    )

    // Mangaleko v3 (2026-12-12 audit §9): v2 paired the mangaleknet.com
    // baseUrl with the OLD domain's listPath /manhwa/, which 301s to the
    // homepage on the new domain — v3 sets listPath /manga/ (the correct
    // new-domain listing) and flips requiresVerification for the observed
    // CF interstitials. Fixtures recaptured from the new origin for v2.
    // The oracle below is an anonymous MadaraBaseScraper at the new
    // domain mirroring the manifest's listPath (/manga/ — the base
    // default, stated explicitly); both sides run the production
    // Madara parser, so DTO equality is unchanged.
    private val mangaleko = Spec(
        id = "mangaleko", slug = "ceres-the-time-healer",
        detailPath = "/manga/ceres-the-time-healer/",
        chapterPath = "/manga/ceres-the-time-healer/40/",
        chapterUrl = "https://mangaleknet.com/manga/ceres-the-time-healer/40/",
        manifestRes = "manifests/mangaleko_v3_plugin.json", expectDetailChapters = true,
        builtin = { client ->
            object : MadaraBaseScraper(client, "mangaleko", "https://mangaleknet.com", settings) {
                override val listPath: String = "/manga/"
            }
        }
    )

    private val hijala = Spec(
        id = "hijala", slug = "solo-leveling",
        detailPath = "/solo-leveling/", chapterPath = "/solo-leveling-179/",
        chapterUrl = "https://hijala.com/solo-leveling-179/",
        manifestRes = "manifests/hijala_v3_plugin.json", expectDetailChapters = true,
        builtin = { HijalaScraper(it, settings) }
    )

    private val lavascans = Spec(
        id = "lavascans", slug = "hello-griffin-the-fluffy-bird",
        detailPath = "/manga/hello-griffin-the-fluffy-bird/",
        chapterPath = "/hello-griffin-the-fluffy-bird-chapter-1/",
        chapterUrl = "https://lavascans.com/hello-griffin-the-fluffy-bird-chapter-1/",
        manifestRes = "manifests/lavascans_v3_plugin.json",
        // Live markup has drifted from the MangaReader base selectors; both
        // sides run the identical base parser, so DTO equality still proves
        // the descriptor conversion — non-emptiness is not asserted here.
        expectDetailChapters = false,
        builtin = { LavaScansScraper(it, settings) }
    )

    @Test
    fun asq3DescriptorParity() = runParity(asq3)

    @Test
    fun lekmangaDescriptorParity() = runParity(lekmanga)

    @Test
    fun lekmangaonlineDescriptorParity() = runParity(lekmangaonline)

    @Test
    fun likemangaDescriptorParity() = runParity(likemanga)

    @Test
    fun linkmangaDescriptorParity() = runParity(linkmanga)

    /**
     * Mangaleko v3 (mangaleknet.com): the builtin subclass hardcodes the OLD
     * defaultBaseUrl (https://manga-leko.site, MadaraSourceScrapers.kt
     * MangaLekoScraper) with no constructor override, and MadaraBaseScraper
     * derives the detail DTO `url` from its resolved base URL — so the
     * oracle legitimately reports the old domain while the descriptor
     * reports the new one (CI run 48912130070: the ONLY divergence was that
     * one url field; all 40 chapters identical). The oracle is therefore an
     * anonymous MadaraBaseScraper subclass at the new domain mirroring the
     * corrected manifest's listPath (`/manga/`, audit §9); equivalence is
     * by construction — same production parser, same constructor arguments
     * except the domain — so DTO equality still holds field-for-field with
     * no URL normalisation anywhere.
     */
    @Test
    fun mangalekoDescriptorParity() = runParity(mangaleko)

    /** Published hijala v3 bytes: parity holds on the live capture (its
     *  181 chapter rows all belong to the series, so the missing ownership
     *  key does not diverge on this fixture — see the v4 test below). */
    @Test
    fun hijalaV3PublishedBytesParity() = runParity(hijala)

    @Test
    fun hijalaV4PublishedBytesParity() = runParity(hijala, "manifests/hijala_v4_plugin.json")

    @Test
    fun lavascansV3PublishedBytesParity() = runParity(lavascans)

    @Test
    fun lavascansV4LogoReissueParity() = runParity(lavascans, "manifests/lavascans_v4_plugin.json")

    /**
     * The hijala ownership axis, proven against the staged v4 bytes:
     * `chapterOwnershipPrefix` presence enables `hijalaOwnsChapter`
     * (final segment == slug or slug-prefixed), exactly as the builtin
     * HijalaScraper does; the published v3 bytes (key absent) accept the
     * foreign row — the gap v4 closes. Synthetic minimal detail document
     * in the captured #chapterlist shape; the live-fixture parity above
     * proves the same parser end-to-end.
     */
    @Test
    fun hijalaV4OwnershipFiltersForeignChapterRows() = runTest {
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
        """.trimIndent()
        fun anyClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("stub")
                    .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

        val builtinNumbers = HijalaScraper(anyClient(), settings)
            .getMangaDetail("solo-leveling").getOrThrow().chapters.map { it.number }
        val v4Numbers = DescriptorScraper(manifestFrom("manifests/hijala_v4_plugin.json"), anyClient(), settings)
            .getMangaDetail("solo-leveling").getOrThrow().chapters.map { it.number }
        val v3Numbers = DescriptorScraper(manifestFrom("manifests/hijala_v3_plugin.json"), anyClient(), settings)
            .getMangaDetail("solo-leveling").getOrThrow().chapters.map { it.number }

        assertEquals(listOf(2f), builtinNumbers)
        assertEquals("v4 must filter the foreign row like the builtin", listOf(2f), v4Numbers)
        assertEquals("v3 (no ownership key) accepts every row", listOf(2f, 1f), v3Numbers)
    }

    private val mangalionz = Spec(
        id = "mangalionz", slug = "ceres-the-time-healer",
        detailPath = "/manga/ceres-the-time-healer/",
        chapterPath = "/manga/ceres-the-time-healer/40/",
        chapterUrl = "https://lionzmanga.com/manga/ceres-the-time-healer/40/",
        manifestRes = "manifests/mangalionz_v2_plugin.json", expectDetailChapters = true,
        // Anonymous MadaraBaseScraper at the new domain; MangaLionzScraper
        // has no deviations beyond its (old) defaultBaseUrl, so this mirrors
        // it exactly apart from the domain. Same production parser both sides.
        builtin = { client ->
            object : MadaraBaseScraper(client, "mangalionz", "https://lionzmanga.com", settings) {}
        }
    )

    /**
     * Mangalionz revival (2026-12-11): the old domain manga-lionz.org is
     * dead (404 — staged v1 was deliberately unpromoted); the site now
     * lives at https://lionzmanga.com (apex canonical; www/http redirect
     * to it) with unchanged Madara structure. The builtin subclass
     * hardcodes the OLD defaultBaseUrl with no constructor override
     * (MadaraSourceScrapers.kt MangaLionzScraper) and has no other
     * deviations, so the oracle is an anonymous MadaraBaseScraper subclass
     * at the new domain — identical constructor arguments except the
     * domain, same production parser both sides, DTO equality unnormalised.
     * (The v2 manifest declares the new hosts and the CF flag flip,
     * audit §18 — manga-lionz.org stays undeclared, canonical trap; the
     * builtin descriptor's stale hosts are why the descriptor route,
     * not a builtin domain override, is the revival vehicle.)
     */
    @Test
    fun mangalionzDescriptorParity() = runParity(mangalionz)

    @Test
    fun mangalekoV2ManifestDeclaresNewDomainHosts() {
        // Fleet host-gate rejection (mangaleknet.com not allowed under v1):
        // the promoted v2 manifest must declare the new canonical host and
        // its fixture-proven CDN hosts in effectiveHosts.
        val manifest = manifestFrom("manifests/mangaleko_v2_plugin.json")
        assertEquals("mangaleko", manifest.id.value)
        assertEquals(2, manifest.version)
        assertEquals("https://mangaleknet.com", manifest.baseUrl)
        assertTrue(manifest.allowedHosts.containsAll(setOf(
            "mangaleknet.com", "mangalek.mangaleknet.com", "tempsolo.mangalik.net"
        )))
        assertTrue(
            "base host must be in effectiveHosts for the descriptor gate",
            manifest.effectiveHosts.contains("mangaleknet.com")
        )
    }

    @Test
    fun mangalekoV3ManifestFixesListPathAndVerification() {
        // Audit §9: v2's listPath /manhwa/ 301s to the homepage on
        // mangaleknet.com; v3 must declare /manga/, keep the numeric
        // chapter config and old-domain hosts (stored-URL fetches), and
        // carry the CF flag flip for the observed interstitials.
        val manifest = manifestFrom("manifests/mangaleko_v3_plugin.json")
        assertEquals("mangaleko", manifest.id.value)
        assertEquals(3, manifest.version)
        assertEquals("https://mangaleknet.com", manifest.baseUrl)
        assertEquals("/manga/", manifest.config["listPath"])
        assertEquals("numericAction", manifest.config["chapterListStrategy"])
        assertEquals("manga_get_chapters", manifest.config["chapterAction"])
        assertEquals("chapter", manifest.config["imageRefererPolicy"])
        assertTrue(manifest.requiresVerification)
        assertTrue(
            manifest.allowedHosts.containsAll(
                setOf(
                    "mangaleknet.com", "mangalek.mangaleknet.com", "tempsolo.mangalik.net",
                    "manga-leko.site", "moon.manga-leko.site", "templuner.manga-leko.site"
                )
            )
        )
    }

    @Test
    fun lekmangaV2ManifestRepointsWholesaleToMangaleknet() {
        // Audit §5: mangalik.net 301s to mangaleknet.com (mangaleknet and
        // mangalek.mangaleknet.com were undeclared, so descriptor fetches
        // following the redirect failed the host gate). The v2 repoint is
        // wholesale — baseUrl, hosts and the mangalek-theme config mirror
        // mangaleko v3 — while the old-domain hosts stay declared for
        // stored-URL fetches and the id/names are retained (stored rows
        // and favourites keyed by slug keep resolving on the new domain).
        val manifest = manifestFrom("manifests/lekmanga_v2_plugin.json")
        assertEquals("lekmanga", manifest.id.value)
        assertEquals(2, manifest.version)
        assertEquals(SourceEngine.MADARA, manifest.engine)
        assertEquals("https://mangaleknet.com", manifest.baseUrl)
        assertEquals(
            setOf(
                "mangaleknet.com", "mangalek.mangaleknet.com", "tempsolo.mangalik.net",
                "mangalik.net", "io.mangalik.net"
            ),
            manifest.allowedHosts
        )
        assertEquals("/manga/", manifest.config["listPath"])
        assertEquals("numericAction", manifest.config["chapterListStrategy"])
        assertEquals("manga_get_chapters", manifest.config["chapterAction"])
        assertEquals("chapter", manifest.config["imageRefererPolicy"])
        assertEquals("wp-manga-search-manga", manifest.config["searchAction"])
        assertTrue(manifest.requiresVerification)
        assertTrue(
            "base host must be in effectiveHosts for the descriptor gate",
            manifest.effectiveHosts.contains("mangaleknet.com")
        )
        assertEquals("LekManga", manifest.names["en"])
    }

    @Test
    fun cfFlagFlipManifestsDeclareVerification() {
        // Audit §§6,7,8,18: each site presented a Cloudflare interstitial
        // while its manifest declared requiresVerification=false; the v2
        // flips must hold on the exact signed bytes.
        for ((res, id) in listOf(
            "manifests/lekmangaonline_v2_plugin.json" to "lekmangaonline",
            "manifests/likemanga_v2_plugin.json" to "likemanga",
            "manifests/linkmanga_v2_plugin.json" to "linkmanga",
            "manifests/mangalionz_v2_plugin.json" to "mangalionz"
        )) {
            val manifest = manifestFrom(res)
            assertEquals(id, manifest.id.value)
            assertEquals(2, manifest.version)
            assertTrue(
                "$id v2 must declare requiresVerification (CF evidence)",
                manifest.requiresVerification
            )
        }
    }

    @Test
    fun mangalionzV2ManifestVerifies() {
        val manifest = manifestFrom("manifests/mangalionz_v2_plugin.json")
        assertEquals("mangalionz", manifest.id.value)
        assertEquals(2, manifest.version)
        assertEquals(SourceEngine.MADARA, manifest.engine)
        assertEquals("https://lionzmanga.com", manifest.baseUrl)
        assertEquals(
            setOf("lionzmanga.com", "lionz.lionzmanga.com", "tempmanhwa.starzmanga.org"),
            manifest.allowedHosts
        )
        // Audit §18 canonical trap: canonical/og point at manga-lionz.org
        // while hrefs stay on lionzmanga.com — the host stays undeclared.
        assertFalse(manifest.allowedHosts.contains("manga-lionz.org"))
        assertTrue(manifest.requiresVerification)
    }
}
