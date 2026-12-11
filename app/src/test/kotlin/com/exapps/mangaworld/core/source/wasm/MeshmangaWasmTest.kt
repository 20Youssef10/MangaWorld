package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.MeshmangaScraper
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 — meshmanga Kotlin builtin -> Rust/WASM guest parity gate.
 *
 * Both engines run their REAL production paths against the SAME live
 * captures (`/scrapers/meshmanga-*.json`, captured 2026-12-11 from
 * appswat.com and trimmed to parser-used fields):
 *
 * - builtin oracle: the real [MeshmangaScraper] over an OkHttp client
 *   whose interceptor serves the fixture bytes per exact URL (no
 *   network; cookies stubbed to none);
 * - WASM guest: [WasmScraper] over the real [WasmRunnerFactory] +
 *   bridge (`ChicoryGuestEngineFactory`, JVM test engine) and the guest
 *   binary in test resources (`/wasm/meshmanga/source.wasm`, built in
 *   CI from `dashboard/plugins/_incoming/meshmanga/src/` — this test
 *   loads only the `.wasm`, and is written but not run until that
 *   binary exists).
 *
 * Assertions are DTO equality (data-class equality on mapped domain
 * models), mirroring `ManongaWasmTest`. The one documented adapter
 * divergence: `WasmScraper.getPopularManga` projects home `featured`
 * (frozen shared behaviour) while the builtin fetches
 * `is_hot&page_size=30`; with the 3-row fixture both lists coincide, so
 * the popular test additionally pins the projection explicitly.
 */
class MeshmangaWasmTest {

    private val api = "https://appswat.com/v2/api/v2"
    private val base = "https://meshmanga.com"
    private val seriesId = "1351114"
    private val chapterUrl = "$base/read/$seriesId/cid-1769668/chapter-169"

    private val hotUrl = "$api/series/?is_hot=true&page_size=20"
    private val latestUrl = "$api/chapters/?page_size=20&order_by=-created_at"
    private val detailUrl = "$api/series/$seriesId/"
    private val chaptersP1Url = "$api/chapters/?serie=$seriesId&page_size=100&order_by=-order"
    // The real `next` value carried by the page-1 fixture.
    private val chaptersP2Url =
        "$api/chapters/?order_by=-order&page=2&page_size=100&serie=$seriesId"
    private val pagesUrl = "$api/chapters/1769668/"
    private val searchUrl = "$api/series/?search=Player&page=1&page_size=30"
    private val genresUrl = "$api/genres/?page_size=200"
    private val browseUrl = "$api/series/?page=1&page_size=30&ordering=-updated_at"
    private val browseGenreUrl = "$api/series/?page=1&page_size=30&genre=32&ordering=-updated_at"
    private val byGenreUrl = "$api/series/?genre=32&page=1&page_size=30"
    private val popularUrl = "$api/series/?is_hot=true&page_size=30"

    // ─── fixture plumbing ───────────────────────────────────────────────────

    private fun resourceBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")?.readBytes()
            ?: error("fixture missing from test resources: $name")

    private fun bodies(): MutableMap<String, ByteArray> = mutableMapOf(
        hotUrl to resourceBytes("meshmanga-series-hot.json"),
        latestUrl to resourceBytes("meshmanga-chapters-latest.json"),
        detailUrl to resourceBytes("meshmanga-series-detail.json"),
        chaptersP1Url to resourceBytes("meshmanga-chapters-list.json"),
        chaptersP2Url to resourceBytes("meshmanga-chapters-list-p2.json"),
        pagesUrl to resourceBytes("meshmanga-chapter-pages.json"),
        searchUrl to resourceBytes("meshmanga-series-search.json"),
        genresUrl to resourceBytes("meshmanga-genres.json"),
        browseUrl to resourceBytes("meshmanga-series-hot.json"),
        browseGenreUrl to resourceBytes("meshmanga-series-hot.json"),
        byGenreUrl to resourceBytes("meshmanga-series-hot.json"),
        popularUrl to resourceBytes("meshmanga-series-hot.json")
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("meshmanga"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T16:10:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "مانجا سوات", "en" to "MeshManga"),
        logo = "meshmanga/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("meshmanga.com", "appswat.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/meshmanga/source.wasm")
            ?.readBytes()
            ?: error("meshmanga guest wasm missing from test resources (CI-built)")

    /** Per-test fetcher fake (pattern copied from `WasmTestSupport`). */
    private class FixtureFetcher(
        val bodies: MutableMap<String, ByteArray> = mutableMapOf()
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
            val bytes = bodies[url] ?: ByteArray(0)
            if (bytes.size > maxBytes) throw AssertionError("test double: budget bypassed")
            return WasmFetcher.Response(200, emptyMap(), bytes)
        }
    }

    /** The WASM guest under test, over the real runner + bridge. */
    private fun wasmScraper(
        bodies: MutableMap<String, ByteArray> = bodies()
    ): Pair<WasmScraper, FixtureFetcher> {
        val fetcher = FixtureFetcher(bodies)
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "meshmanga",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    /** Serves fixture bytes per exact URL to the REAL builtin. */
    private class FixtureInterceptor(
        private val bodies: Map<String, String>
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val url = request.url.toString()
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
        bodies: MutableMap<String, ByteArray> = bodies()
    ): MeshmangaScraper {
        val textBodies = bodies.mapValues { String(it.value, Charsets.UTF_8) }
        val client = OkHttpClient.Builder()
            .addInterceptor(FixtureInterceptor(textBodies))
            .build()
        val repo = mockk<SettingsRepository>(relaxed = true)
        // Explicit stub (AGENTS.md relaxed-mock trap): no solver cookies.
        every { repo.getCookies(any()) } returns flowOf<String?>(null)
        return MeshmangaScraper(client, repo)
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
        assertEquals("Player Who Returned 10,000 Years Later", actual.featured.first().title)
        assertEquals("1351114", actual.featured.first().slug)
        assertTrue(actual.latestChapters.isNotEmpty())
        assertEquals("1702736", actual.latestChapters.first().mangaSlug)
        assertEquals(40f, actual.latestChapters.first().chapterNumber)
        assertEquals(expected, actual)
    }

    @Test
    fun popularParity() = runBlocking {
        // Adapter divergence (documented): wasm popular projects home
        // featured; builtin popular is its own is_hot&page_size=30 fetch.
        // The 3-row fixture makes the two lists coincide, so equality is
        // asserted here AND the projection pinned against builtin home.
        val builtinPopular = builtinScraper().getPopularManga().getOrThrow()
        val builtinHome = builtinScraper().getHomeData().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getPopularManga().getOrThrow()

        assertEquals(builtinPopular, actual)
        assertEquals(builtinHome.featured, actual)
    }

    @Test
    fun detailParity() = runBlocking {
        val expected = builtinScraper().getMangaDetail(seriesId).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getMangaDetail(seriesId).getOrThrow()

        assertEquals("Player Who Returned 10,000 Years Later", actual.title)
        assertEquals("Butterfly Valley", actual.authorName)
        assertNull(actual.artistName)
        assertEquals(3, actual.chapters.size)
        assertEquals(169f, actual.chapters.first().number)
        assertTrue(actual.chapters.first().url.endsWith("/cid-1769668/chapter-169"))
        assertEquals(expected, actual)
    }

    @Test
    fun pagesParity() = runBlocking {
        val expected = builtinScraper().getChapterPages(chapterUrl).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(3, actual.size)
        assertTrue(actual.all { it.url.startsWith("https://appswat.com/v2/media/") })
        assertEquals("$base/", actual.first().headers["Referer"])
        assertEquals(expected, actual)
    }

    @Test
    fun searchParity() = runBlocking {
        val expected = builtinScraper().searchManga("Player", 1).getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.searchManga("Player", 1).getOrThrow()

        assertTrue(actual.any { it.slug == "1351114" })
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

        // Client-side status filter (COMPLETED keeps only the مكتمل row).
        val expectedFiltered = builtinScraper()
            .browseManga(page = 1, genre = null, status = MangaStatus.COMPLETED, type = null, sortBy = SortBy.LATEST)
            .getOrThrow()
        val actualFiltered = wasm.browseManga(
            page = 1, genre = null, status = MangaStatus.COMPLETED, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        assertEquals(listOf("247366"), actualFiltered.map { it.slug })
        assertEquals(expectedFiltered, actualFiltered)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        val expected = builtinScraper()
            .browseManga(page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST)
            .getOrThrow()
        val (wasm, fetcher) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        // The guest must resolve the Arabic genre name to id 32 in-call.
        assertTrue(
            "wasm guest never fetched the genres URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == genresUrl }
        )
        assertTrue(
            "wasm guest never fetched genre=32: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url.contains("genre=32") }
        )
        assertEquals(expected, actual)

        // getMangaByGenre adapter route (browse+LATEST) vs the builtin's
        // dedicated genre endpoint — same fixture, DTO equality.
        val builtinByGenre = builtinScraper().getMangaByGenre("أكشن", 1).getOrThrow()
        val wasmByGenre = wasm.getMangaByGenre("أكشن", 1).getOrThrow()
        assertEquals(builtinByGenre, wasmByGenre)
    }

    @Test
    fun genresParity() = runBlocking {
        val expected = builtinScraper().getGenres().getOrThrow()
        val (wasm, _) = wasmScraper()
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.contains("أكشن"))
        assertEquals(3, actual.size)
        assertEquals(expected, actual)
    }
}
