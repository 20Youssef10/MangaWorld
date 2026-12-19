package com.exapps.mangaworld.core.source.wasm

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
 * Wave 3 — mangasid Rust/WASM guest golden suite.
 *
 * Phase 8 deletion: the Kotlin builtin oracle was deleted with the
 * theme/builtin scrapers. Its DTOs were CI-proven equal to the
 * guest's on these fixtures, so parity became fixture-pinned
 * goldens (home sizes/first latest, detail counts, page counts and
 * Referer, reader-unlock POST fields, browse first slug, genre
 * presence) — never selector re-implementations in test code.
 *
 * guest: `WasmScraper` over the Rust guest binary in test resources
 * (`/wasm/mangasid/source.wasm`, built in CI from
 * `dashboard/plugins/_incoming/mangasid/src/` — this test loads only
 * the `.wasm` resource, never any `.rs`), executed by the real
 * [WasmRunnerFactory] + Chicory test engine + bridge, with
 * [WasmTestSupport.FakeWasmFetcher] serving bodies per URL.
 *
 * Fixtures: dated live captures, 2026-12-11 (`scrapers/`), detail
 * slug `murim-login`, chapter `/reader/murim-login/257`.
 *
 * Known frozen-validator divergence (asserted structurally):
 * `getPopularManga` has no WASM entry — `WasmScraper` projects
 * home.featured — pinned by `popularProjection`.
 */
class MangaSidWasmTest {

    private val base = "https://mangasid.com"
    private val detailSlug = "murim-login"
    private val chapter257 = "$base/reader/murim-login/257"

    // ─── fixture / oracle plumbing ──────────────────────────────────────────

    private fun fixture(name: String): ByteArray =
        javaClass.getResource("/scrapers/$name")?.readBytes()
            ?: error("fixture missing from test resources: $name")

    // ─── wasm plumbing ──────────────────────────────────────────────────────

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifest(wasmSha256: String) = PluginManifest(
        id = SourceId("mangasid"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("ar" to "مانجا سيد", "en" to "MangaSid"),
        logo = "mangasid/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = base,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("mangasid.com", "api.mangasid.com", "img.mangasid.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(): ByteArray =
        javaClass.getResourceAsStream("/wasm/mangasid/source.wasm")
            ?.readBytes()
            ?: error("mangasid guest wasm missing from test resources (built in CI)")

    private fun wasmScraper(
        bodies: Map<String, ByteArray>
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies.toMutableMap())
        val bytes = guestBytes()
        val m = manifest(sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = "mangasid",
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    // ─── load gate ──────────────────────────────────────────────────────────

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

    // ─── home ───────────────────────────────────────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        val bodies = mapOf(
            "$base/manga-list" to fixture("mangasid_list_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getHomeData().getOrThrow()

        assertEquals(8, actual.featured.size)
        assertTrue(actual.latestChapters.isNotEmpty())
        assertEquals("want-to-go-grocery-shopping-together", actual.latestChapters.first().mangaSlug)
        assertEquals(59f, actual.latestChapters.first().chapterNumber)
        assertEquals(20, actual.trending.size)
    }

    @Test
    fun popularProjection() = runBlocking {
        // Frozen-ABI shape: WasmScraper.getPopularManga projects
        // home.featured (there is no popular entry). Pin that shape.
        val bodies = mapOf(
            "$base/manga-list" to fixture("mangasid_list_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val home = wasm.getHomeData().getOrThrow()
        assertTrue(home.featured.isNotEmpty())
        assertEquals(home.featured, wasm.getPopularManga().getOrThrow())
    }

    // ─── detail ─────────────────────────────────────────────────────────────

    @Test
    fun detailParity() = runBlocking {
        val bodies = mapOf(
            "$base/manga/$detailSlug" to fixture("mangasid_detail_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getMangaDetail(detailSlug).getOrThrow()

        assertEquals("Murim Login", actual.title)
        assertEquals(264, actual.chapters.size)
        assertEquals(257f, actual.chapters.first().number)
        assertEquals(264, actual.totalChapters)
        assertTrue(actual.genres.contains("أكشن"))
    }

    // ─── pages ──────────────────────────────────────────────────────────────

    @Test
    fun pagesParity() = runBlocking {
        val bodies = mapOf(chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        // THREE pages on this capture: the two data-url images plus
        // the chapter URL itself (abs:src resolving the third reader
        // img's empty src against the document base — recorded from
        // the deleted oracle's list in prior CI).
        assertEquals(3, actual.size)
        assertTrue(
            actual.all { it.url.startsWith("https://img.mangasid.com/") || it.url == chapter257 }
        )
        assertEquals(chapter257, actual.first().headers["Referer"])
    }

    // ─── pages reader-unlock (POST /api/reader/pages) ───────────────────────

    @Test
    fun pagesUnlockViaPost() = runBlocking {
        val unlockUrl = "https://api.mangasid.com/api/reader/pages"
        val unlocked = (1..13).map { i ->
            "https://img.mangasid.com/public-mangatek/uploads/arabic/deadbeef/page%02d.webp?v=1".format(i)
        }
        val unlockBody = unlocked
            .joinToString(prefix = "{\"success\":true,\"data\":[", postfix = "]}") { "\"$it\"" }
            .toByteArray()
        val bodies = mapOf(
            chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"),
            unlockUrl to unlockBody
        )
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        assertEquals(unlocked, actual.map { it.url })
        // The guest must POST the island unlock fields; proof is a 64-char
        // lowercase-hex SHA-256 re-derived independently below from the
        // live-rotated bundle prefix (re-captured 2026-12-19: the old
        // prefix now 403s) and the fixture's sent token/chapterId.
        val post = fetcher.seen.single { it.method == "POST" && it.url == unlockUrl }
        val sent = String(post.body!!, Charsets.UTF_8)
        assertTrue(sent.contains("\"chapterId\":332440"))
        assertTrue(sent.contains("\"mangaSlug\":\"murim-login\""))
        assertTrue(sent.contains("\"chapterNumber\":\"257\""))
        assertTrue(sent.contains("\"token\":\""))
        val proof = Regex("\"proof\":\"([0-9a-f]{64})\"").find(sent)?.groupValues?.get(1)
        assertTrue("proof missing or not 64-hex", proof != null)
        val sentToken = Regex("\"token\":\"([^\"]+)\"").find(sent)?.groupValues?.get(1)
        assertTrue("token missing from unlock POST", sentToken != null)
        val expectedProof = sha256Hex(
            "8619fa8765cbc834b1ddf001c8557fd27ae41d3e7742472d|$sentToken|332440"
                .toByteArray(Charsets.UTF_8)
        )
        assertEquals(
            "proof must pin the rotated 2026-12-19 bundle prefix",
            expectedProof, proof
        )
    }

    @Test
    fun pagesFallbackWhenUnlockFails() = runBlocking {
        val unlockUrl = "https://api.mangasid.com/api/reader/pages"
        val bodies = mapOf(
            chapter257 to fixture("mangasid_chapter_live_2026-12-11.html"),
            unlockUrl to "{\"success\":false,\"message\":\"denied\"}".toByteArray()
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getChapterPages(chapter257).getOrThrow()

        // Fallback to the plain reader-HTML extraction (same three
        // slots as pagesParity) when the unlock POST is refused.
        assertEquals(3, actual.size)
        assertTrue(
            actual.all { it.url.startsWith("https://img.mangasid.com/") || it.url == chapter257 }
        )
        assertEquals(chapter257, actual.first().headers["Referer"])
    }

    // ─── search / browse / genres ───────────────────────────────────────────

    @Test
    fun searchParity() = runBlocking {
        val url = "$base/manga-list?search=murim&page=1"
        val bodies = mapOf(url to fixture("mangasid_search_live_2026-12-11.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.searchManga("murim", 1).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertTrue(actual.any { it.slug == "murim-login" })
    }

    @Test
    fun browseParity() = runBlocking {
        val url = "$base/manga-list?page=1&sort=latest"
        val bodies = mapOf(url to fixture("mangasid_browse_live_2026-12-11.html"))
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(actual.isNotEmpty())
        assertEquals("the-seventh-prince-wants-to-bail", actual.first().slug)
    }

    @Test
    fun browseGenreParity() = runBlocking {
        // The WASM browse entry builds ?page=...&sort=latest&genres=...
        // (WasmScraper routes getMangaByGenre through browse); the guest
        // must fetch exactly that URL (asserted via the fetcher log).
        val enc = java.net.URLEncoder.encode("أكشن", "UTF-8")
        val list = fixture("mangasid_browse_live_2026-12-11.html")
        val bodies = mapOf(
            "$base/manga-list?genres=$enc&page=1" to list,
            "$base/manga-list?page=1&sort=latest&genres=$enc" to list
        )
        val (wasm, fetcher) = wasmScraper(bodies)
        val actual = wasm.browseManga(
            page = 1, genre = "أكشن", status = null, type = null, sortBy = SortBy.LATEST
        ).getOrThrow()

        assertTrue(
            "wasm guest never fetched the genre URL: ${fetcher.seen.map { it.url }}",
            fetcher.seen.any { it.url == "$base/manga-list?page=1&sort=latest&genres=$enc" }
        )
        assertTrue(actual.isNotEmpty())
        assertEquals("the-seventh-prince-wants-to-bail", actual.first().slug)
    }

    @Test
    fun genresParity() = runBlocking {
        val bodies = mapOf(
            "$base/genres" to fixture("mangasid_genres_live_2026-12-11.html")
        )
        val (wasm, _) = wasmScraper(bodies)
        val actual = wasm.getGenres().getOrThrow()

        assertTrue(actual.isNotEmpty())
        // Oracle selector a[href*='genres='] matches only the six combo
        // links on the capture (the /genre/ singular links do not match);
        // suffix-stripped, distinct, sorted — parity-proven shape.
        assertEquals(
            listOf(
                "بطل غير اعتيادي + مغامرة", "تناسخ + نظام", "خيال + أكشن",
                "رعب + نفسي", "رومانسي + حياة مدرسية", "وحوش + سحر"
            ),
            actual
        )
    }
}
