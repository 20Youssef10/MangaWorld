package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.ProComicScraper
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 — procomic Kotlin builtin -> Rust/WASM guest parity gate.
 *
 * Both engines run their REAL production paths against the SAME
 * captures (`/scrapers/procomic-*`, captured live 2026-12-11; JSON
 * trimmed to parser-used fields, HTML pages captured-style per their
 * header notes — live-drift evidence in the guest README):
 *
 * - builtin oracle: the real [ProComicScraper] over an OkHttp client
 *   whose interceptor serves fixture bytes per exact URL (throwing
 *   `IOException` for URLs in a per-test fail set to exercise the
 *   builtin's API-exception HTML fallbacks; cookies stubbed to none);
 * - WASM guest: [WasmScraper] over the real [WasmRunnerFactory] +
 *   bridge (`ChicoryGuestEngineFactory`) and the guest binary in test
 *   resources (`/wasm/procomic/source.wasm`, CI-built from
 *   `dashboard/plugins/_incoming/procomic/src/` — written, not run,
 *   until that binary exists).
 *
 * DTO equality mirrors `ManongaWasmTest`. Documented adapter
 * divergences pinned explicitly: popular projects home `featured`
 * (builtin fetches `sort=popular` separately), and by-genre routes
 * through browse (builtin uses a dedicated `genre=` endpoint).
 * Turnstile detection is guest-side (trap); the WebView solver stays
 * host-side — no solver test is possible or faked here.
 */
class ProComicWasmTest {

    private val base = "https://procomic.pro"
    private val slug = "all-my-abilities-are-forbidden-spells"
    private val chapterUrl = "$base/series/manhua/950/$slug/265858"

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private val homeApiUrl =
        "$base/api/public/series/search?status=approved&limit=20&page=1&sort=latest"
    private val searchApiUrl =
        "$base/api/public/series/search?status=approved&limit=18&page=1&search=abilities&sort=latest"
    private val browseApiUrl =
        "$base/api/public/series/search?status=approved&limit=18&page=1&sort=latest"
    private val browseGenreApiUrl =
        "$base/api/public/series/search?status=approved&limit=18&page=1&sort=latest" +
            "&search=${enc("أكشن")}"
    private val byGenreApiUrl =
        "$base/api/public/series/search?status=approved&limit=18&page=1" +
            "&genre=${enc("أكشن")}&sort=latest"
    private val genresApiUrl =
        "$base/api/public/series/search?status=approved&limit=1&page=1&sort=latest"
    private val detailLookupUrl =
        "$base/api/public/series/search?status=approved&limit=50&page=1&sort=latest" +
            "&search=${enc(slug.replace("-", " "))}"
    private val detailApiUrl = "$base/api/public/series/manhua/950/$slug"
    private val gridUrl = "$base/series"
    private val searchHtmlUrl = "$base/series?search=abilities&page=1"

    // ─── fixture plumbing ───────────────────────────────────────────────────

    private fun resourceBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")?.readBytes()
            ?: error("fixture missing from test resources: $name")

    private fun bodies(): MutableMap<String, ByteArray> = mutableMapOf(
        homeApiUrl to resourceBytes("procomic-series-search.json"),
        searchApiUrl to resourceBytes("procomic-series-search.json"),
        browseApiUrl to resourceBytes("procomic-series-search.json"),
        browseGenreApiUrl to resourceBytes("procomic-series-search.json"),
        byGenreApiUrl to resourceBytes("procomic-series-search.json"),
        genresApiUrl to resourceBytes("procomic-genres.json"),
        detailLookupUrl to resourceBytes("procomic-series-search.json"),
        detailApiUrl to resourceBytes("procomic-series-detail.json"),
        gridUrl to resourceBytes("procomic-series-grid.html"),
        searchHtmlUrl to resourceBytes("procomic-series-grid.html"),
        chapterUrl to resourceBytes("procomic-chapter-avif.html")
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("procomic"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T16:10:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "ProChan", "en" to "ProComic"),
        logo = "procomic/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        // Live v3 host set (audit section 11, 2026-12-12): the .im app
        // host serves covers+reader and cdn4 serves covers — the shared
        // validator confines page/cover URLs to this set, so the .im
        // scan fixture needs them declared here exactly as in the
        // signed live manifest.
        allowedHosts = setOf(
            "procomic.pro", "app.procomic.pro", "app.prochan.net",
            "app.procomic.net", "cdn2.procomic.pro",
            "app.procomic.im", "cdn4.procomic.pro", "img2.procomic.im"
        ),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/procomic/source.wasm")
            ?.readBytes()
            ?: error("procomic guest wasm missing from test resources (CI-built)")

    /** Per-test fetcher fake (pattern copied from `WasmTestSupport`). */
    private class FixtureFetcher(
        val bodies: MutableMap<String, ByteArray> = mutableMapOf(),
        val failUrls: Set<String> = emptySet()
    ) : WasmFetcher {
        data class Seen(val method: String, val url: String, val headers: Map<String, String>)

        val seen = mutableListOf<Seen>()

        override suspend fun fetch(
            method: String,
            url: String,
            body: ByteArray?,
            headers: Map<String, String>,
            maxBytes: Long,
            timeoutMs: Int,
            allowedHosts: Set<String>
        ): WasmFetcher.Response {
            seen += Seen(method, url, headers)
            if (url in failUrls) throw ScriptHttpException("fixture failure for $url")
            val bytes = bodies[url] ?: ByteArray(0)
            if (bytes.size > maxBytes) throw AssertionError("test double: budget bypassed")
            return WasmFetcher.Response(200, emptyMap(), bytes)
        }
    }

    private fun wasmScraper(
        bodies: MutableMap<String, ByteArray> = bodies(),
        failUrls: Set<String> = emptySet()
    ): Pair<WasmScraper, FixtureFetcher> {
        val fetcher = FixtureFetcher(bodies, failUrls)
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "procomic",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    /** Serves fixture bytes per exact URL; throws for fail-set URLs. */
    private class FixtureInterceptor(
        private val bodies: Map<String, String>,
        private val failUrls: Set<String> = emptySet()
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val url = request.url.toString()
            if (url in failUrls) throw IOException("fixture failure for $url")
            val text = bodies[url]
            val (code, body, media) = if (text == null) {
                Triple(404, "", "text/plain")
            } else {
                val m = if (text.trimStart().startsWith("<")) "text/html" else "application/json"
                Triple(200, text, m)
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Not Found")
                .body(body.toResponseBody(media.toMediaType()))
                .build()
        }
    }

    /** The builtin oracle: real scraper, fixture-answering client. */
    private fun builtinScraper(
        bodies: MutableMap<String, ByteArray> = bodies(),
        failUrls: Set<String> = emptySet()
    ): ProComicScraper {
        val textBodies = bodies.mapValues { String(it.value, Charsets.UTF_8) }
        val client = OkHttpClient.Builder()
            .addInterceptor(FixtureInterceptor(textBodies, failUrls))
            .build()
        val repo = mockk<SettingsRepository>(relaxed = true)
        // Explicit stub (AGENTS.md relaxed-mock trap): no solver cookies.
        every { repo.getCookies(any()) } returns flowOf<String?>(null)
        return ProComicScraper(client, repo)
    }

    // ─── load gate ───────────────────────────────────────────────────────────

    @Test
    fun guestPassesRunnerLoadGate() {
        val bytes = guestBytes()
        assertTrue(
            "guest exceeds WASM_MAX_BYTES (${bytes.size} > ${WasmContract.WASM_MAX_BYTES})",
            bytes.size <= WasmContract.WASM_MAX_BYTES
        )
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), FixtureFetcher(), WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val m = manifest(sha256Hex(bytes))
        val result = factory.create(m, bytes, sha256Hex(bytes))
        assertTrue("expected load-gate success, got $result", result.isSuccess)
    }

    // ─── entry-by-entry DTO parity against the REAL builtin ─────────────────

    @Test
    fun homeParity() = runBlocking {
        val expected = builtinScraper().getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals(slug, actual.featured.first().slug)
        assertEquals(2, actual.trending.size)
        assertTrue(actual.latestChapters.isEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun homeHtmlFallbackParity() = runBlocking {
        // Generic API exception -> builtin falls back to SSR grid HTML.
        val expected = builtinScraper(failUrls = setOf(homeApiUrl))
            .getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper(failUrls = setOf(homeApiUrl))
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(slug, actual.featured.first().slug)
        assertEquals("All My Abilities Are Forbidden Spells", actual.featured.first().title)
        assertEquals(expected, actual)
    }

    @Test
    fun popularAdapterParity() = runBlocking {
        // Adapter divergence (documented): wasm popular == home featured;
        // the builtin's own popular endpoint (sort=popular) is a separate
        // fetch the guest entry cannot express. Pin the projection.
        val builtinHome = builtinScraper().getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper()
        assertEquals(builtinHome.featured, wasm.getPopularManga().getOrThrow())
    }

    @Test
    fun detailParity() = runBlocking {
        val expected = builtinScraper().getMangaDetail(slug).getOrThrow()
        val (wasm, fetcher) = wasmScraper()
        val actual = wasm.getMangaDetail(slug).getOrThrow()

        assertTrue(
            "wasm guest never fetched the detail document: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == detailApiUrl }
        )
        assertEquals("All My Abilities Are Forbidden Spells", actual.title)
        assertEquals(3, actual.chapters.size)
        assertEquals(2f, actual.chapters.first().number)
        assertEquals("${slug}_265863_2.0", actual.chapters.first().id)
        assertTrue(actual.chapters.first().url.endsWith("/265863"))
        assertEquals(expected, actual)
    }

    @Test
    fun pagesApiParity() = runBlocking {
        // Captured-style detail variant carrying metadata.images (absent
        // live 2026-12-11): exercises the builtin's CDN-image path.
        val apiBodies = bodies().apply {
            this[detailApiUrl] = resourceBytes("procomic-series-detail-images.json")
        }
        val expected = builtinScraper(apiBodies).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(apiBodies)
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
        assertTrue(actual.all { it.url.startsWith("https://cdn2.procomic.pro/chapters/950/265858/") })
        assertEquals(chapterUrl, actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    @Test
    fun pagesHtmlAvifParity() = runBlocking {
        // Live-true detail (no images) -> HTML avif regex path.
        val expected = builtinScraper().getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
        // Apex chapter hosts 404 live (app.<apex> serves image/avif,
        // curl-verified 2026-12-12): bare-apex scan matches rewrite to
        // the app host in both engines, hence app.procomic.pro here.
        assertEquals(
            "https://app.procomic.pro/chapters/950/265858/p1/abc123-desktop.avif",
            actual[0].url
        )
        assertEquals(
            "https://app.procomic.pro/chapters/950/265858/p2/def456-desktop.avif",
            actual[1].url
        )
        assertEquals(expected, actual)
    }

    @Test
    fun pagesHtmlAvifImParity() = runBlocking {
        // 2026-12-12 scan-tier fix (audit section 11): reader pages serve
        // from the .im app host. Both engines must scan all three hosts
        // in document order, de-duplicated (fixture pins .im, .net, .im
        // schemeless, then a duplicate .im). The builtin oracle runs its
        // REAL regex over the same fixture — parity, not a re-implementation.
        val imBodies = bodies().apply {
            this[chapterUrl] = resourceBytes("procomic-chapter-avif-im.html")
        }
        val expected = builtinScraper(imBodies).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(imBodies)
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(3, actual.size)
        assertEquals(
            "https://app.procomic.im/chapters/898/255703/p1/abc123-desktop.avif",
            actual[0].url
        )
        assertEquals(
            "https://app.procomic.net/chapters/898/255703/p2/def456-desktop.avif",
            actual[1].url
        )
        assertEquals(
            "https://app.procomic.im/chapters/898/255703/p3/ghi789-desktop.avif",
            actual[2].url
        )
        assertEquals(expected, actual)
    }

    @Test
    fun homeEmptyApiBodyFallsBackToHtmlGrid() = runBlocking {
        // Deliberate guest divergence from the builtin home (which returns
        // an empty home on a null/empty API body): mirroring search/browse,
        // an empty-but-valid API body must not mask the DOM grid tier.
        // Guest-only pin (the builtin would return empty here by design).
        val emptyBodies = bodies().apply {
            this[homeApiUrl] = "{\"data\":[]}".toByteArray(Charsets.UTF_8)
        }
        val (wasm, _) = wasmScraper(emptyBodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(slug, actual.featured.first().slug)
        assertEquals("All My Abilities Are Forbidden Spells", actual.featured.first().title)
        assertEquals(2, actual.trending.size)
    }

    @Test
    fun pagesHtmlFallbackTriesArChapterRouteOnApiUrl404() = runBlocking {
        // Live drift (curl-verified 2026-12-12): the API-built
        // /series/{type}/{id}/{slug}/{id} chapter URL 404s (lands
        // /ar/series/…); only /ar/chapter/<slug>-<number>-<id> serves.
        // The guest must retry that route (derived from the matched
        // detail chapter) instead of trapping on the primary fetch.
        // Guest-only pin: the builtin has no such retry (its DTO parity
        // path is dead on the cutover train).
        val routeUrl = "$base/ar/chapter/$slug-1-265858"
        val routeBodies = bodies().apply {
            this[routeUrl] = resourceBytes("procomic-chapter-avif-im.html")
        }
        val (wasm, _) = wasmScraper(routeBodies, failUrls = setOf(chapterUrl))
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(3, actual.size)
        assertEquals(
            "https://app.procomic.im/chapters/898/255703/p1/abc123-desktop.avif",
            actual[0].url
        )
    }

    @Test
    fun homeNonHttpsCoverThumbnailsUpgradedToHttps() = runBlocking {
        // Fleet 9.9.2 device smoke: "coverUrl must be https" killed the
        // whole home at the shared validator. Serving-family covers
        // arriving http:// (row 1) or protocol-relative (row 2) must be
        // upgraded guest-side; the validator stays strict (pinned in
        // WasmScraperTest). Guest-only pin: the builtin DTO keeps the
        // raw thumbnail spelling, so DTO parity does not apply here.
        val searchJson = String(resourceBytes("procomic-series-search.json"), Charsets.UTF_8)
            .replace(
                "https://app.prochan.net/series-cards/950/originals/1796473381907-f2ug1z6x4lv.avif",
                "http://app.procomic.im/series-cards/950/originals/abc123.avif"
            )
            .replace(
                "https://app.prochan.net/series-cards/949/originals/1796471629483-bvm2ymmyndw.avif",
                "//app.procomic.net/series-cards/949/originals/def456.avif"
            )
        val coverBodies = bodies().apply {
            this[homeApiUrl] = searchJson.toByteArray(Charsets.UTF_8)
        }
        val (wasm, _) = wasmScraper(coverBodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(
            "https://app.procomic.im/series-cards/950/originals/abc123.avif",
            actual.featured.first().coverUrl
        )
        assertEquals(
            "https://app.procomic.net/series-cards/949/originals/def456.avif",
            actual.trending[1].coverUrl
        )
    }

    @Test
    fun pagesHtmlImgParity() = runBlocking {
        val imgBodies = bodies().apply {
            this[chapterUrl] = resourceBytes("procomic-chapter-img.html")
        }
        val expected = builtinScraper(imgBodies).getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper(imgBodies)
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, actual.size)
        assertTrue(actual[0].url.endsWith(".jpg"))
        assertTrue(actual[1].url.endsWith(".webp"))
        assertEquals(expected, actual)
    }

    @Test
    fun searchParity() = runBlocking {
        val expected = builtinScraper().searchManga("abilities", 1).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.searchManga("abilities", 1).getOrThrow()

        assertTrue(actual.any { it.slug == slug })
        assertEquals(expected, actual)
    }

    @Test
    fun searchHtmlFallbackParity() = runBlocking {
        val expected = builtinScraper(failUrls = setOf(searchApiUrl))
            .searchManga("abilities", 1).getOrThrow()
        val (wasm, _) = wasmScraper(failUrls = setOf(searchApiUrl))
        val actual = wasm.searchManga("abilities", 1).getOrThrow()

        assertEquals(2, actual.size)
        assertEquals(slug, actual.first().slug)
        assertEquals(expected, actual)
    }

    @Test
    fun browseParity() = runBlocking {
        val expected = builtinScraper()
            .browseManga(page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST)
            .getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals(expected, actual)
    }

    @Test
    fun browseGenreAndByGenreParity() = runBlocking {
        val expected = builtinScraper()
            .browseManga(page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST)
            .getOrThrow()
        val (wasm, fetcher) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        // Guest browse carries the genre as search= (builtin browse does too).
        assertTrue(
            "wasm guest never fetched the genre search URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == browseGenreApiUrl }
        )
        assertEquals(expected, actual)

        // Adapter route: wasm by-genre == browse(genre, LATEST); the
        // builtin's dedicated genre= endpoint yields the same DTO list
        // under the shared fixture (documented divergence in shape only).
        val builtinByGenre = builtinScraper().getMangaByGenre("أكشن", 1).getOrThrow()
        val wasmByGenre = wasm.getMangaByGenre("أكشن", 1).getOrThrow()
        assertEquals(builtinByGenre, wasmByGenre)
    }

    @Test
    fun genresParity() = runBlocking {
        val expected = builtinScraper().getGenres().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.contains("Fantasy"))
        assertEquals(expected, actual)
    }

    @Test
    fun genresHtmlFallbackParity() = runBlocking {
        // `{}` body: no metadata/data genres -> label/span HTML fallback.
        val emptyBodies = bodies().apply {
            this[genresApiUrl] = "{}".toByteArray(Charsets.UTF_8)
        }
        val expected = builtinScraper(emptyBodies).getGenres().getOrThrow()
        val (wasm, _) = wasmScraper(emptyBodies)
        val actual = wasm.getGenres().getOrThrow()

        assertEquals(listOf("أكشن", "دراما"), actual)
        assertEquals(expected, actual)
    }
}
