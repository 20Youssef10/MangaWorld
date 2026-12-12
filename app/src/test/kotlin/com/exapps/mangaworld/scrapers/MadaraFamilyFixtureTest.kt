package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.data.remote.scraper.MadaraBaseScraper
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
