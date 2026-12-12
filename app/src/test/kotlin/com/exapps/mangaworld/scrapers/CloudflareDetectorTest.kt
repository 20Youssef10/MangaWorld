package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.BaseScraperImpl
import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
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
import org.jsoup.nodes.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-22: table-driven CF detector — 403/503 alone is weak (non-CF 403 must not
 * route to solver); markers are required.
 *
 * Passive-embed cases (CI 48831334385): ordinary pages ship Turnstile via a
 * script src / dns-prefetch link / comment referencing
 * challenges.cloudflare.com — those alone must NOT classify as a challenge,
 * while genuine interstitial signals (title phrases, __cf_chl_ anywhere in
 * the raw body, host references outside embed constructs, the cf-mitigated
 * header) still must.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudflareDetectorTest {

    private class Probe : BaseScraperImpl(
        mockk<OkHttpClient>(relaxed = true),
        "probe",
        "https://example.com",
        mockk<SettingsRepository>(relaxed = true)
    ) {
        // BaseScraperImpl is abstract over the MangaScraper interface; the
        // detector checks never touch these entry points.
        override suspend fun getHomeData(): Result<HomeData> = Result.success(HomeData())
        override suspend fun getMangaDetail(slug: String): Result<MangaDetail> =
            Result.failure(NotImplementedError())
        override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> =
            Result.failure(NotImplementedError())
        override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun getPopularManga(): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun browseManga(
            page: Int, genre: String?, status: MangaStatus?, type: MangaType?,
            sortBy: SortBy
        ): Result<List<MangaItem>> = Result.failure(NotImplementedError())
        override suspend fun getGenres(): Result<List<String>> =
            Result.failure(NotImplementedError())

        fun isCf(code: Int, title: String, body: String, header: String? = null) =
            isCloudflareChallenge(code, title, body, header)
    }

    private val probe = Probe()

    data class Case(
        val name: String,
        val code: Int,
        val title: String,
        val body: String,
        val header: String? = null,
        val expected: Boolean
    )

    private val cases = listOf(
        Case("healthy-200", 200, "Solo Leveling", "<html><body>chapters</body></html>", expected = false),
        Case("CF-403-marker", 403, "Just a moment", "<html>…__cf_chl_…</html>", expected = true),
        Case("CF-503-header", 503, "Attention Required", "<html></html>", header = "challenge", expected = true),
        Case("CF-200-interstitial", 200, "Attention Required", "<html>…</html>", expected = true),
        Case("nonCF-403", 403, "Forbidden", "<html>IP banned</html>", expected = false),
        Case("nonCF-503", 503, "Service Unavailable", "<html>overloaded</html>", expected = false),
        Case("nonCF-404", 404, "Not Found", "<html></html>", expected = false),
        Case("CF-body-marker-only", 200, "Normal title", "…challenges.cloudflare.com/turnstile…", expected = true),
        // Passive Turnstile embeds on ordinary pages (live 3asq.online shape):
        // script src + dns-prefetch link only — content is not gated.
        Case(
            "passive-turnstile-script-and-link", 200, "مانجا العاشق | مانجا مترجمة للعربية",
            "<html><head>" +
                "<link rel='dns-prefetch' href='//challenges.cloudflare.com' />" +
                "<script id=\"cfturnstile-js\" src=\"https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=cfturnstileOnload\"></script>" +
                "</head><body><div class=\"page-item-detail\">One Piece</div></body></html>",
            expected = false
        ),
        Case(
            "passive-turnstile-in-comment", 200, "Normal title",
            "<html><body><!-- turnstile widget: https://challenges.cloudflare.com/turnstile -->" +
                "<p>chapters</p></body></html>",
            expected = false
        ),
        // Genuine signals preserved:
        Case(
            "CF-host-in-iframe", 200, "Normal title",
            "<html><body><iframe src=\"https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile\"></iframe></body></html>",
            expected = true
        ),
        Case(
            "CF-chl-token-in-inline-script", 200, "Normal title",
            "<html><body><script>window.__cf_chl_tk='abc123';</script><p>checking…</p></body></html>",
            expected = true
        ),
        Case(
            "CF-passive-embed-plus-interstitial-title", 200, "Just a moment...",
            "<html><head><script src=\"https://challenges.cloudflare.com/turnstile/v0/api.js\"></script>" +
                "</head><body>checking your browser</body></html>",
            expected = true
        )
    )

    @Test
    fun detectorTable() {
        for (c in cases) {
            val actual = probe.isCf(c.code, c.title, c.body, c.header)
            assertEquals("case ${c.name}", c.expected, actual)
        }
    }

    // ─── fetchDocument level (the throw site itself) ─────────────────────────

    private class FetchProbe(client: OkHttpClient) : BaseScraperImpl(
        client,
        "probe",
        "https://example.com",
        mockk<SettingsRepository> {
            every { getCookies(any()) } returns flowOf(null)
        }
    ) {
        override suspend fun getHomeData(): Result<HomeData> = Result.success(HomeData())
        override suspend fun getMangaDetail(slug: String): Result<MangaDetail> =
            Result.failure(NotImplementedError())
        override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> =
            Result.failure(NotImplementedError())
        override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun getPopularManga(): Result<List<MangaItem>> =
            Result.failure(NotImplementedError())
        override suspend fun browseManga(
            page: Int, genre: String?, status: MangaStatus?, type: MangaType?,
            sortBy: SortBy
        ): Result<List<MangaItem>> = Result.failure(NotImplementedError())
        override suspend fun getGenres(): Result<List<String>> =
            Result.failure(NotImplementedError())

        suspend fun fetch(url: String): Document = fetchDocument(url)

        fun absolutize(url: String): String = url.absoluteUrl()
    }

    private fun stubClient(body: String): OkHttpClient = OkHttpClient.Builder()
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

    /** (a) Passive Turnstile embed + normal title: no throw, content parses. */
    @Test
    fun fetchDocumentPassiveTurnstileEmbedParses() = runTest {
        val body = """
            <html><head><title>مانجا العاشق | مانجا مترجمة للعربية</title>
            <link rel='dns-prefetch' href='//challenges.cloudflare.com' />
            <script id="cfturnstile-js" src="https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit"></script>
            </head><body><h1>One Piece</h1><div class="page-item-detail">chapters</div></body></html>
        """.trimIndent()
        val doc = FetchProbe(stubClient(body)).fetch("https://example.com/")
        assertEquals("مانجا العاشق | مانجا مترجمة للعربية", doc.title())
        assertEquals("One Piece", doc.selectFirst("h1")?.text())
    }

    /**
     * Cleartext regression (fleet 9.9.x azora trace): an http:// URL for a
     * DECLARED host (the probe's base host example.com) must go on the wire
     * as https, and absolutisation must upgrade it the same way; a foreign
     * http host is left untouched.
     */
    @Test
    fun fetchDocumentUpgradesDeclaredHttpToHttps() = runTest {
        val seen = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                seen += req.url.toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("stub")
                    .body(
                        "<html><head><title>Ok</title></head><body>hi</body></html>"
                            .toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType())
                    )
                    .build()
            }
            .build()
        FetchProbe(client).fetch("http://example.com/series/solo/")
        assertEquals(listOf("https://example.com/series/solo/"), seen)

        // Defensive trim (stored chapter URLs from before the extraction-side
        // trims): padded URLs go on the wire trimmed (and upgraded above).
        seen.clear()
        FetchProbe(client).fetch("  http://example.com/series/solo/  ")
        assertEquals(listOf("https://example.com/series/solo/"), seen)

        val probe = FetchProbe(client)
        assertEquals("https://example.com/x", probe.absolutize("http://example.com/x"))
        assertEquals("http://foreign.example/x", probe.absolutize("http://foreign.example/x"))
        assertEquals("https://example.com/x", probe.absolutize("https://example.com/x"))
    }

    /** (b) Genuine interstitial: title + __cf_chl_ form body still throws. */
    @Test
    fun fetchDocumentGenuineInterstitialThrows() = runTest {
        val body = """
            <html><head><title>Just a moment...</title></head>
            <body><form id="challenge-form" action="/cdn-cgi/challenge-platform/h/b/cmg/1">
            <script>window.__cf_chl_tk='xyz';</script>
            </form></body></html>
        """.trimIndent()
        var thrown: Throwable? = null
        try {
            FetchProbe(stubClient(body)).fetch("https://example.com/")
        } catch (e: CloudflareChallengeException) {
            thrown = e
        }
        assertNotNull("genuine interstitial must throw CloudflareChallengeException", thrown)
        assertTrue(thrown is CloudflareChallengeException)
    }
}
