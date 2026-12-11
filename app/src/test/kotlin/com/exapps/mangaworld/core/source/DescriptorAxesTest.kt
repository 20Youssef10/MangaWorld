package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.data.remote.scraper.Asq3Scraper
import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.HijalaScraper
import com.exapps.mangaworld.core.source.plugins.ChapterListStrategy
import com.exapps.mangaworld.core.source.plugins.ImageRefererPolicy
import com.exapps.mangaworld.core.source.plugins.PluginConfigKeys
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 3: per-axis A/B parity for descriptor config threading.
 * Every test drives the REAL [DescriptorScraper] + theme bases with HTTP
 * stubbed at the interceptor (no sockets, no selector re-implementation —
 * fixtures are site-shaped HTML the production parsers consume). The
 * invariant under test: ABSENT config keys reproduce today's behaviour
 * exactly (full Madara ladder, chapter Referer, accept-all ownership);
 * an explicit axis value changes only its own step.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescriptorAxesTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private data class Seen(val method: String, val url: String, val body: String?)

    private class Stub(
        val handler: (Request) -> Pair<Int, String>,
        val seen: MutableList<Seen> = mutableListOf()
    ) {
        val client: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val bodyText = req.body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    buffer.readUtf8()
                }
                seen += Seen(req.method, req.url.toString(), bodyText)
                val (code, body) = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("stub")
                    .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
    }

    private fun manifest(
        engine: SourceEngine = SourceEngine.MADARA,
        config: Map<String, String> = emptyMap()
    ) = ScriptTestSupport.manifest(
        id = "desc",
        engine = engine,
        baseUrl = "https://desc.example",
        allowedHosts = setOf("desc.example"),
        bridgeApi = null,
        scriptSha256 = null,
        config = config
    )

    private fun scraper(stub: Stub, config: Map<String, String> = emptyMap()) =
        DescriptorScraper(manifest(config = config), stub.client, settings)

    private fun madaraDetail(inlineChapterNumbers: List<Int>, extra: String = ""): String {
        val rows = inlineChapterNumbers.joinToString("") { n ->
            """<li class="wp-manga-chapter"><a href="https://desc.example/manga/demo/$n/">Chapter $n</a></li>"""
        }
        return """
            <html><body>
            <div class="summary_image"><img src="https://desc.example/c.jpg"></div>
            <h1 class="entry-title">Demo Manga</h1>
            <div class="listing-chapters_wrap"><ul>$rows</ul></div>
            $extra
            </body></html>
        """.trimIndent()
    }

    private fun ajaxRows(numbers: List<Int>): String =
        numbers.joinToString("") { n ->
            """<li class="wp-manga-chapter"><a href="https://desc.example/manga/demo/$n/">Chapter $n</a></li>"""
        }

    // ─── chapterListStrategy / chapterAjaxPath / chapterAction ───────────────

    @Test
    fun absentStrategyRunsTodaysFullLadder() = runTest {
        // Inline 1 chapter; slug-ajax returns a longer list (2) which wins,
        // exactly as today. Numeric step never fires (list non-empty).
        val stub = Stub({ req ->
            if (req.method == "POST") 200 to ajaxRows(listOf(1, 2)) else 200 to madaraDetail(listOf(1))
        })
        val detail = scraper(stub).getMangaDetail("demo").getOrThrow()
        assertEquals(listOf(2f, 1f), detail.chapters.map { it.number })
        val posts = stub.seen.filter { it.method == "POST" }
        assertEquals(1, posts.size)
        assertEquals("https://desc.example/manga/demo/ajax/chapters/", posts.single().url)
    }

    @Test
    fun embeddedStrategySkipsBothAjaxSteps() = runTest {
        val stub = Stub({ req ->
            if (req.method == "POST") 200 to ajaxRows(listOf(1, 2)) else 200 to madaraDetail(listOf(1))
        })
        val s = scraper(stub, config = mapOf(PluginConfigKeys.CHAPTER_LIST_STRATEGY to ChapterListStrategy.EMBEDDED))
        val detail = s.getMangaDetail("demo").getOrThrow()
        // Axis effect: inline-only, and NO ajax request of either flavour.
        assertEquals(listOf(1f), detail.chapters.map { it.number })
        assertTrue(stub.seen.none { it.method == "POST" })
    }

    @Test
    fun embeddedOnCompleteInlineMatchesAbsentResult() = runTest {
        // Parity leg: when the inline list is complete (the embedded site
        // contract), embedded == absent result, request-for-request aside
        // from the skipped (empty-yielding) ajax probes.
        val html = madaraDetail(listOf(1, 2))
        val absent = scraper(Stub({ req -> if (req.method == "POST") 200 to "" else 200 to html }))
            .getMangaDetail("demo").getOrThrow()
        val embedded = scraper(
            Stub({ req -> if (req.method == "POST") 200 to "" else 200 to html }),
            config = mapOf(PluginConfigKeys.CHAPTER_LIST_STRATEGY to ChapterListStrategy.EMBEDDED)
        ).getMangaDetail("demo").getOrThrow()
        assertEquals(absent.chapters.map { it.url }, embedded.chapters.map { it.url })
        assertEquals(absent.chapters.map { it.number }, embedded.chapters.map { it.number })
    }

    @Test
    fun slugAjaxUsesConfiguredPath() = runTest {
        val stub = Stub({ req ->
            if (req.url.toString().endsWith("/custom/chaps/")) {
                200 to ajaxRows(listOf(3, 4))
            } else if (req.method == "POST") {
                200 to ""
            } else {
                200 to madaraDetail(emptyList())
            }
        })
        val s = scraper(
            stub,
            config = mapOf(
                PluginConfigKeys.CHAPTER_LIST_STRATEGY to ChapterListStrategy.SLUG_AJAX,
                PluginConfigKeys.CHAPTER_AJAX_PATH to "/custom/chaps/"
            )
        )
        val detail = s.getMangaDetail("demo").getOrThrow()
        assertEquals(listOf(4f, 3f), detail.chapters.map { it.number })
        assertTrue(stub.seen.any { it.url == "https://desc.example/manga/demo/custom/chaps/" })
    }

    @Test
    fun absentStrategyNumericFallbackTriesMangaGetChaptersFirst() = runTest {
        val detailHtml = madaraDetail(
            emptyList(),
            extra = """<input type="hidden" class="rating-post-id" value="42">"""
        )
        val stub = Stub({ req ->
            val url = req.url.toString()
            when {
                req.method == "POST" && url.contains("admin-ajax.php") -> 200 to """
                    <ul class="main version-chap">
                      <li class="wp-manga-chapter"><a href="https://desc.example/manga/demo/7/">Chapter 7</a></li>
                    </ul>""".trimIndent()
                req.method == "POST" -> 200 to ""
                else -> 200 to detailHtml
            }
        })
        val detail = scraper(stub).getMangaDetail("demo").getOrThrow()
        assertEquals(listOf(7f), detail.chapters.map { it.number })
        val adminPosts = stub.seen.filter { it.url.contains("admin-ajax.php") }
        assertEquals(1, adminPosts.size)
        assertTrue(adminPosts.single().body?.contains("action=manga_get_chapters") == true)
        assertTrue(adminPosts.single().body?.contains("manga=42") == true)
    }

    @Test
    fun numericActionConfiguredIsTriedFirst() = runTest {
        val detailHtml = madaraDetail(
            emptyList(),
            extra = """<input type="hidden" class="rating-post-id" value="42">"""
        )
        val stub = Stub({ req ->
            val url = req.url.toString()
            val body = req.body?.let { val b = Buffer(); it.writeTo(b); b.readUtf8() } ?: ""
            when {
                req.method == "POST" && url.contains("admin-ajax.php") ->
                    if (body.contains("action=custom_action")) {
                        200 to """<ul><li class="wp-manga-chapter"><a href="https://desc.example/manga/demo/9/">Chapter 9</a></li></ul>"""
                    } else {
                        200 to ""
                    }
                req.method == "POST" -> 200 to ""
                else -> 200 to detailHtml
            }
        })
        val s = scraper(
            stub,
            config = mapOf(
                PluginConfigKeys.CHAPTER_LIST_STRATEGY to ChapterListStrategy.NUMERIC_ACTION,
                PluginConfigKeys.CHAPTER_ACTION to "custom_action"
            )
        )
        val detail = s.getMangaDetail("demo").getOrThrow()
        assertEquals(listOf(9f), detail.chapters.map { it.number })
        val adminPosts = stub.seen.filter { it.url.contains("admin-ajax.php") }
        assertEquals(1, adminPosts.size)
        assertTrue(adminPosts.single().body?.contains("action=custom_action") == true)
    }

    @Test
    fun invalidStrategyAndBadAjaxPathFallBackToTodaysLadder() = runTest {
        val stub = Stub({ req ->
            if (req.method == "POST") 200 to ajaxRows(listOf(1, 2)) else 200 to madaraDetail(listOf(1))
        })
        val s = scraper(
            stub,
            config = mapOf(
                PluginConfigKeys.CHAPTER_LIST_STRATEGY to "bogus",
                PluginConfigKeys.CHAPTER_AJAX_PATH to "no-leading-slash"
            )
        )
        val detail = s.getMangaDetail("demo").getOrThrow()
        assertEquals(listOf(2f, 1f), detail.chapters.map { it.number })
        assertTrue(stub.seen.any { it.url == "https://desc.example/manga/demo/ajax/chapters/" })
    }

    // ─── imageRefererPolicy ──────────────────────────────────────────────────

    private fun pagesDoc() = """
        <html><body><div class="reading-content">
        <div class="page-break"><img src="https://desc.example/p1.jpg"></div>
        </div></body></html>
    """.trimIndent()

    @Test
    fun refererAbsentAndChapterAreIdentical() = runTest {
        val chapterUrl = "https://desc.example/manga/demo/1/"
        val absent = scraper(Stub({ 200 to pagesDoc() }))
            .getChapterPages(chapterUrl).getOrThrow()
        val chapter = scraper(
            Stub({ 200 to pagesDoc() }),
            config = mapOf(PluginConfigKeys.IMAGE_REFERER_POLICY to ImageRefererPolicy.CHAPTER)
        ).getChapterPages(chapterUrl).getOrThrow()
        assertEquals(1, absent.size)
        assertEquals(chapterUrl, absent[0].headers["Referer"])
        assertEquals(absent[0].headers, chapter[0].headers)
    }

    @Test
    fun refererSiteAndNonePoliciesThread() = runTest {
        val chapterUrl = "https://desc.example/manga/demo/1/"
        val site = scraper(
            Stub({ 200 to pagesDoc() }),
            config = mapOf(PluginConfigKeys.IMAGE_REFERER_POLICY to ImageRefererPolicy.SITE)
        ).getChapterPages(chapterUrl).getOrThrow()
        assertEquals("https://desc.example/", site[0].headers["Referer"])

        val none = scraper(
            Stub({ 200 to pagesDoc() }),
            config = mapOf(PluginConfigKeys.IMAGE_REFERER_POLICY to ImageRefererPolicy.NONE)
        ).getChapterPages(chapterUrl).getOrThrow()
        assertTrue("Referer must be absent under none", "Referer" !in none[0].headers)
    }

    // ─── chapterListSelector (already laddered on Madara) ────────────────────

    @Test
    fun chapterListSelectorAbsentUsesThemeDefaultOnly() = runTest {
        // Control leg (existing coverage in DescriptorScraperTest proves the
        // override leg): custom rows are invisible without the axis, and the
        // ajax ladder still runs — proving selector absence changes nothing
        // else about the ladder.
        val html = """
            <html><body>
            <div class="summary_image"><img src="https://desc.example/c.jpg"></div>
            <h1 class="entry-title">Demo</h1>
            <ul class="chapters"><li class="ch"><a href="https://desc.example/manga/demo/3/">Chapter 3</a></li></ul>
            </body></html>
        """.trimIndent()
        val stub = Stub({ req -> if (req.method == "POST") 200 to "" else 200 to html })
        val detail = scraper(stub).getMangaDetail("demo").getOrThrow()
        assertTrue(detail.chapters.isEmpty())
        assertTrue(stub.seen.any { it.method == "POST" })
    }

    // ─── hijala chapter ownership ────────────────────────────────────────────

    private fun mangaReaderDetail(rows: List<Pair<String, String>>): String {
        val lis = rows.joinToString("") { (href, label) ->
            """<li><a href="$href"><span class="chapternum">$label</span></a></li>"""
        }
        return """
            <html><body>
            <h1 class="entry-title">Lookism</h1>
            <div id="chapterlist"><ul>$lis</ul></div>
            </body></html>
        """.trimIndent()
    }

    private val ownRows = listOf(
        "https://desc.example/lookism-5/" to "Chapter 5",
        "https://desc.example/naruto-9/" to "Chapter 9",
        "https://desc.example/lookism/" to "Chapter 1"
    )

    @Test
    fun ownershipKeyFiltersForeignRowsExactlyLikeHijalaBuiltin() = runTest {
        val html = mangaReaderDetail(ownRows)
        val descriptor = DescriptorScraper(
            manifest(
                engine = SourceEngine.MANGAREADER,
                config = mapOf(PluginConfigKeys.CHAPTER_OWNERSHIP_PREFIX to "slug")
            ),
            Stub({ 200 to html }).client,
            settings
        )
        val hijala = HijalaScraper(Stub({ 200 to html }).client, settings)

        val fromDescriptor = descriptor.getMangaDetail("lookism").getOrThrow()
        val fromBuiltin = hijala.getMangaDetail("lookism").getOrThrow()

        assertEquals(fromBuiltin.chapters.map { it.url }, fromDescriptor.chapters.map { it.url })
        assertEquals(
            listOf("https://desc.example/lookism-5/", "https://desc.example/lookism/"),
            fromDescriptor.chapters.map { it.url }
        )
    }

    @Test
    fun ownershipAbsentAcceptsAllRowsLavascansParity() = runTest {
        val html = mangaReaderDetail(ownRows)
        val descriptor = DescriptorScraper(
            manifest(engine = SourceEngine.MANGAREADER),
            Stub({ 200 to html }).client,
            settings
        )
        val detail = descriptor.getMangaDetail("lookism").getOrThrow()
        assertEquals(3, detail.chapters.size)
        assertTrue(detail.chapters.any { it.url.contains("naruto") })
    }

    @Test
    fun ownershipEmptyFallbackMatchesHijalaBuiltin() = runTest {
        // All-foreign fixture: the base empty-fallback keeps every row in
        // BOTH implementations (a misfiring rule must not nuke a list).
        val html = mangaReaderDetail(
            listOf(
                "https://desc.example/naruto-9/" to "Chapter 9",
                "https://desc.example/bleach-2/" to "Chapter 2"
            )
        )
        val descriptor = DescriptorScraper(
            manifest(
                engine = SourceEngine.MANGAREADER,
                config = mapOf(PluginConfigKeys.CHAPTER_OWNERSHIP_PREFIX to "slug")
            ),
            Stub({ 200 to html }).client,
            settings
        )
        val hijala = HijalaScraper(Stub({ 200 to html }).client, settings)
        assertEquals(
            hijala.getMangaDetail("lookism").getOrThrow().chapters.map { it.url },
            descriptor.getMangaDetail("lookism").getOrThrow().chapters.map { it.url }
        )
        assertEquals(2, descriptor.getMangaDetail("lookism").getOrThrow().chapters.size)
    }

    // ─── datePattern: verified not-a-deviation (parity vs Asq3 builtin) ─────

    @Test
    fun descriptorChapterDatesMatchAsq3BuiltinWithDefaultPattern() = runTest {
        // Asq3Scraper passes datePattern = "d MMMM، yyyy" — byte-identical to
        // the MadaraBaseScraper default, so there is no deviation to thread:
        // descriptor (no axis exists) and builtin must parse dates equally.
        val html = madaraDetail(
            listOf(1),
            extra = ""
        ).replace(
            "</li>",
            """<span class="post-on">12 يناير، 2024</span></li>"""
        )
        val asq3Html = html
        val descriptor = scraper(Stub({ req -> if (req.method == "POST") 200 to "" else 200 to html }))
            .getMangaDetail("demo").getOrThrow()
        val builtin = Asq3Scraper(Stub({ req -> if (req.method == "POST") 200 to "" else 200 to asq3Html }).client, settings)
            .getMangaDetail("demo").getOrThrow()
        assertEquals(builtin.chapters.map { it.date }, descriptor.chapters.map { it.date })
        assertEquals(builtin.chapters.map { it.dateText }, descriptor.chapters.map { it.dateText })
    }

    // ─── searchAction: verified dead (no admin-ajax search exists) ───────────

    @Test
    fun searchActionConfigDoesNotChangeGetSearchShape() = runTest {
        val stub = Stub({ 200 to "<html><body></body></html>" })
        val s = scraper(
            stub,
            config = mapOf(PluginConfigKeys.SEARCH_ACTION to "custom_search_action")
        )
        s.searchManga("naruto", 1)
        val first = stub.seen.first()
        assertEquals("GET", first.method)
        assertEquals(
            "https://desc.example/?s=naruto&post_type=wp-manga&paged=1",
            first.url
        )
        assertTrue(stub.seen.none { it.method == "POST" })
    }
}
