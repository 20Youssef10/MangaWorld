package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.data.remote.scraper.MadaraBaseScraper
import com.exapps.mangaworld.core.data.remote.scraper.SourceHttpException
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
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Through-the-scraper Madara coverage (F1/F2): every assertion drives the
 * REAL [MadaraBaseScraper] parser over a realistic captured-style fixture —
 * lazy `data-src` covers, `data:` placeholders, Arabic chapter labels with
 * trailing noise, Arabic dates. A selector/regex drift that breaks the 7
 * Madara-family sources fails here instead of passing silently.
 *
 * Fixture acts as LEKMANGA (mangalik.net), the migrated-domain Madara source.
 */
class MadaraFamilyFixtureTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private val scraper = MadaraBaseScraper(
        OkHttpClient(),
        "lekmanga",
        "https://mangalik.net",
        settings
    )

    private fun detailDoc() = Jsoup.parse(
        javaClass.getResource("/scrapers/madara_detail_sample.html")!!.readText(),
        "https://mangalik.net"
    )

    @Test
    fun `real parser extracts all chapters from fixture`() {
        val chapters = detailDoc().select(".listing-chapters_wrap li")
            .mapNotNull { scraper.parseChapterLi(it, "one-piece") }

        assertEquals(3, chapters.size)
    }

    @Test
    fun `first number wins over trailing noise through real parser`() {
        val chapters = detailDoc().select(".listing-chapters_wrap li")
            .mapNotNull { scraper.parseChapterLi(it, "one-piece") }
            .associateBy { it.number }

        // "الفصل 12 : 3 وحوش" must stay 12, not 123 (the old gluing bug).
        assertNotNull(chapters[12f])
        assertNull(chapters[123f])
        assertNotNull(chapters[11.5f])
    }

    @Test
    fun `chapter hrefs resolve absolute through real parser`() {
        val chapters = detailDoc().select(".listing-chapters_wrap li")
            .mapNotNull { scraper.parseChapterLi(it, "one-piece") }

        assertTrue(chapters.all { it.url.startsWith("https://mangalik.net/manga/one-piece/") })
        assertTrue(chapters.all { it.mangaId == "lekmanga_one-piece" })
    }

    @Test
    fun `arabic dates parse through real parser`() {
        val chapters = detailDoc().select(".listing-chapters_wrap li")
            .mapNotNull { scraper.parseChapterLi(it, "one-piece") }
            .sortedByDescending { it.number }

        assertEquals("12 يناير 2024", chapters[0].dateText)
        assertNotNull(chapters[0].date)
        assertTrue(chapters[0].date!! > 0L)
    }

    @Test
    fun `chapter title strips the arabic prefix through real parser`() {
        val chapters = detailDoc().select(".listing-chapters_wrap li")
            .mapNotNull { scraper.parseChapterLi(it, "one-piece") }
            .associateBy { it.number }

        // "الفصل 12 : 3 وحوش" → title keeps the non-numeric residue, prefix gone.
        val title = chapters[12f]?.title.orEmpty()
        assertTrue(!title.contains("الفصل"))
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readerPagesTrimPaddedAttrsAndSkipPaddedPlaceholders() = runTest {
        // Live-audit evidence (2026-12-12): reader src/data-src values on
        // Madara-family sites carry leading spaces/tabs/newlines. Trimming
        // must happen BEFORE the data: placeholder guard and startsWith
        // checks, or padded placeholders leak and padded URLs poison DTOs.
        val html = """
            <html><head><title>سبايدر مانجا 1</title></head><body>
            <div class="reading-content">
              <div class="page-break"><img data-src="  https://mangalik.net/wp-content/uploads/p1.jpg  " src="data:image/gif;base64,AAAA"></div>
              <div class="page-break"><img data-src=" data:image/gif;base64,BBBB" src="https://mangalik.net/wp-content/uploads/p2.jpg"></div>
              <div class="page-break"><img src="	https://mangalik.net/wp-content/uploads/p3.jpg
"></div>
            </div>
            </body></html>
        """.trimIndent()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("stub")
                    .body(html.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
        val pages = MadaraBaseScraper(client, "lekmanga", "https://mangalik.net", settings)
            .getChapterPages("https://mangalik.net/manga/one-piece/1/").getOrThrow()
        assertEquals(
            listOf(
                "https://mangalik.net/wp-content/uploads/p1.jpg",
                "https://mangalik.net/wp-content/uploads/p2.jpg",
                "https://mangalik.net/wp-content/uploads/p3.jpg"
            ),
            pages.map { it.url }
        )
    }

    private fun stubClientByPath(
        handler: (method: String, path: String) -> Pair<Int, String>
    ): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val req = chain.request()
            val (code, body) = handler(req.method, req.url.encodedPath)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("stub")
                .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                .build()
        }
        .build()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detailCoverAndTitleDoNotTakeHeaderLogoOrBadgeAsq3() = runTest {
        // Live evidence (2026-12-12, raw + fixtures): the header logo is
        // `img.img-responsive` BEFORE `.summary_image` in DOM order, so the
        // old comma-union selectFirst extracted the site logo as the cover;
        // and the `.post-title` container (badge span "3asq" + bare h1)
        // preceded its h1, so the union title was "3asq One Piece" while
        // lists showed "One Piece". Sequential priority must fix both.
        val detailHtml = javaClass.getResource("/scrapers/asq3_detail.html")!!.readText()
        val client = stubClientByPath { _, path ->
            if (path == "/manga/one-piece/") 200 to detailHtml else 404 to ""
        }
        val detail = MadaraBaseScraper(client, "asq3", "https://3asq.online", settings)
            .getMangaDetail("one-piece").getOrThrow()

        assertEquals("One Piece", detail.title)
        assertEquals(
            "https://3asq.online/wp-content/uploads/2019/04/v1-1.jpg",
            detail.coverUrl
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detailCoverIsSummaryImageNotSiteLogoLekmangaOnline() = runTest {
        // orgmanga fork: header logo `sky.../app/orgmanga/mangalek.png`
        // (img-responsive) precedes the real `.summary_image` cover.
        val detailHtml = javaClass.getResource("/scrapers/lekmangaonline_detail.html")!!.readText()
        val client = stubClientByPath { _, path ->
            if (path == "/comics/wanna-go-grocery-shopping-together/") 200 to detailHtml else 404 to ""
        }
        val detail = MadaraBaseScraper(client, "lekmangaonline", "https://lekmanga.online", settings)
            .getMangaDetail("wanna-go-grocery-shopping-together").getOrThrow()

        assertEquals("Wanna Go Grocery Shopping Together", detail.title)
        assertEquals(
            "https://sky.lekmanga.online/wp-content/uploads/2026/09/images-9-193x278.jpg",
            detail.coverUrl
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun searchFallsBackToListPathWhenPrimaryShape404s() = runTest {
        // On device the primary `/?s=...&paged=1` shape intermittently
        // 404s (recorded as SourceHttpException from the root URL) while
        // the archive-path shape serves results. The fallback must fire
        // on a THROW, not only on an empty 200.
        val searchHtml = javaClass.getResource("/scrapers/asq3_search.html")!!.readText()
        val client = stubClientByPath { _, path ->
            if (path == "/manga/") 200 to searchHtml else 404 to ""
        }
        val results = MadaraBaseScraper(client, "asq3", "https://3asq.online", settings)
            .searchManga("Shingeki", 1).getOrThrow()

        assertTrue("fallback search must yield cards", results.isNotEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun searchFallsBackWhenPrimaryShapeIsCloudflareChallenged() = runTest {
        val searchHtml = javaClass.getResource("/scrapers/asq3_search.html")!!.readText()
        val cfBody = "<html><head><title>Just a moment...</title></head><body>__cf_chl_</body></html>"
        val client = stubClientByPath { _, path ->
            when (path) {
                "/manga/" -> 200 to searchHtml
                "/" -> 200 to cfBody
                else -> 404 to ""
            }
        }
        val results = MadaraBaseScraper(client, "asq3", "https://3asq.online", settings)
            .searchManga("Shingeki", 1).getOrThrow()

        assertTrue("CF on primary shape must not kill search", results.isNotEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun searchSurfacesTypedHttpFailureWhenBothShapesFail() = runTest {
        val client = stubClientByPath { _, _ -> 404 to "" }
        val failure = MadaraBaseScraper(client, "asq3", "https://3asq.online", settings)
            .searchManga("Shingeki", 1).exceptionOrNull()

        assertTrue("genuine failure stays typed", failure is SourceHttpException)
        assertEquals(404, (failure as SourceHttpException).code)
    }

    @Test
    fun `live mangalik admin-ajax HTML chapters parse through real parser`() {
        // Live capture: mangalik.net manga_get_chapters returns RAW HTML
        // (verified 2026-11-06), not JSON. tryAjaxChapters must accept it.
        val ajaxHtml = javaClass.getResource("/scrapers/mangalik-manga_get_chapters.html")!!.readText()
        val doc = Jsoup.parse(ajaxHtml, "https://mangalik.net")
        val chapters = doc.select("li.wp-manga-chapter, li")
            .mapNotNull { scraper.parseChapterLi(it, "dao-of-the-bizarre-immortal") }

        assertTrue("live AJAX HTML yields chapters", chapters.isNotEmpty())
        assertTrue(chapters.all { it.url.startsWith("https://mangalik.net/manga/dao-of-the-bizarre-immortal/") })
        assertTrue(chapters.map { it.number }.maxOrNull() == 98f) // live max
    }

}
