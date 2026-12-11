package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.data.remote.scraper.StellarSaberScraper
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTrust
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
import java.util.Base64

/**
 * Wave 3 stellarsaber descriptor parity: the REAL builtin [StellarSaberScraper]
 * vs a [DescriptorScraper] built from the exact signed staging manifest
 * bytes (`scrapers/manifests/stellarsaber_v1_plugin.json`) over the SAME
 * fixtures — home, detail, chapter pages (the flavour path, incl. the
 * `flavor_cdn_get_key` POST) and search must produce identical DTOs.
 *
 * Fixture provenance (2026-12-11): live stellarsaber.pro answers plain
 * HTTP with a Cloudflare interstitial (403 "Just a moment..." — see
 * tmp/analysis/16-stellarsaber.pro.md `live-http`), so no live capture
 * was possible. `stellarsaber_*.html` are SYNTHETIC fixtures modelled on
 * that audit's verified Flavor DOM contract + the shapes
 * MangaReaderBaseScraper parses; `stellarsaber_key_synthetic.json` is the
 * key endpoint's expected shape with a synthetic 16-byte key (bytes
 * 0x00..0x0F) — no live key/nonce material exists in this repo.
 *
 * Both sides share ONE [StellarKeyStore] instance, mirroring the production
 * Hilt singleton the decrypt interceptor reads. The test additionally
 * asserts the key actually landed in that store from each side's fetch,
 * and that a descriptor without the `stellarFlavourReader` flag does NOT
 * take the flavour path (proving the flag gates the behaviour).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StellarSaberParityTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private val slug = "kengan-ashura"
    private val detailPath = "/manga/kengan-ashura/"
    private val chapterPath = "/chapter/kengan-ashura-chapter-6-5/"
    private val chapterUrl = "https://stellarsaber.pro/chapter/kengan-ashura-chapter-6-5/"
    private val syntheticKey: ByteArray = Base64.getDecoder().decode("AAECAwQFBgcICQoLDA0ODw==")

    private fun fixture(name: String): String =
        javaClass.getResource("/scrapers/$name")!!.readText()

    private fun manifestFrom(res: String): PluginManifest {
        val bytes = javaClass.getResource("/scrapers/$res")?.readBytes()
            ?: error(
                "manifest fixture missing on test classpath: /scrapers/$res " +
                    "(commit the signed-byte copies under scrapers/manifests/)"
            )
        val parser = ManifestParser(
            trustedKeys = PluginTrust.pinnedKeys(),
            host = PluginTrust.productionCapabilities("9.9.0")
        )
        val result = parser.parseAndVerify(bytes)
        assertTrue("manifest $res must verify, got $result", result is ManifestResult.Valid)
        return (result as ManifestResult.Valid).manifest
    }

    private fun requestBodyText(req: Request): String {
        val buffer = Buffer()
        req.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    /**
     * Interceptor-stubbed HTTP (no sockets). Records every request as
     * "METHOD url body" so the key-fetch shape can be asserted per side.
     */
    private fun stubClient(recorded: MutableList<String>): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val req = chain.request()
            val url = req.url
            val path = url.encodedPath
            val bodyText = if (req.method == "POST") requestBodyText(req) else ""
            recorded += "${req.method} $url $bodyText"
            val (code, body) = when {
                req.method == "POST" && path.endsWith("/wp-admin/admin-ajax.php") ->
                    200 to fixture("stellarsaber_key_synthetic.json")
                path == "/" && url.queryParameter("s") != null ->
                    200 to fixture("stellarsaber_search.html")
                path == "/" -> 200 to fixture("stellarsaber_home.html")
                path == detailPath -> 200 to fixture("stellarsaber_detail.html")
                path == chapterPath -> 200 to fixture("stellarsaber_pages.html")
                else -> 404 to ""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("stub")
                .body(body.toByteArray(Charsets.UTF_8).toResponseBody("text/html".toMediaType()))
                .build()
        }
        .build()

    @Test
    fun stellarsaberDescriptorParityIncludingFlavourPages() = runTest {
        val keys = StellarKeyStore()
        val builtinRequests = mutableListOf<String>()
        val descriptorRequests = mutableListOf<String>()
        val builtin = StellarSaberScraper(stubClient(builtinRequests), settings, keys)
        val descriptor = DescriptorScraper(
            manifestFrom("manifests/stellarsaber_v1_plugin.json"),
            stubClient(descriptorRequests),
            settings,
            stellarKeyStore = keys
        )

        assertEquals(
            "stellarsaber home DTOs must match",
            builtin.getHomeData().getOrThrow(),
            descriptor.getHomeData().getOrThrow()
        )

        val builtinDetail = builtin.getMangaDetail(slug).getOrThrow()
        assertEquals(
            "stellarsaber detail DTOs must match",
            builtinDetail,
            descriptor.getMangaDetail(slug).getOrThrow()
        )
        assertTrue("detail fixture must yield chapters", builtinDetail.chapters.isNotEmpty())

        // ── Flavour chapter pages: DTO equality incl. headers, PLUS the
        // app-side key flow proven separately on each side.
        val builtinPages = builtin.getChapterPages(chapterUrl).getOrThrow()
        assertTrue(
            "builtin stored the flavour key",
            keys.get(chapterUrl)?.contentEquals(syntheticKey) == true
        )
        val descriptorPages = descriptor.getChapterPages(chapterUrl).getOrThrow()
        assertTrue(
            "descriptor stored the flavour key",
            keys.get(chapterUrl)?.contentEquals(syntheticKey) == true
        )

        assertEquals(
            "stellarsaber flavour page DTOs (urls + headers) must match",
            builtinPages,
            descriptorPages
        )
        assertEquals(3, builtinPages.size)
        assertTrue(builtinPages.all { it.url.startsWith("https://cdn-stellarsaber.com/") && it.url.endsWith(".bin") })
        assertTrue(builtinPages.all { it.headers["Referer"] == chapterUrl })

        // Key-fetch shape, asserted on BOTH sides' recorded traffic:
        // multipart POST to admin-ajax with the flavour action + parsed ids/nonces.
        for ((side, recorded) in listOf("builtin" to builtinRequests, "descriptor" to descriptorRequests)) {
            val keyCalls = recorded.filter { it.contains("flavor_cdn_get_key") }
            assertEquals("$side must POST flavor_cdn_get_key exactly once", 1, keyCalls.size)
            val call = keyCalls.single()
            assertTrue("$side key call hits admin-ajax", call.contains("/wp-admin/admin-ajax.php"))
            assertTrue("$side key call carries chapter id", call.contains("3544"))
            assertTrue("$side key call carries cdn nonce", call.contains("synthetic-cdn-nonce"))
            assertTrue("$side key call carries ajax nonce", call.contains("synthetic-ajax-nonce"))
        }

        assertEquals(
            "stellarsaber search DTOs must match",
            builtin.searchManga("blue lock", 1).getOrThrow(),
            descriptor.searchManga("blue lock", 1).getOrThrow()
        )
    }

    @Test
    fun flavourFlagAbsentSkipsFlavourPath() = runTest {
        val keys = StellarKeyStore()
        val recorded = mutableListOf<String>()
        val manifest = manifestFrom("manifests/stellarsaber_v1_plugin.json")
            .copy(config = emptyMap())
        val descriptor = DescriptorScraper(
            manifest,
            stubClient(recorded),
            settings,
            stellarKeyStore = keys
        )
        val pages = descriptor.getChapterPages(chapterUrl).getOrThrow()
        // Without the flag the base parser sees only placeholder GIF slots
        // (data: URIs are skipped) — no flavour slots, no key fetch.
        assertTrue("no-flag pages must not take the flavour path", pages.isEmpty())
        assertTrue(
            "no-flag descriptor must not call the key endpoint",
            recorded.none { it.contains("flavor_cdn_get_key") }
        )
    }

    @Test
    fun stagingManifestCarriesOnlyNonSecretFlag() {
        // The exact-equality on config is the audit: the only value a
        // flavour manifest may carry is the non-secret "true" literal —
        // any key material landing here fails this test by construction.
        val manifest = manifestFrom("manifests/stellarsaber_v1_plugin.json")
        assertEquals("stellarsaber", manifest.id.value)
        assertEquals(mapOf("stellarFlavourReader" to "true"), manifest.config)
        assertEquals(setOf("stellarsaber.pro", "cdn-stellarsaber.com"), manifest.allowedHosts)
    }
}
