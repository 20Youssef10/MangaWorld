package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.data.remote.scraper.MangaReaderBaseScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.domain.model.MangaItem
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Through-the-scraper MangaReader coverage (F1/F2): [parseMangaCards] is the
 * production card parser shared by HIJALA/LAVASCANS/STELLARSABER, exposed here
 * through a thin test subclass — no logic re-implemented in the test.
 */
class MangaReaderThemeFixtureTest {

    private class ExposedScraper : MangaReaderBaseScraper(
        OkHttpClient(),
        "hijala",
        "https://hijala.com",
        mockk<SettingsRepository>(relaxed = true)
    ) {
        fun cards(doc: Document): List<MangaItem> = parseMangaCards(doc)
    }

    private val scraper = ExposedScraper()

    private fun cardsDoc() = Jsoup.parse(
        javaClass.getResource("/scrapers/mangareader_cards_sample.html")!!.readText(),
        "https://hijala.com"
    )

    @Test
    fun `real parser extracts both cards`() {
        val cards = scraper.cards(cardsDoc())

        assertEquals(2, cards.size)
        assertTrue(cards.all { it.source == SourceId("hijala") })
    }

    @Test
    fun `query strings are stripped from slugs through real parser`() {
        val cards = scraper.cards(cardsDoc()).associateBy { it.title }

        // /manga/naruto/?ref=search must not leak "?ref=search" into the slug.
        assertEquals("naruto", cards["ناروتو"]?.slug)
        assertEquals("solo-leveling", cards["سولو ليفلينج"]?.slug)
    }

    @Test
    fun `covers resolve to absolute http urls through real parser`() {
        val cards = scraper.cards(cardsDoc())

        assertTrue(cards.all { it.coverUrl.startsWith("https://hijala.com/") })
    }

    @Test
    fun `padded cover attrs are trimmed through real parser`() {
        // Live-audit evidence (2026-12-12): cover data-src/src values carry
        // leading whitespace on Madara/MangaReader-family sites; the stored
        // coverUrl must be the trimmed value (placeholder data: still skipped).
        val doc = Jsoup.parse(
            """
            <html><body>
            <div class="listupd"><div class="bs"><div class="bsx">
              <a href="https://hijala.com/naruto/"><img data-src="  https://hijala.com/wp-content/uploads/naruto.jpg " src="data:image/gif;base64,AAAA"></a>
              <div class="tt">ناروتو</div>
            </div></div></div>
            </body></html>
            """.trimIndent(),
            "https://hijala.com"
        )
        val cards = scraper.cards(doc)
        assertEquals(1, cards.size)
        assertEquals("https://hijala.com/wp-content/uploads/naruto.jpg", cards[0].coverUrl)
    }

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
    fun readerPagesUpgradeDeclaredHttpDataSrcToHttps() = runBlocking {
        // Audit §1 (hijala): reader data-src/src are http:// on the
        // DECLARED host. Extraction must upgrade the scheme for declared
        // hosts — cleartext can never load in Coil (user report:
        // hijala chapter images fail on the 10.0.0 train).
        val html = """
            <html><head><title>Solo Leveling 179</title></head><body>
            <div id="readerarea">
              <img class="ts-main-image" data-src="http://hijala.com/wp-content/uploads/manga/abc/image_0.jpg" src="https://hijala.com/wp-content/themes/mangareader/assets/img/readerarea.svg">
              <img class="ts-main-image" src="http://hijala.com/wp-content/uploads/manga/abc/image_1.jpg">
            </div>
            </body></html>
        """.trimIndent()
        val client = stubClient { 200 to html.toByteArray(Charsets.UTF_8) }
        val hijala = MangaReaderBaseScraper(
            client, "hijala", "https://hijala.com", stubSettings(null)
        )
        val pages = hijala.getChapterPages("https://hijala.com/solo-leveling-179/").getOrThrow()

        assertEquals(
            listOf(
                "https://hijala.com/wp-content/uploads/manga/abc/image_0.jpg",
                "https://hijala.com/wp-content/uploads/manga/abc/image_1.jpg"
            ),
            pages.map { it.url }
        )
    }

    @Test
    fun detailCoverAndTitleComeFromMangaInfoThumbHijala() = runBlocking {
        // Sequential cover/title priority through the REAL detail path over
        // the captured hijala fixture: `.manga-info .thumb img` (data-src)
        // and `h1.entry-title` must win.
        val detailHtml = javaClass.getResource("/scrapers/hijala_detail.html")!!.readText()
        val client = stubClient { req ->
            if (req.url.encodedPath == "/solo-leveling/") {
                200 to detailHtml.toByteArray(Charsets.UTF_8)
            } else {
                404 to ByteArray(0)
            }
        }
        val detail = MangaReaderBaseScraper(client, "hijala", "https://hijala.com", stubSettings(null))
            .getMangaDetail("solo-leveling").getOrThrow()

        assertEquals("Solo Leveling", detail.title)
        assertEquals(
            "https://hijala.com/wp-content/uploads/2024/10/image.webp",
            detail.coverUrl
        )
    }

    @Test
    fun searchFallsBackToListPathWhenPrimary404s() = runBlocking {
        // Primary root search shape 404s on device (WAF); the listPath
        // shape must be probed before the search fails. The captured
        // cards sample carries the production `.listupd .bsx` markup.
        val cardsHtml = javaClass.getResource("/scrapers/mangareader_cards_sample.html")!!.readText()
        val client = stubClient { req ->
            if (req.url.encodedPath == "/manga/") {
                200 to cardsHtml.toByteArray(Charsets.UTF_8)
            } else {
                404 to ByteArray(0)
            }
        }
        val results = MangaReaderBaseScraper(client, "hijala", "https://hijala.com", stubSettings(null))
            .searchManga("naruto", 1).getOrThrow()

        assertEquals(2, results.size)
    }

    @Test
    fun flavourKeyFetchCarriesSolverCookiesAndStoresKey() = runBlocking {
        // User report: stellarsaber "fully broken although CF challenge
        // cleared". The flavour key POST (admin-ajax) sits behind the
        // same CF gate as the chapter page; without the solver cookie it
        // draws an interstitial (non-JSON → refused → slots keyless →
        // .bin undecryptable). The fetch must carry the stored cookies.
        val keyBytes = ByteArray(16) { it.toByte() }
        val keyB64 = java.util.Base64.getEncoder().encodeToString(keyBytes)
        val html = """
            <html><head><title>Wistoria 71</title></head><body>
            <script>var flavorReaderData = {chapterId: 12345, cdnNonce: "nonce-abc", "nonce": "ajaxnonce"};</script>
            <img class="reader__page" data-cdn-url="https://cdn-stellarsaber.com/stellar-cdn/manga/wistoria/71/hash1/hash1.bin" src="data:image/gif;base64,AAAA">
            <img class="reader__page" data-cdn-url="https://cdn-stellarsaber.com/stellar-cdn/manga/wistoria/71/hash2/hash2.bin" src="data:image/gif;base64,AAAA">
            </body></html>
        """.trimIndent()
        val seen = mutableListOf<Request>()
        val client = stubClient { req ->
            seen += req
            if (req.url.encodedPath.endsWith("admin-ajax.php")) {
                200 to """{"success":true,"data":{"key":"$keyB64"}}""".toByteArray(Charsets.UTF_8)
            } else {
                200 to html.toByteArray(Charsets.UTF_8)
            }
        }
        val store = StellarKeyStore()
        val stellar = object : MangaReaderBaseScraper(
            client, "stellarsaber", "https://stellarsaber.pro", stubSettings("cf_clearance=test-cookie")
        ) {
            override fun isStellarFlavourReader(): Boolean = true
            override fun stellarKeyStore(): StellarKeyStore = store
        }
        val chapterUrl = "https://stellarsaber.pro/chapter/wistoria-71/"
        val pages = stellar.getChapterPages(chapterUrl).getOrThrow()

        assertEquals(2, pages.size)
        assertTrue(pages.all { it.url.endsWith(".bin") })
        val keyReq = seen.first { it.url.encodedPath.endsWith("admin-ajax.php") }
        assertEquals("cf_clearance=test-cookie", keyReq.header("Cookie"))
        assertTrue(store.get(chapterUrl)!!.contentEquals(keyBytes))
    }
}
