package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.ChapterLockedException
import com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultMapping
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Train A slice 2: `WasmScraper` DTO mapping through the REAL shared
 * validators (`ScriptResultMapping`, extracted verbatim from the Rhino
 * adapter). The runner seam is faked with canned result JSON — selectors
 * and validators are never re-implemented here; the guest-side bridge is
 * covered by the slice-1 suites. Asserts pin the ScriptScraper ctx shape
 * (freeze §1.5) at the seam.
 */
class WasmScraperTest {

    @Before
    fun clear() = WasmTestSupport.clearLogs()

    private class FakeInvoker(
        var responder: (entryId: Int, ctxJson: String) -> String = { _, _ -> "{}" }
    ) : WasmEntryInvoker {
        data class Call(val entryId: Int, val ctxJson: String, val timeoutMs: Int)

        val calls = mutableListOf<Call>()

        override suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String {
            calls += Call(entryId, ctxJson, timeoutMs)
            return responder(entryId, ctxJson)
        }
    }

    private fun scraper(
        invoker: FakeInvoker,
        telemetry: RecordingPluginTelemetry = RecordingPluginTelemetry(),
        manifest: PluginManifest = WasmTestSupport.manifest()
    ) = WasmScraper(
        sourceId = "wasmpilot",
        pluginDescriptor = manifest,
        invoker = invoker,
        telemetry = telemetry
    )

    private fun ctxOf(call: FakeInvoker.Call) =
        ObjectMapper().readTree(call.ctxJson)

    @Test
    fun detailHappyPathMapsThroughSharedValidators() = runBlocking {
        val invoker = FakeInvoker { _, _ ->
            """{"id":"a","slug":"a","title":"Alpha","coverUrl":"https://cdn.wasm.example/a.jpg",""" +
                """"genres":["Action"],"status":"ONGOING","type":"MANGA","rating":4.5,""" +
                """"chapters":[{"number":12,"url":"https://wasm.example/manga/a/12","title":"Twelve"}]}"""
        }
        val result = scraper(invoker).getMangaDetail("a")

        assertTrue("expected success, got $result", result.isSuccess)
        val detail = result.getOrThrow()
        assertEquals("Alpha", detail.title)
        assertEquals("https://cdn.wasm.example/a.jpg", detail.coverUrl)
        assertEquals(listOf("Action"), detail.genres)
        assertEquals(MangaStatus.ONGOING, detail.status)
        assertEquals(MangaType.MANGA, detail.type)
        assertEquals(1, detail.chapters.size)
        assertEquals(12f, detail.chapters[0].number)
        // mangaId derivation is the shared validator's: "<sourceId>_<slug>".
        assertEquals("wasmpilot_a", detail.chapters[0].mangaId)

        val call = invoker.calls.single()
        assertEquals(WasmContract.ENTRY_DETAIL, call.entryId)
        assertEquals(15_000, call.timeoutMs)
        val ctx = ctxOf(call)
        assertEquals("https://wasm.example", ctx.get("baseUrl")?.asText())
        assertEquals("a", ctx.get("slug")?.asText())
    }

    private fun detailJsonWithChapterCount(count: Int): String {
        val chapters = (1..count).joinToString(
            prefix = "[", postfix = "]", separator = ","
        ) { n ->
            """{"number":$n,"url":"https://wasm.example/manga/a/$n"}"""
        }
        return """{"id":"a","slug":"a","title":"Alpha","chapters":$chapters}"""
    }

    @Test
    fun detailChapterListAboveOld500CapSurvivesMapping() = runBlocking {
        // Regression (2026-12-19): ScriptResultMapping.MAX_ITEMS was 500,
        // silently truncating long series (olympus martial-peak carries
        // 3,858 chapters in one guest detail result). A 1,500-chapter
        // result must map intact — first and last chapter, guest order.
        val invoker = FakeInvoker { _, _ -> detailJsonWithChapterCount(1500) }
        val detail = scraper(invoker).getMangaDetail("a").getOrThrow()

        assertEquals(1500, detail.chapters.size)
        assertEquals(1f, detail.chapters.first().number)
        assertEquals(1500f, detail.chapters.last().number)
    }

    @Test
    fun detailChapterListCapsAtMaxItems() = runBlocking {
        // Residual ceiling: a guest chapter list longer than MAX_ITEMS
        // (4,096) truncates to its first MAX_ITEMS entries in guest
        // order — pinned so the ceiling is a tested contract, not prose.
        val invoker = FakeInvoker { _, _ ->
            detailJsonWithChapterCount(ScriptResultMapping.MAX_ITEMS + 1)
        }
        val detail = scraper(invoker).getMangaDetail("a").getOrThrow()

        assertEquals(ScriptResultMapping.MAX_ITEMS, detail.chapters.size)
        assertEquals(ScriptResultMapping.MAX_ITEMS.toFloat(), detail.chapters.last().number)
    }

    @Test
    fun detailBadShapeFailsAsScriptResultException() = runBlocking {
        val invoker = FakeInvoker { _, _ -> """{"oops":1}""" }
        val result = scraper(invoker).getMangaDetail("bad")
        assertTrue(result.isFailure)
        assertTrue(
            "expected ScriptResultException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is ScriptResultException
        )
    }

    @Test
    fun homeBackfillsLatestCoverFromFeatured() = runBlocking {
        val invoker = FakeInvoker { _, _ ->
            """{"featured":[{"id":"a","slug":"a","title":"Alpha","coverUrl":"https://cdn.wasm.example/a.jpg"}], """ +
                """"latest":[{"mangaSlug":"a","mangaTitle":"Alpha","chapterNumber":12,""" +
                """"chapterUrl":"https://wasm.example/manga/a/12"}],"trending":[]}"""
        }
        val scraper = scraper(invoker)

        val home = scraper.getHomeData().getOrThrow()
        assertEquals(1, home.featured.size)
        assertEquals("https://cdn.wasm.example/a.jpg", home.latestChapters[0].coverUrl)

        val popular = scraper.getPopularManga().getOrThrow()
        assertEquals(listOf("Alpha"), popular.map { it.title })
        assertTrue(invoker.calls.all { it.entryId == WasmContract.ENTRY_HOME })
    }

    @Test
    fun pagesDeniedHeaderAndHttpUrlRejectedBySharedValidators() = runBlocking {
        val scraper = scraper(
            FakeInvoker { _, _ ->
                """[{"url":"https://cdn.wasm.example/p1.jpg","headers":{"Cookie":"x=1"}}]"""
            }
        )
        val denied = scraper.getChapterPages("https://wasm.example/ch/1")
        assertTrue(denied.isFailure)
        assertTrue(denied.exceptionOrNull() is ScriptResultException)

        val httpScraper = scraper(FakeInvoker { _, _ -> """[{"url":"http://cdn.wasm.example/p1.jpg"}]""" })
        val http = httpScraper.getChapterPages("https://wasm.example/ch/1")
        assertTrue(http.isFailure)
        assertTrue(http.exceptionOrNull() is ScriptResultException)
    }

    @Test
    fun pagesHappyPathKeepsRefererHeader() = runBlocking {
        val invoker = FakeInvoker { _, _ ->
            """[{"url":"https://cdn.wasm.example/p1.jpg","headers":{"Referer":"https://wasm.example/"}}]"""
        }
        val pages = scraper(invoker).getChapterPages("https://wasm.example/ch/1").getOrThrow()
        assertEquals(1, pages.size)
        assertEquals(mapOf("Referer" to "https://wasm.example/"), pages[0].headers)
    }

    // ─── locked-chapter mapping (isPaid + pages sentinel) ────────────────────

    @Test
    fun detailChapterIsPaidTrueFalseAbsent() = runBlocking {
        fun detailWith(chapterJson: String): String =
            """{"id":"a","slug":"a","title":"Alpha","chapters":[$chapterJson]}"""
        val base = """"number":1,"url":"https://wasm.example/manga/a/1""""

        val paid = scraper(FakeInvoker { _, _ -> detailWith("{$base,\"isPaid\":true}") })
            .getMangaDetail("a").getOrThrow()
        assertTrue("isPaid=true must map to Chapter.isPaid", paid.chapters[0].isPaid)

        val free = scraper(FakeInvoker { _, _ -> detailWith("{$base,\"isPaid\":false}") })
            .getMangaDetail("a").getOrThrow()
        assertTrue("isPaid=false stays free", !free.chapters[0].isPaid)

        val absent = scraper(FakeInvoker { _, _ -> detailWith("{$base}") })
            .getMangaDetail("a").getOrThrow()
        assertTrue("absent isPaid defaults free (legacy guests)", !absent.chapters[0].isPaid)
    }

    @Test
    fun pagesLockedSentinelMapsToChapterLockedException() = runBlocking {
        val result = scraper(FakeInvoker { _, _ -> """{"locked":true}""" })
            .getChapterPages("https://wasm.example/ch/1")
        assertTrue(result.isFailure)
        assertTrue(
            "sentinel must surface typed ChapterLockedException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is ChapterLockedException
        )
    }

    @Test
    fun pagesMalformedSentinelVariantsKeepStrictValidation() = runBlocking {
        // locked:false / locked as string / unrelated object: NOT the
        // sentinel — strict pages validation still fails the result.
        for (json in listOf("""{"locked":false}""", """{"locked":"true"}""", """{"other":1}""")) {
            val result = scraper(FakeInvoker { _, _ -> json })
                .getChapterPages("https://wasm.example/ch/1")
            assertTrue("variant $json must fail", result.isFailure)
            assertTrue(
                "variant $json must be ScriptResultException, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is ScriptResultException
            )
        }
        // Extra keys beside locked:true still translate (forward-compat).
        val extra = scraper(FakeInvoker { _, _ -> """{"locked":true,"reason":"coin"}""" })
            .getChapterPages("https://wasm.example/ch/1")
        assertTrue(extra.exceptionOrNull() is ChapterLockedException)
        // Empty array remains a valid empty success (unchanged).
        val empty = scraper(FakeInvoker { _, _ -> "[]" })
            .getChapterPages("https://wasm.example/ch/1").getOrThrow()
        assertEquals(0, empty.size)
    }

    @Test
    fun browseCtxShapeOmitsNullOptionalsAndSortIsAlwaysPresent() = runBlocking {
        val invoker = FakeInvoker { _, _ -> "[]" }
        val scraper = scraper(invoker)

        scraper.browseManga(
            page = 2, genre = "Action", status = MangaStatus.ONGOING,
            type = MangaType.MANHWA, sortBy = SortBy.POPULARITY
        )
        val ctx = ctxOf(invoker.calls.last())
        assertEquals(2, ctx.get("page")?.asInt())
        assertEquals("Action", ctx.get("genre")?.asText())
        assertEquals("ONGOING", ctx.get("status")?.asText())
        assertEquals("MANHWA", ctx.get("type")?.asText())
        assertEquals("POPULARITY", ctx.get("sort")?.asText())

        // getMangaByGenre == browse with genre set and sort LATEST.
        scraper.getMangaByGenre("Drama", 3)
        val genreCtx = ctxOf(invoker.calls.last())
        assertEquals("Drama", genreCtx.get("genre")?.asText())
        assertEquals("LATEST", genreCtx.get("sort")?.asText())
        assertTrue(!genreCtx.has("status") && !genreCtx.has("type"))
    }

    @Test
    fun searchHappyPathMapsItems() = runBlocking {
        val invoker = FakeInvoker { _, _ ->
            """[{"id":"s0","slug":"s0","title":"Xen"},{"id":"s1","title":"Yen"}]"""
        }
        val items = scraper(invoker).searchManga("naruto", 1).getOrThrow()
        assertEquals(listOf("Xen", "Yen"), items.map { it.title })
        // slug falls back to id (shared validator rule).
        assertEquals("s1", items[1].slug)
        val ctx = ctxOf(invoker.calls.single())
        assertEquals("naruto", ctx.get("query")?.asText())
        assertEquals(1, ctx.get("page")?.asInt())
    }

    @Test
    fun genresHappyAbsentAndCancellationSemantics() = runBlocking {
        val happy = scraper(FakeInvoker { _, _ -> """["Action","Drama"]""" })
            .getGenres().getOrThrow()
        assertEquals(listOf("Action", "Drama"), happy)

        // Absent entry shape at the seam: ScriptResultException -> empty list.
        val absent = scraper(
            FakeInvoker { _, _ -> throw ScriptResultException("missing entry 'genres'") }
        ).getGenres()
        assertTrue(absent.isSuccess)
        assertEquals(emptyList<String>(), absent.getOrThrow())

        // Cancellation still escapes (never a swallowed empty list).
        var cancelled = false
        try {
            scraper(FakeInvoker { _, _ -> throw CancellationException("caller gone") })
                .getGenres()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue("cancellation must escape getGenres", cancelled)
    }

    @Test
    fun oversizeResultStringFailsBeforeMaterialisation() = runBlocking {
        val huge = "x".repeat(1_000_001)
        val invoker = FakeInvoker { _, _ -> """{"id":"a","title":"$huge"}""" }
        val result = scraper(invoker).getMangaDetail("a")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ScriptResultException)
    }

    @Test
    fun duplicateJsonKeysRejectedAtDecode() = runBlocking {
        val invoker = FakeInvoker { _, _ -> """{"id":"a","id":"b","title":"T"}""" }
        val result = scraper(invoker).getMangaDetail("a")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ScriptResultException)
    }

    @Test
    fun telemetrySampledPerEntryCall() = runBlocking {
        val telemetry = RecordingPluginTelemetry()
        val invoker = FakeInvoker { _, _ -> "[]" }
        scraper(invoker, telemetry).searchManga("q", 1)
        assertEquals(1, telemetry.scriptCalls.size)
        val sample = telemetry.scriptCalls.single()
        assertEquals("wasmpilot", sample.id)
        assertEquals("search", sample.entry)
        assertEquals(true, sample.success)
        assertEquals(1, sample.version)
    }

    // ─── Phase 8 additive ctx "config" ───────────────────────────────────────

    @Test
    fun configCarryingManifestAddsConfigObjectToCtx() = runBlocking {
        // The generic Madara guest reads its deviation axes (listPath,
        // chapter strategy, referer policy) from ctx.config; entries must
        // carry the manifest's exact string map, on every entry call.
        val manifest = WasmTestSupport.manifest().copy(
            config = mapOf(
                "listPath" to "/comics/",
                "chapterListStrategy" to "embedded",
                "imageRefererPolicy" to "chapter"
            )
        )
        val invoker = FakeInvoker { _, _ -> "[]" }
        val scraper = scraper(invoker, manifest = manifest)
        scraper.searchManga("q", 1)
        scraper.getGenres()

        assertEquals(2, invoker.calls.size)
        for (call in invoker.calls) {
            val ctx = ctxOf(call)
            val config = ctx.get("config")
            assertTrue("config object present", config != null && config.isObject)
            assertEquals("/comics/", config.get("listPath")?.asText())
            assertEquals("embedded", config.get("chapterListStrategy")?.asText())
            assertEquals("chapter", config.get("imageRefererPolicy")?.asText())
        }
    }

    @Test
    fun emptyConfigOmitsConfigKeyFromCtx() = runBlocking {
        // Existing guests (config = {}) must see the pre-Phase-8 ctx
        // shape byte-for-byte: no "config" key at all.
        val invoker = FakeInvoker { _, _ -> "[]" }
        val scraper = scraper(invoker)
        scraper.searchManga("q", 1)
        scraper.getGenres()

        assertEquals(2, invoker.calls.size)
        for (call in invoker.calls) {
            assertTrue(
                "config must be absent for empty manifest config: ${call.ctxJson}",
                !ctxOf(call).has("config")
            )
        }
    }

    @Test
    fun unknownGuestJsonShapeFailsNeverCrashes() = runBlocking {
        val invoker = FakeInvoker { _, _ -> "{\"entry\":4,\"input_len\":3}" }
        val result = scraper(invoker).searchManga("q", 1)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ScriptResultException)
    }

    // ─── Stellar flavour key hook (WASM route) ───────────────────────────────
    //
    // A flavour-flagged guest emits .bin slots but must never see key
    // material: WasmScraper fetches the chapter document app-side and
    // stores the per-chapter key BEFORE invoking entry 2 (the Coil
    // decrypt interceptor reads the store at image load). Failure is
    // swallowed (guest still invoked, logged); cancellation propagates
    // (guest never invoked); non-flavour manifests are untouched.

    private val flavourChapterUrl = "https://wasm.example/ch/1"

    private fun flavourManifest() = WasmTestSupport.manifest().copy(
        config = mapOf("stellarFlavourReader" to "true")
    )

    private fun flavourSettings(cookies: String?): SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(cookies)
    }

    /**
     * Stub app-side HTTP for the hook: GET serves the flavour chapter
     * document ("doc" event), POST admin-ajax serves [keyResponse]
     * ("key" event). [events] is shared with the fake invoker so the
     * doc → key → guest ordering is directly asserted.
     */
    private fun flavourDocClient(
        events: MutableList<String>,
        seen: MutableList<Request>,
        keyResponse: Pair<Int, ByteArray>
    ): OkHttpClient {
        val html = """
            <html><head><title>Chapter 1</title></head><body>
            <script>var flavorReaderData = {chapterId: 42, cdnNonce: "nonce-xyz", "nonce": "ajax-xyz"};</script>
            <img class="reader__page" data-cdn-url="https://cdn.wasm.example/p1.bin">
            </body></html>
        """.trimIndent()
        return OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                seen += req
                val (code, bytes, media) = when {
                    req.method == "POST" && req.url.encodedPath.endsWith("admin-ajax.php") -> {
                        events += "key"
                        Triple(keyResponse.first, keyResponse.second, "application/json")
                    }
                    else -> {
                        events += "doc"
                        Triple(200, html.toByteArray(Charsets.UTF_8), "text/html")
                    }
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("stub")
                    .body(bytes.toResponseBody(media.toMediaType()))
                    .build()
            }
            .build()
    }

    private fun flavourScraper(
        invoker: FakeInvoker,
        client: OkHttpClient,
        store: StellarKeyStore,
        fetcher: StellarFlavourKeyFetcher,
        manifest: PluginManifest = flavourManifest(),
        logs: MutableList<Triple<String, String, String>> = mutableListOf()
    ) = WasmScraper(
        sourceId = "wasmpilot",
        pluginDescriptor = manifest,
        invoker = invoker,
        telemetry = RecordingPluginTelemetry(),
        stellarKeyStore = store,
        stellarKeyFetcher = fetcher,
        chapterDocumentClient = client,
        logger = ScriptLogger { level, tag, msg -> logs += Triple(level, tag, msg) }
    )

    @Test
    fun flavourPagesFetchKeyBeforeGuestInvoke() = runBlocking {
        val events = mutableListOf<String>()
        val seen = mutableListOf<Request>()
        val keyBytes = ByteArray(16) { it.toByte() }
        val keyB64 = java.util.Base64.getEncoder().encodeToString(keyBytes)
        val client = flavourDocClient(
            events, seen,
            200 to """{"success":true,"data":{"key":"$keyB64"}}""".toByteArray(Charsets.UTF_8)
        )
        val store = StellarKeyStore()
        val invoker = FakeInvoker { _, _ ->
            events += "guest"
            """[{"url":"https://cdn.wasm.example/p1.bin"}]"""
        }
        val fetcher = StellarFlavourKeyFetcher(
            "https://wasm.example", flavourSettings("cf_clearance=test-cookie")
        )

        val pages = flavourScraper(invoker, client, store, fetcher)
            .getChapterPages(flavourChapterUrl).getOrThrow()

        // Store-before-return ordering: document, key POST, then guest.
        assertEquals(listOf("doc", "key", "guest"), events)
        assertEquals(listOf("https://cdn.wasm.example/p1.bin"), pages.map { it.url })
        assertTrue(store.get(flavourChapterUrl)?.contentEquals(keyBytes) == true)
        // Both app-side calls ride on the gated client with solver cookies.
        val keyReq = seen.first { it.method == "POST" }
        assertEquals("cf_clearance=test-cookie", keyReq.header("Cookie"))
        val docReq = seen.first { it.method == "GET" }
        assertEquals("cf_clearance=test-cookie", docReq.header("Cookie"))
    }

    @Test
    fun flavourKeyFailureSwallowedGuestStillInvoked() = runBlocking {
        val events = mutableListOf<String>()
        val seen = mutableListOf<Request>()
        val logs = mutableListOf<Triple<String, String, String>>()
        val client = flavourDocClient(
            events, seen,
            403 to "<html><title>Just a moment...</title></html>".toByteArray(Charsets.UTF_8)
        )
        val store = StellarKeyStore()
        val invoker = FakeInvoker { _, _ ->
            events += "guest"
            """[{"url":"https://cdn.wasm.example/p1.bin"}]"""
        }
        val fetcher = StellarFlavourKeyFetcher(
            "https://wasm.example", flavourSettings("cf_clearance=test-cookie")
        )

        val result = flavourScraper(invoker, client, store, fetcher, logs = logs)
            .getChapterPages(flavourChapterUrl)

        // Fail-open exactly like the descriptor base: slots still serve.
        assertTrue("guest pages must still return, got $result", result.isSuccess)
        assertEquals(listOf("https://cdn.wasm.example/p1.bin"), result.getOrThrow().map { it.url })
        assertEquals(listOf("doc", "key", "guest"), events)
        assertTrue(store.get(flavourChapterUrl) == null)
        assertTrue(
            "swallowed key failure must be logged",
            logs.any { it.first == "warn" && it.second == "wasm:wasmpilot" && it.third.contains("stellar flavour key") }
        )
    }

    @Test
    fun nonFlavourManifestDoesNotFetchKey() = runBlocking {
        // Fully wired hook, unflagged manifest: zero app-side network
        // calls — the gate is the signed config, not the wiring.
        val events = mutableListOf<String>()
        val seen = mutableListOf<Request>()
        val client = flavourDocClient(events, seen, 200 to "{}".toByteArray(Charsets.UTF_8))
        val store = StellarKeyStore()
        val invoker = FakeInvoker { _, _ ->
            events += "guest"
            """[{"url":"https://cdn.wasm.example/p1.bin"}]"""
        }
        val fetcher = StellarFlavourKeyFetcher(
            "https://wasm.example", flavourSettings("cf_clearance=test-cookie")
        )

        val pages = flavourScraper(
            invoker, client, store, fetcher, manifest = WasmTestSupport.manifest()
        ).getChapterPages(flavourChapterUrl).getOrThrow()

        assertEquals(listOf("guest"), events)
        assertTrue(seen.isEmpty())
        assertEquals(1, pages.size)
        assertTrue(store.get(flavourChapterUrl) == null)
    }

    @Test
    fun flavourKeyCancellationPropagatesAndGuestNotInvoked() = runBlocking {
        val invoker = FakeInvoker { _, _ -> "[]" }
        val cancelling = object : StellarFlavourKeyFetcher(
            "https://wasm.example", mockk<SettingsRepository>(relaxed = true)
        ) {
            override suspend fun fetchChapterDocument(
                client: OkHttpClient, chapterUrl: String
            ): Document = throw CancellationException("caller gone")
        }

        var cancelled = false
        try {
            flavourScraper(invoker, OkHttpClient(), StellarKeyStore(), cancelling)
                .getChapterPages(flavourChapterUrl)
        } catch (e: CancellationException) {
            cancelled = true
        }

        assertTrue("cancellation must escape getChapterPages", cancelled)
        assertTrue("guest must not be invoked after cancellation", invoker.calls.isEmpty())
    }
}
