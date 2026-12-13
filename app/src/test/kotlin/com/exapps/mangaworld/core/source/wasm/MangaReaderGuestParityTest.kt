package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginConfigKeys
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flowOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 generic MangaReader Rust guest parity: the config-driven guest
 * (identical source for hijala / lavascans / stellarsaber) vs the
 * DescriptorScraper oracle built from the exact signed published manifest
 * bytes, over the same captured fixtures — home, detail (+chapters),
 * chapter pages, search, browse and genres DTOs must match entry by entry.
 * Neither side re-implements selectors here (project oracle rule): both run
 * their REAL production paths.
 *
 * EXPECTED-RED until placement (orchestrator sequencing, by design):
 * the guest binaries do not exist in the tree yet — CI
 * `wasm-guest-build` must build them and the orchestrator places them
 * at `app/src/test/resources/wasm/<id>/source.wasm`. `guestBytes()`
 * below fails with a named missing-resource error until then. (The ctx
 * `config` plumbing this guest reads — listPath /
 * chapterOwnershipPrefix / stellarFlavourReader — has landed in
 * WasmScraper via the parallel Madara slice; binary placement is the
 * only remaining blocker.)
 *
 * Stellarsaber flavour pages: the descriptor oracle (with a wired
 * StellarKeyStore) POSTs `flavor_cdn_get_key` and stores the key — asserted
 * below. The guest intentionally fetches NO key (keys never cross the
 * bridge); the app-side key-trigger hook for WASM guests is the documented
 * follow-up in the guest README (§Flavour key trigger). Until it lands,
 * guest `.bin` DTOs still match the oracle's; only decryption cannot work.
 */
class MangaReaderGuestParityTest {

    private data class Spec(
        val id: String,
        val base: String,
        val slug: String,
        val detailPath: String,
        val chapterPath: String,
        val chapterUrl: String,
        val manifestRes: String,
        val listPath: String,
        val config: Map<String, String>,
        val allowedHosts: Set<String>,
        val names: Map<String, String>,
        val searchQuery: String,
        val expectDetailChapters: Boolean,
        val flavour: Boolean = false,
    )

    private val hijala = Spec(
        id = "hijala", base = "https://hijala.com", slug = "solo-leveling",
        detailPath = "/solo-leveling/", chapterPath = "/solo-leveling-179/",
        chapterUrl = "https://hijala.com/solo-leveling-179/",
        manifestRes = "manifests/hijala_v4_plugin.json", listPath = "/manga/",
        config = mapOf(
            PluginConfigKeys.LIST_PATH to "/manga/",
            PluginConfigKeys.CHAPTER_OWNERSHIP_PREFIX to "slug"
        ),
        allowedHosts = setOf("hijala.com", "blogger.googleusercontent.com"),
        names = mapOf("ar" to "حجالة مانجا", "en" to "Hijala"),
        searchQuery = "Naruto", expectDetailChapters = true
    )

    private val lavascans = Spec(
        id = "lavascans", base = "https://lavascans.com",
        slug = "hello-griffin-the-fluffy-bird",
        detailPath = "/manga/hello-griffin-the-fluffy-bird/",
        chapterPath = "/hello-griffin-the-fluffy-bird-chapter-1/",
        chapterUrl = "https://lavascans.com/hello-griffin-the-fluffy-bird-chapter-1/",
        manifestRes = "manifests/lavascans_v4_plugin.json", listPath = "/browse-manga/",
        config = mapOf(PluginConfigKeys.LIST_PATH to "/browse-manga/"),
        allowedHosts = setOf("lavascans.com"),
        names = mapOf("ar" to "لاڤا سكانز", "en" to "LavaScans"),
        searchQuery = "Naruto", expectDetailChapters = false
    )

    private val stellarsaber = Spec(
        id = "stellarsaber", base = "https://stellarsaber.pro", slug = "kengan-ashura",
        detailPath = "/manga/kengan-ashura/",
        chapterPath = "/chapter/kengan-ashura-chapter-6-5/",
        chapterUrl = "https://stellarsaber.pro/chapter/kengan-ashura-chapter-6-5/",
        manifestRes = "manifests/stellarsaber_v1_plugin.json", listPath = "/manga/",
        config = mapOf(PluginConfigKeys.STELLAR_FLAVOUR_READER to "true"),
        allowedHosts = setOf("stellarsaber.pro", "cdn-stellarsaber.com"),
        names = mapOf("ar" to "StellarSaber", "en" to "StellarSaber"),
        searchQuery = "blue lock", expectDetailChapters = true, flavour = true
    )

    private val specs = listOf(hijala, lavascans, stellarsaber)

    // ─── fixture / oracle plumbing ───────────────────────────────────────────

    private fun fixtureBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/scrapers/$name")!!.readBytes()

    private fun fixtureText(name: String): String =
        javaClass.getResource("/scrapers/$name")!!.readText()

    /** No solver cookies on the JVM (DescriptorParityTest pattern). */
    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private fun descriptorManifest(res: String): PluginManifest {
        val bytes = javaClass.getResource("/scrapers/$res")?.readBytes()
            ?: error("manifest fixture missing on test classpath: /scrapers/$res")
        val parser = ManifestParser(
            trustedKeys = PluginTrust.pinnedKeys(),
            host = PluginTrust.productionCapabilities("9.9.0")
        )
        val result = parser.parseAndVerify(bytes)
        assertTrue("manifest $res must verify, got $result", result is ManifestResult.Valid)
        return (result as ManifestResult.Valid).manifest
    }

    /** Path-keyed stub mirroring DescriptorParityTest.runParity, plus the
     *  listPath browse/genres shapes and the stellarsaber key endpoint. */
    private fun stubClient(spec: Spec): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val req: Request = chain.request()
            val url = req.url
            val path = url.encodedPath
            val (code, body) = when {
                spec.flavour && req.method == "POST" && path.endsWith("/wp-admin/admin-ajax.php") ->
                    200 to fixtureText("stellarsaber_key_synthetic.json")
                path == "/" && url.queryParameter("s") != null ->
                    200 to fixtureText("${spec.id}_search.html")
                path == spec.listPath && url.queryParameter("s") != null ->
                    200 to fixtureText("${spec.id}_search.html")
                path == "/" -> 200 to fixtureText("${spec.id}_home.html")
                path == spec.listPath -> 200 to fixtureText("${spec.id}_home.html")
                path == spec.detailPath -> 200 to fixtureText("${spec.id}_detail.html")
                path == spec.chapterPath -> 200 to fixtureText("${spec.id}_pages.html")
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

    private fun descriptorScraper(spec: Spec, keys: StellarKeyStore = StellarKeyStore()) =
        DescriptorScraper(
            descriptorManifest(spec.manifestRes),
            stubClient(spec),
            settings,
            stellarKeyStore = keys
        )

    /** Exact-URL body map for the guest fetcher (only URLs the guest's
     *  entry shapes may request; detail probes off the real path stay
     *  unmapped so the fetcher answers empty, as a 404-shaped probe does
     *  after the shape check). */
    private fun guestBodies(spec: Spec): MutableMap<String, ByteArray> {
        val enc = URLEncoder.encode(spec.searchQuery, "UTF-8")
        return mutableMapOf(
            spec.base to fixtureBytes("${spec.id}_home.html"),
            spec.base + spec.detailPath to fixtureBytes("${spec.id}_detail.html"),
            spec.chapterUrl to fixtureBytes("${spec.id}_pages.html"),
            "${spec.base}/?s=$enc" to fixtureBytes("${spec.id}_search.html"),
            "${spec.base}${spec.listPath}?s=$enc" to fixtureBytes("${spec.id}_search.html"),
            "${spec.base}${spec.listPath}?order=update&page=1" to fixtureBytes("${spec.id}_home.html"),
            "${spec.base}${spec.listPath}?order=popular" to fixtureBytes("${spec.id}_home.html"),
            spec.base + spec.listPath to fixtureBytes("${spec.id}_home.html")
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun guestManifest(spec: Spec, wasmSha256: String) = PluginManifest(
        id = SourceId(spec.id),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-13T00:00:00Z",
        bridgeApi = null,
        names = spec.names,
        logo = "${spec.id}/v1/logo.png",
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = spec.base,
        requiresVerification = true,
        enabledByDefault = true,
        requiresPermission = false,
        config = spec.config,
        apiPaths = emptyMap(),
        allowedHosts = spec.allowedHosts,
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun guestBytes(spec: Spec): ByteArray =
        javaClass.getResourceAsStream("/wasm/${spec.id}/source.wasm")
            ?.readBytes()
            ?: error(
                "${spec.id} guest wasm missing from test resources " +
                    "(expected-red until CI wasm-guest-build placement at " +
                    "/wasm/${spec.id}/source.wasm — see class KDoc)"
            )

    private fun wasmScraper(
        spec: Spec,
        bodies: MutableMap<String, ByteArray> = guestBodies(spec)
    ): Pair<WasmScraper, WasmTestSupport.FakeWasmFetcher> {
        val fetcher = WasmTestSupport.FakeWasmFetcher(bodies)
        val bytes = guestBytes(spec)
        val m = guestManifest(spec, sha256Hex(bytes))
        val factory = WasmRunnerFactory(
            WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        )
        val runner = factory.create(m, bytes, sha256Hex(bytes)).getOrThrow()
        val scraper = WasmScraper(
            sourceId = spec.id,
            pluginDescriptor = m,
            invoker = runner,
            telemetry = RecordingPluginTelemetry()
        )
        return scraper to fetcher
    }

    /** Surfaces the guest's mw_log checkpoints on failure (the bridge
     *  records only the freeze error code, so CI traps otherwise carry no
     *  location). Assertions/module behaviour are unchanged. */
    private suspend fun <T> withGuestLogs(spec: Spec, block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw AssertionError(
            "${spec.id} guest call failed; guest logs=${WasmTestSupport.logs.takeLast(30)}", e
        )
    }

    // ─── load gate ───────────────────────────────────────────────────────────

    @Test
    fun guestsPassRunnerLoadGate() {
        for (spec in specs) {
            val bytes = guestBytes(spec)
            assertTrue(
                "${spec.id} guest exceeds WASM_MAX_BYTES (${bytes.size} > ${WasmContract.WASM_MAX_BYTES})",
                bytes.size <= WasmContract.WASM_MAX_BYTES
            )
            val fetcher = WasmTestSupport.FakeWasmFetcher()
            val factory = WasmRunnerFactory(
                WasmTestSupport.newDispatcher(), fetcher, WasmTestSupport.logger,
                ChicoryGuestEngineFactory()
            )
            val m = guestManifest(spec, sha256Hex(bytes))
            val result = factory.create(m, bytes, sha256Hex(bytes))
            assertTrue("${spec.id}: expected load-gate success, got $result", result.isSuccess)
        }
    }

    // ─── entry-by-entry DTO parity ───────────────────────────────────────────

    @Test
    fun homeParity() = runBlocking {
        for (spec in specs) {
            val expected = descriptorScraper(spec).getHomeData().getOrThrow()
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) { wasm.getHomeData().getOrThrow() }
            assertEquals("${spec.id} home DTOs must match", expected, actual)
        }
    }

    @Test
    fun popularIsHomeFeaturedByAdapterDesign() = runBlocking {
        // WasmScraper.getPopularManga reuses ENTRY_HOME featured; the
        // descriptor fetches ?order=popular separately (areascans precedent).
        for (spec in specs) {
            val expected = descriptorScraper(spec).getHomeData().getOrThrow().featured
            val (wasm, _) = wasmScraper(spec)
            assertEquals(
                "${spec.id} popular (adapter shape)", expected,
                withGuestLogs(spec) { wasm.getPopularManga().getOrThrow() }
            )
        }
    }

    @Test
    fun detailParity() = runBlocking {
        for (spec in specs) {
            val expected = descriptorScraper(spec).getMangaDetail(spec.slug).getOrThrow()
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) { wasm.getMangaDetail(spec.slug).getOrThrow() }
            assertEquals("${spec.id} detail DTOs must match", expected, actual)
            if (spec.expectDetailChapters) {
                assertTrue("${spec.id} detail fixture must yield chapters", actual.chapters.isNotEmpty())
            }
        }
    }

    @Test
    fun pagesParity() = runBlocking {
        for (spec in specs) {
            val keys = StellarKeyStore()
            val expected = descriptorScraper(spec, keys).getChapterPages(spec.chapterUrl).getOrThrow()
            assertTrue("${spec.id} pages fixture must yield images", expected.isNotEmpty())
            val (wasm, fetcher) = wasmScraper(spec)
            val actual = wasm.getChapterPages(spec.chapterUrl).getOrThrow()
            assertEquals("${spec.id} chapter page DTOs (urls + headers) must match", expected, actual)
            if (spec.flavour) {
                // Descriptor side took the flavour path (key stored app-side);
                // the guest emitted the same .bin slots with NO key fetch —
                // the app-side WASM key-trigger hook is the documented gap.
                assertTrue("descriptor must store the flavour key", keys.get(spec.chapterUrl) != null)
                assertTrue(actual.all { it.url.endsWith(".bin") })
                assertTrue(
                    "guest must never fetch the CDN key",
                    fetcher.seen.none { it.method == "POST" }
                )
            }
        }
    }

    @Test
    fun searchParity() = runBlocking {
        for (spec in specs) {
            val expected = descriptorScraper(spec).searchManga(spec.searchQuery, 1).getOrThrow()
            val (wasm, _) = wasmScraper(spec)
            val actual = wasm.searchManga(spec.searchQuery, 1).getOrThrow()
            assertEquals("${spec.id} search DTOs must match", expected, actual)
        }
    }

    @Test
    fun browseParity() = runBlocking {
        for (spec in specs) {
            val expected = descriptorScraper(spec).browseManga(
                page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
            ).getOrThrow()
            val (wasm, _) = wasmScraper(spec)
            val actual = withGuestLogs(spec) {
                wasm.browseManga(
                    page = 1, genre = null, status = null, type = null, sortBy = SortBy.LATEST
                ).getOrThrow()
            }
            assertEquals("${spec.id} browse DTOs must match", expected, actual)
        }
    }

    @Test
    fun genresParity() = runBlocking {
        for (spec in specs) {
            val expected = descriptorScraper(spec).getGenres().getOrThrow()
            val (wasm, _) = wasmScraper(spec)
            val actual = wasm.getGenres().getOrThrow()
            assertEquals("${spec.id} genres must match", expected, actual)
        }
    }

    /**
     * The hijala ownership axis through the guest: the same synthetic
     * detail document DescriptorParityTest uses for the v4 manifest —
     * the foreign row is filtered guest-side (config-enabled) exactly as
     * the descriptor filters it.
     */
    @Test
    fun hijalaOwnershipFiltersForeignChapterRows() = runBlocking {
        val body = """
            <html><head><title>Solo Leveling</title></head><body>
            <h1 class="entry-title">Solo Leveling</h1>
            <div class="manga-info"><div class="thumb"><img src="https://hijala.com/cover.jpg"></div></div>
            <div id="chapterlist"><ul>
            <li data-num="2"><div class="chbox"><div class="eph-num">
            <a href="https://hijala.com/solo-leveling-2/"><span class="chapternum">فصل 2</span></a>
            </div></div></li>
            <li data-num="1"><div class="chbox"><div class="eph-num">
            <a href="https://hijala.com/foreign-title-1/"><span class="chapternum">فصل 1</span></a>
            </div></div></li>
            </ul></div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val bodies = guestBodies(hijala)
        bodies["https://hijala.com/solo-leveling/"] = body
        bodies["https://hijala.com/manga/solo-leveling/"] = body
        val (wasm, _) = wasmScraper(hijala, bodies)
        val numbers = wasm.getMangaDetail("solo-leveling").getOrThrow().chapters.map { it.number }
        assertEquals("guest must filter the foreign row like hijalaOwnsChapter", listOf(2f), numbers)
    }
}
