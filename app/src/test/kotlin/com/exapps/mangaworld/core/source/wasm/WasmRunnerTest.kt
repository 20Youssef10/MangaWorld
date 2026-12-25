package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.guesthost.GuestCompileException
import com.exapps.mangaworld.core.source.guesthost.GuestException
import com.exapps.mangaworld.core.source.guesthost.GuestQuotaExceededException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Train A slice 1: `WasmRunner` over the v2 contract guest (freeze §1 ABI,
 * packed ptr-low/len-high). Covers the factory load gate (cap + pin +
 * shape), entry happy paths incl. Arabic UTF-8 through the real bridge
 * (fetch → parse → select host-side), fresh-instance isolation, the
 * interrupt timeout path with pool reuse, and the guest-memory quota.
 */
class WasmRunnerTest {

    @Before
    fun clear() = WasmTestSupport.clearLogs()

    private fun factory(fetcher: WasmTestSupport.FakeWasmFetcher): WasmRunnerFactory =
        WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )

    // ─── factory load gate ───────────────────────────────────────────────────

    @Test
    fun factoryAcceptsContractGuestWithCorrectPin() {
        val result = factory(WasmTestSupport.FakeWasmFetcher())
            .create(WasmTestSupport.manifest(), WasmTestSupport.guestBytes(), WasmTestSupport.guestSha256())
        assertTrue("expected success, got $result", result.isSuccess)
    }

    @Test
    fun factoryRejectsHashMismatchOversizeAndGarbage() {
        val f = factory(WasmTestSupport.FakeWasmFetcher())
        val bytes = WasmTestSupport.guestBytes()

        val mismatch = f.create(WasmTestSupport.manifest(), bytes, "0".repeat(64))
        assertTrue(mismatch.isFailure)
        assertTrue(mismatch.exceptionOrNull() is GuestException)

        val oversize = ByteArray(WasmContract.WASM_MAX_BYTES + 1)
        val tooBig = f.create(
            WasmTestSupport.manifest(),
            oversize,
            WasmRunnerFactory.sha256Hex(oversize)
        )
        assertTrue(tooBig.isFailure)

        val garbage = "not a wasm module".toByteArray(Charsets.UTF_8)
        val bad = f.create(
            WasmTestSupport.manifest(),
            garbage,
            WasmRunnerFactory.sha256Hex(garbage)
        )
        assertTrue(bad.isFailure)
        assertTrue(
            "expected GuestCompileException, got ${bad.exceptionOrNull()}",
            bad.exceptionOrNull() is GuestCompileException
        )
    }

    // ─── entry happy paths through the real bridge ───────────────────────────

    @Test
    fun detailEntryFetchesParsesAndSelectsArabicTitle() = runBlocking {
        val url = "https://wasm.example/manga/one"
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf(
                url to "<html><body><h1>مانجا الناروتو Naruto</h1></body></html>".toByteArray(Charsets.UTF_8)
            )
        )
        val dispatcher = WasmTestSupport.newDispatcher()
        val runner = WasmTestSupport.newRunner(fetcher = fetcher, dispatcher = dispatcher)
        val ctx = "{\"baseUrl\":\"https://wasm.example\",\"slug\":\"$url\"}"

        val out = runner.invoke(WasmContract.ENTRY_DETAIL, ctx, 15_000)

        assertEquals("{\"entry\":1,\"titles\":[\"مانجا الناروتو Naruto\"]}", out)
        assertEquals("GET", fetcher.seen.single().method)
        assertEquals(url, fetcher.seen.single().url)
        // The guest's mw_log crossed with the slug bytes as the message.
        assertTrue(WasmTestSupport.logs.any { it.first == "info" && it.third == url })
    }

    @Test
    fun detailEntryFetchErrorSurfacesAsGuestCodedJson() = runBlocking {
        val url = "https://wasm.example/manga/gone"
        val fetcher = WasmTestSupport.FakeWasmFetcher(defaultStatus = 404)
        val runner = WasmTestSupport.newRunner(
            fetcher = fetcher,
            dispatcher = WasmTestSupport.newDispatcher()
        )
        val ctx = "{\"baseUrl\":\"https://wasm.example\",\"slug\":\"$url\"}"

        val out = runner.invoke(WasmContract.ENTRY_DETAIL, ctx, 15_000)

        // Guest caught MW_ERR_HTTP (2) from the mw_fetch sentinel and
        // reported it (freeze §1.3 recover-after-import-error semantics).
        assertEquals("{\"entry\":1,\"error_stage\":2,\"error_code\":2}", out)
    }

    @Test
    fun pagesEntryAbsolutisesImgSrcsAndResolvesNext() = runBlocking {
        val url = "https://wasm.example/chapter/1"
        val html = "<html><body>" +
            "<img src=\"/p1.jpg\">" +
            "<img src=\"https://cdn.wasm.example/p2.jpg\">" +
            "</body></html>"
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf(url to html.toByteArray(Charsets.UTF_8))
        )
        val runner = WasmTestSupport.newRunner(
            fetcher = fetcher,
            dispatcher = WasmTestSupport.newDispatcher()
        )
        val ctx = "{\"baseUrl\":\"https://wasm.example\",\"chapterUrl\":\"$url\"}"

        val out = runner.invoke(WasmContract.ENTRY_PAGES, ctx, 15_000)

        assertEquals(
            "{\"entry\":2,\"pages\":[\"https://wasm.example/p1.jpg\"," +
                "\"https://cdn.wasm.example/p2.jpg\"],\"next\":\"https://wasm.example/next-chapter\"}",
            out
        )
    }

    @Test
    fun searchEntryExtractsSuggestionValues() = runBlocking {
        val runner = WasmTestSupport.newRunner(
            fetcher = WasmTestSupport.FakeWasmFetcher(),
            dispatcher = WasmTestSupport.newDispatcher()
        )
        val ctx = "{\"suggestions\":[{\"value\":\"Naruto Gaiden\"},{\"value\":\"Naruto\"}]}"

        val out = runner.invoke(WasmContract.ENTRY_SEARCH, ctx, 15_000)

        assertEquals("{\"entry\":3,\"suggestions\":[\"Naruto Gaiden\",\"Naruto\"],\"count\":2}", out)
    }

    // ─── fresh instance per call: no guest-global leak ───────────────────────

    @Test
    fun freshInstancePerCallIsolatesGuestState() = runBlocking {
        val urlA = "https://wasm.example/manga/a"
        val urlB = "https://wasm.example/manga/b"
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf(
                urlA to "<h1>Alpha</h1>".toByteArray(Charsets.UTF_8),
                urlB to "<h1>Beta</h1>".toByteArray(Charsets.UTF_8)
            )
        )
        val runner = WasmTestSupport.newRunner(
            fetcher = fetcher,
            dispatcher = WasmTestSupport.newDispatcher()
        )
        fun ctx(url: String) = "{\"baseUrl\":\"https://wasm.example\",\"slug\":\"$url\"}"

        val firstA = runner.invoke(WasmContract.ENTRY_DETAIL, ctx(urlA), 15_000)
        val outB = runner.invoke(WasmContract.ENTRY_DETAIL, ctx(urlB), 15_000)
        val secondA = runner.invoke(WasmContract.ENTRY_DETAIL, ctx(urlA), 15_000)

        assertEquals("{\"entry\":1,\"titles\":[\"Alpha\"]}", firstA)
        assertEquals("{\"entry\":1,\"titles\":[\"Beta\"]}", outB)
        // Bump-arena/global state from earlier calls must not leak: the
        // repeat of A is byte-identical to the first A.
        assertEquals(firstA, secondA)
    }

    // ─── genres degradation (freeze §1.4) ────────────────────────────────────

    @Test
    fun genresHappyPathAndAbsentTrapDegradesToEmptyArray() = runBlocking {
        val runner = WasmTestSupport.newRunner(
            fetcher = WasmTestSupport.FakeWasmFetcher(),
            dispatcher = WasmTestSupport.newDispatcher()
        )

        val happy = runner.invoke(WasmContract.ENTRY_GENRES, "{\"baseUrl\":\"https://wasm.example\"}", 15_000)
        assertEquals("{\"entry\":5,\"genres\":[\"Action\",\"Drama\"]}", happy)

        val absent = runner.invoke(WasmContract.ENTRY_GENRES, "{\"absent\":true}", 15_000)
        assertEquals("[]", absent)
    }

    // ─── interrupt timeout (spike gate B, pool reuse) ────────────────────────

    @Test
    fun infiniteLoopTimesOutByInterruptionAndPoolStaysUsable() = runBlocking {
        val runner = WasmTestSupport.newRunner(
            fetcher = WasmTestSupport.FakeWasmFetcher(),
            dispatcher = WasmTestSupport.newDispatcher()
        )
        val started = System.nanoTime()
        try {
            runner.invoke(WasmContract.ENTRY_GENRES, "{\"spin\":true}", 1_500)
            fail("expected a guest timeout")
        } catch (e: GuestTimeoutException) {
            // Wave 2 contract: guest timeouts surface as GuestTimeoutException
            // by design (non-cancellation failure so repository cache fallback
            // engages) — see isGuestTimeoutCancellation in WasmRunner.
        } catch (e: CancellationException) {
            throw AssertionError("expected GuestTimeoutException, got ${e.javaClass.simpleName}")
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("spin timeout took ${elapsedMs}ms (budget 1.5s + slack)", elapsedMs < 15_000)

        // The interrupted thread was returned to the pool usable (interrupt
        // flag cleared): a normal call on the same runner succeeds at once.
        val out = runner.invoke(WasmContract.ENTRY_BROWSE, "{\"page\":1}", 15_000)
        assertTrue(out, out.contains("\"entry\":4"))
    }

    // ─── quotas at the runner boundary ───────────────────────────────────────

    @Test
    fun oversizeCtxHitsGuestMemoryCapAsQuota() = runBlocking {
        val runner = WasmTestSupport.newRunner(
            fetcher = WasmTestSupport.FakeWasmFetcher(),
            dispatcher = WasmTestSupport.newDispatcher()
        )
        // 6 MB of ctx cannot fit the fixture guest's 4 MiB arena: mw_alloc
        // returns 0 and the runner maps it to a quota failure (freeze §1.4).
        val ctx = "{\"data\":\"" + "x".repeat(6_000_000) + "\"}"
        try {
            runner.invoke(WasmContract.ENTRY_BROWSE, ctx, 30_000)
            fail("expected GuestQuotaExceededException")
        } catch (e: GuestQuotaExceededException) {
            assertTrue((e.message ?: "").contains("memory cap"))
        }
    }

    @Test
    fun unknownEntryIdIsBridgeError() = runBlocking {
        val runner = WasmTestSupport.newRunner(
            fetcher = WasmTestSupport.FakeWasmFetcher(),
            dispatcher = WasmTestSupport.newDispatcher()
        )
        try {
            runner.invoke(99, "{}", 5_000)
            fail("expected GuestBridgeException")
        } catch (e: com.exapps.mangaworld.core.source.guesthost.GuestBridgeException) {
            assertTrue((e.message ?: "").contains("unknown wasm entry"))
        }
    }
}
