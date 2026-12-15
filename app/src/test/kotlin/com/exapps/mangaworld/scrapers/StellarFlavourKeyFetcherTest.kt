package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.plugins.CappedBytes
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Shared flavour key fetcher ([StellarFlavourKeyFetcher]) — the extraction
 * of `MangaReaderBaseScraper.fetchCdnKey` + nonce regexes. Mirrors the
 * descriptor-path pin `flavourKeyFetchCarriesSolverCookiesAndStoresKey`
 * (MangaReaderThemeFixtureTest) at the helper seam both routes now share:
 * the key POST must carry the solver cookies (without them a CF-gated
 * flavour source 403s the POST and its `.bin` pages stay undecryptable),
 * store the validated 16-byte key, and throw on endpoint deviations for
 * the caller to swallow.
 */
class StellarFlavourKeyFetcherTest {

    private val chapterUrl = "https://stellarsaber.pro/chapter/wistoria-71/"
    private val baseUrl = "https://stellarsaber.pro"

    private val flavourHtml = """
        <html><head><title>Wistoria 71</title></head><body>
        <script>var flavorReaderData = {chapterId: 12345, cdnNonce: "nonce-abc", "nonce": "ajaxnonce"};</script>
        <img class="reader__page" data-cdn-url="https://cdn-stellarsaber.com/stellar-cdn/manga/wistoria/71/hash1/hash1.bin" src="data:image/gif;base64,AAAA">
        </body></html>
    """.trimIndent()

    private fun stubSettings(cookies: String?): SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(cookies)
    }

    private fun stubClient(
        handler: (Request) -> Pair<Int, ByteArray>
    ): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val req = chain.request()
            val (code, bytes) = handler(req)
            val media = if (req.url.encodedPath.endsWith("admin-ajax.php")) {
                "application/json"
            } else {
                "text/html"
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

    @Test
    fun keyPostCarriesSolverCookiesAndStoresKey() = runBlocking {
        val keyBytes = ByteArray(16) { it.toByte() }
        val keyB64 = java.util.Base64.getEncoder().encodeToString(keyBytes)
        val doc = Jsoup.parse(flavourHtml, baseUrl)
        val seen = mutableListOf<Request>()
        val bodies = mutableListOf<String>()
        val client = stubClient { req ->
            seen += req
            bodies += req.body?.let { val b = Buffer(); it.writeTo(b); b.readUtf8() } ?: ""
            200 to """{"success":true,"data":{"key":"$keyB64"}}""".toByteArray(Charsets.UTF_8)
        }
        val store = StellarKeyStore()
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        val stored = fetcher.fetchKeyIntoStore(client, store, chapterUrl, doc)

        assertTrue(stored)
        val keyReq = seen.single()
        assertEquals("POST", keyReq.method)
        assertEquals("cf_clearance=test-cookie", keyReq.header("Cookie"))
        assertEquals(chapterUrl, keyReq.header("Referer"))
        val body = bodies.single()
        assertTrue("multipart must carry the flavour action", body.contains("flavor_cdn_get_key"))
        assertTrue("multipart must carry the chapter id", body.contains("12345"))
        assertTrue("multipart must carry the cdn nonce", body.contains("nonce-abc"))
        assertTrue("multipart must carry the ajax nonce", body.contains("ajaxnonce"))
        assertTrue(store.get(chapterUrl)?.contentEquals(keyBytes) == true)
    }

    @Test
    fun keyEndpointDeviationThrowsAndStoresNothing() = runBlocking {
        // A CF interstitial (non-JSON body) is the historical failure
        // shape: the helper throws (error()) and the caller swallows —
        // the store must stay empty, never holding a partial key.
        val doc = Jsoup.parse(flavourHtml, baseUrl)
        val client = stubClient {
            403 to "<html><title>Just a moment...</title></html>".toByteArray(Charsets.UTF_8)
        }
        val store = StellarKeyStore()
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        var threw = false
        try {
            fetcher.fetchKeyIntoStore(client, store, chapterUrl, doc)
        } catch (e: IllegalStateException) {
            threw = true
        }

        assertTrue("non-JSON key response must throw for the caller to swallow", threw)
        assertTrue(store.get(chapterUrl) == null)
    }

    @Test
    fun missingNonceInputsSkipPostAndReturnFalse() = runBlocking {
        val doc = Jsoup.parse("<html><body><p>plain chapter page</p></body></html>", baseUrl)
        val seen = mutableListOf<Request>()
        val client = stubClient { req ->
            seen += req
            200 to "{}".toByteArray(Charsets.UTF_8)
        }
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        val stored = fetcher.fetchKeyIntoStore(client, StellarKeyStore(), chapterUrl, doc)

        assertFalse(stored)
        assertTrue("no nonce inputs must mean no network call", seen.isEmpty())
    }

    /** Counting source: generates bytes on the fly, never materialises [total]. */
    private class GeneratingSource(private val total: Long) : Source {
        var produced: Long = 0
            private set

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (produced >= total) return -1L
            val count = minOf(byteCount, total - produced, 8192L).toInt()
            sink.write(ByteArray(count) { 'a'.code.toByte() })
            produced += count
            return count.toLong()
        }

        override fun close() {}

        override fun timeout(): Timeout = Timeout.NONE
    }

    private fun generatingBody(source: GeneratingSource, mediaType: String): ResponseBody =
        object : ResponseBody() {
            override fun contentType(): MediaType = mediaType.toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = source.buffer()
        }

    @Test
    fun capsAreFiveMegabytesHtmlAndSixtyFourKilobytesKeyJson() {
        assertEquals(5L * 1024L * 1024L, StellarFlavourKeyFetcher.MAX_HTML_BYTES)
        assertEquals(64L * 1024L, StellarFlavourKeyFetcher.MAX_KEY_BYTES)
    }

    @Test
    fun oversizedChapterDocumentThrowsAtCapWithoutDrainingStream() = runBlocking {
        val source = GeneratingSource(StellarFlavourKeyFetcher.MAX_HTML_BYTES + 1024L * 1024L)
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("stub")
                    .body(generatingBody(source, "text/html"))
                    .build()
            }
            .build()
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        try {
            fetcher.fetchChapterDocument(client, chapterUrl)
            fail("oversized chapter document must throw CappedBytes.TooLarge")
        } catch (e: CappedBytes.TooLarge) {
            // Expected: the capped read stops at the cap.
        }

        assertTrue("read must pass the cap before refusing", source.produced > StellarFlavourKeyFetcher.MAX_HTML_BYTES)
        assertTrue(
            "reads must stop at the cap, not drain the body",
            source.produced <= StellarFlavourKeyFetcher.MAX_HTML_BYTES + 64L * 1024L
        )
    }

    @Test
    fun oversizedKeyJsonIsRefusedAtCap() = runBlocking {
        val doc = Jsoup.parse(flavourHtml, baseUrl)
        val client = stubClient {
            200 to ByteArray((StellarFlavourKeyFetcher.MAX_KEY_BYTES + 1024L).toInt()) { 'a'.code.toByte() }
        }
        val store = StellarKeyStore()
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        try {
            fetcher.fetchKeyIntoStore(client, store, chapterUrl, doc)
            fail("oversized key JSON must throw CappedBytes.TooLarge")
        } catch (e: CappedBytes.TooLarge) {
            // Expected: refused at the cap, nothing stored.
        }

        assertTrue(store.get(chapterUrl) == null)
    }

    @Test
    fun chapterDocumentFetchCarriesSolverCookies() = runBlocking {
        // The WASM trigger's app-side document fetch: solver cookies and
        // the chapter-path Referer must ride along (same CF gate as the
        // descriptor fetchDocument), and the parsed document must expose
        // the flavour nonce inputs.
        val seen = mutableListOf<Request>()
        val client = stubClient { req ->
            seen += req
            200 to flavourHtml.toByteArray(Charsets.UTF_8)
        }
        val fetcher = StellarFlavourKeyFetcher(baseUrl, stubSettings("cf_clearance=test-cookie"))

        val doc = fetcher.fetchChapterDocument(client, chapterUrl)

        val req = seen.single()
        assertEquals("cf_clearance=test-cookie", req.header("Cookie"))
        assertEquals("$baseUrl/", req.header("Referer"))
        assertTrue(doc.outerHtml().contains("cdnNonce"))
        assertEquals("Wistoria 71", doc.title())
    }
}
