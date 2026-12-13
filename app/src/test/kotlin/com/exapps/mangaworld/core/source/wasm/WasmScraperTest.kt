package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
}
