package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
