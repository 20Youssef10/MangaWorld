package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.SortBy
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 — meshmanga Rust/WASM guest golden suite.
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Both engines ran their REAL production
 * paths against the same live captures and were CI-proven DTO-equal,
 * so parity assertions became fixture-pinned goldens (home first
 * title/slug, detail fields, page count/Referer, browse first slug
 * and status-filter result, exact genre count).
 *
 * Captures: `/scrapers/meshmanga-*.json`, captured 2026-12-11 from
 * appswat.com and trimmed to parser-used fields.
 *
 * WASM guest: [WasmScraper] over the real [WasmRunnerFactory] +
 * bridge (`ChicoryGuestEngineFactory`, JVM test engine) and the guest
 * binary in test resources (`/wasm/meshmanga/source.wasm`, built in
 * CI from `dashboard/plugins/_incoming/meshmanga/src/` — this test
 * loads only the `.wasm`).
 *
 * Documented adapter divergence: `WasmScraper.getPopularManga`
 * projects home `featured` (frozen shared behaviour), pinned
 * structurally in `popularParity`.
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
    // The API sorts on `order_by` (live-proven 2026-12-19: the old
    // `ordering=` was silently ignored, and `-updated_at` is a 400).
    private val browseUrl = "$api/series/?page=1&page_size=30&order_by=-created_at"
    private val browseGenreUrl = "$api/series/?page=1&page_size=30&genre=32&order_by=-created_at"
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

    // ─── entry-by-entry guest golden assertions ─────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        val (wasm, _) = wasmScraper()
        val actual = wasm.getHomeData().getOrThrow()

        assertTrue("home featured must be non-empty", actual.featured.isNotEmpty())
        assertEquals("Player Who Returned 10,000 Years Later", actual.featured.first().title)
        assertEquals("1351114", actual.featured.first().slug)
        assertTrue(actual.latestChapters.isNotEmpty())
        assertEquals("1702736", actual.latestChapters.first().mangaSlug)
        assertEquals(40f, actual.latestChapters.first().chapterNumber)
    }

    @Test
    fun popularParity() = runBlocking {
        // Adapter divergence (documented): wasm popular projects home
        // featured. Pin the projection guest-side.
        val (wasm, _) = wasmScraper()
        val actual = wasm.getPopularManga().getOrThrow()

        assertEquals(wasm.getHomeData().getOrThrow().featured, actual)
        assertEquals("1351114", actual.first().slug)
    }

    @Test
    fun detailParity() = runBlocking {
        val (wasm, _) = wasmScraper()
        val actual = wasm.getMangaDetail(seriesId).getOrThrow()

        assertEquals("Player Who Returned 10,000 Years Later", actual.title)
        assertEquals("Butterfly Valley", actual.authorName)
        assertNull(actual.artistName)
        assertEquals(3, actual.chapters.size)
        assertEquals(169f, actual.chapters.first().number)
        assertTrue(actual.chapters.first().url.endsWith("/cid-1769668/chapter-169"))
    }

    @Test
    fun pagesParity() = runBlocking {
        val (wasm, _) = wasmScraper()
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(3, actual.size)
        assertTrue(actual.all { it.url.startsWith("https://appswat.com/v2/media/") })
        assertEquals("$base/", actual.first().headers["Referer"])
    }

    @Test
    fun pagesImagesSortedByOrderBlankAndMissingOrderHandled() = runBlocking {
        // Chapter-body contract (browser-analysis meshmanga, live-pinned
        // 2026-12-14): images:[{image,order}] — sort by order ascending,
        // blank-image rows dropped, missing order sorts last. Output
        // index rule (order-1, else array position) preserves that order.
        val body = """
            {"id":1769668,"images":[
              {"image":"https://appswat.com/v2/media/series/x/chapters/0169/0003.webp","order":3},
              {"image":"","order":1},
              {"image":"https://appswat.com/v2/media/series/x/chapters/0169/0001.webp","order":1},
              {"image":"https://appswat.com/v2/media/series/x/chapters/0169/0002.webp"}
            ]}
        """.trimIndent()
        val (wasm, _) = wasmScraper(bodies().apply {
            this[pagesUrl] = body.toByteArray(Charsets.UTF_8)
        })
        val actual = wasm.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(
            listOf(
                "https://appswat.com/v2/media/series/x/chapters/0169/0001.webp",
                "https://appswat.com/v2/media/series/x/chapters/0169/0003.webp",
                "https://appswat.com/v2/media/series/x/chapters/0169/0002.webp"
            ),
            actual.map { it.url }
        )
    }

    @Test
    fun searchParity() = runBlocking {
        val (wasm, _) = wasmScraper()
        val actual = wasm.searchManga("Player", 1).getOrThrow()

        assertTrue(actual.any { it.slug == "1351114" })
    }

    @Test
    fun browseParity() = runBlocking {
        val (wasm, fetcher) = wasmScraper()
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        // LATEST must sort via order_by=-created_at on the wire (the
        // old ordering=-updated_at form was ignored/invalid server-side).
        assertTrue(
            "guest never fetched the order_by browse URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == browseUrl }
        )
        assertTrue(
            "guest still sends the dead ordering= param: ${fetcher.seen.map { it.url }}",
            fetcher.seen.none { it.url.contains("ordering=") }
        )
        assertTrue(actual.isNotEmpty())
        assertEquals("1351114", actual.first().slug)

        // Client-side status filter (COMPLETED keeps only the مكتمل row).
        val actualFiltered = wasm.browseManga(
            page = 1, genre = null, status = MangaStatus.COMPLETED, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()
        assertEquals(listOf("247366"), actualFiltered.map { it.slug })
    }

    @Test
    fun browseSortsUseOrderByParam() = runBlocking {
        // Every sort must ride `order_by=` on the wire (live-proven
        // 2026-12-19); stubbed by exact URL like the azora home test's
        // fetcher capture. LATEST is pinned in browseParity above.
        val popularUrl = "$api/series/?page=1&page_size=30&order_by=-views_count"
        val ratingUrl = "$api/series/?page=1&page_size=30&order_by=-rating"
        val oldestUrl = "$api/series/?page=1&page_size=30&order_by=title"
        val hot = resourceBytes("meshmanga-series-hot.json")
        val (wasm, fetcher) = wasmScraper(bodies().apply {
            this[popularUrl] = hot
            this[ratingUrl] = hot
            this[oldestUrl] = hot
        })
        for ((sort, url) in listOf(
            SortBy.POPULARITY to popularUrl,
            SortBy.RATING to ratingUrl,
            SortBy.OLDEST to oldestUrl
        )) {
            val actual = wasm.browseManga(
                page = 1, genre = null, status = null, type = null, sortBy = sort
            ).getOrThrow()
            assertTrue(
                "sort $sort never fetched $url: ${fetcher.seen.map { it.url }}",
                fetcher.seen.any { it.url == url }
            )
            assertTrue("sort $sort browse must be non-empty", actual.isNotEmpty())
        }
    }

    @Test
    fun browseGenreParity() = runBlocking {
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
        assertTrue(actual.isNotEmpty())
        assertEquals("1351114", actual.first().slug)

        // getMangaByGenre adapter route is browse+LATEST guest-side.
        val wasmByGenre = wasm.getMangaByGenre("أكشن", 1).getOrThrow()
        assertEquals(actual, wasmByGenre)
    }

    @Test
    fun genresParity() = runBlocking {
        val (wasm, _) = wasmScraper()
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.contains("أكشن"))
        assertEquals(3, actual.size)
    }
}
