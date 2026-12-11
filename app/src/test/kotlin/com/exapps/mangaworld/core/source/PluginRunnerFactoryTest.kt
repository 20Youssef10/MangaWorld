package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.ScriptPluginLoader
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.script.ScriptRunnerFactory
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Phase 3 runner pairing: descriptor engines build, script builds with verified
 * bytes, runner-less engines defer (null — never an exception).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PluginRunnerFactoryTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private fun factory(
        scriptBodies: Map<String, ByteArray> = emptyMap(),
        client: OkHttpClient = OkHttpClient(),
        stellarKeyStore: StellarKeyStore? = null
    ) = PluginRunnerFactory(
        client = client,
        settingsRepo = settings,
        scriptLoader = ScriptPluginLoader(
            ScriptRunnerFactory(
                ScriptTestSupport.sandbox,
                ScriptTestSupport.FakeFetcher(scriptBodies.toMutableMap()),
                ScriptTestSupport.logger,
                RecordingPluginTelemetry(),
                Dispatchers.Unconfined
            )
        ),
        stellarKeyStore = stellarKeyStore
    )

    private fun manifest(engine: SourceEngine) = ScriptTestSupport.manifest(
        id = "runner",
        engine = engine,
        bridgeApi = if (engine == SourceEngine.SCRIPT) 1 else null,
        scriptSha256 = if (engine == SourceEngine.SCRIPT) ScriptPluginLoader.sha256Hex(scriptBytes) else null
    )

    private val scriptBytes =
        "function home(ctx){ return {featured: [], latest: [], trending: []}; }".toByteArray()

    @Test
    fun madaraBuildsDescriptorRunner() {
        val scraper = factory().createDescriptor(manifest(SourceEngine.MADARA))
        assertTrue(scraper is DescriptorScraper)
        assertNotNull(scraper)
        assertEqualsRunnerId(scraper!!)
    }

    @Test
    fun mangaReaderBuildsDescriptorRunner() {
        val scraper = factory().createDescriptor(manifest(SourceEngine.MANGAREADER))
        assertTrue(scraper is DescriptorScraper)
    }

    @Test
    fun astroApiCustomHaveNoRunner() {
        val f = factory()
        assertNull(f.createDescriptor(manifest(SourceEngine.ASTRO)))
        assertNull(f.createDescriptor(manifest(SourceEngine.API)))
        assertNull(f.createDescriptor(manifest(SourceEngine.CUSTOM)))
        assertNull(f.createDescriptor(manifest(SourceEngine.SCRIPT)))
    }

    @Test
    fun scriptBuildsWithVerifiedBytes() {
        val m = manifest(SourceEngine.SCRIPT)
        val result = factory().createScript(m, scriptBytes)
        assertNotNull(result)
        assertTrue(result!!.isSuccess)
        assertEqualsRunnerId(result.getOrThrow())
    }

    @Test
    fun scriptRejectsTamperedBytes() {
        val m = manifest(SourceEngine.SCRIPT)
        val tampered = scriptBytes.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        val result = factory().createScript(m, tampered)
        assertNotNull(result)
        assertTrue(result!!.isFailure)
    }

    @Test
    fun scriptNullBytesFailsNotDefers() {
        // Missing payload is a rejection (distinguishable from no-runner null).
        val result = factory().createScript(manifest(SourceEngine.SCRIPT), null)
        assertNotNull(result)
        assertTrue(result!!.isFailure)
    }

    @Test
    fun scriptFactoryRefusesWrongEngine() {
        assertNull(factory().createScript(manifest(SourceEngine.MADARA), scriptBytes))
    }

    private fun assertEqualsRunnerId(scraper: com.exapps.mangaworld.core.data.remote.scraper.MangaScraper) {
        assertTrue(scraper.sourceId == "runner")
    }

    /**
     * Wave 3 wiring proof: a flavour-flagged descriptor built THROUGH the
     * factory must store its fetched chapter key into the factory-injected
     * [StellarKeyStore] instance (the same singleton the decrypt interceptor
     * reads in production) — not into a private/copy store. Stub HTTP mirrors
     * StellarSaberParityTest (synthetic fixtures; key endpoint stubbed from
     * the builtin's expected shape).
     */
    @Test
    fun flavourDescriptorStoresKeyIntoInjectedStore() = runTest {
        val chapterUrl = "https://stellarsaber.pro/chapter/kengan-ashura-chapter-6-5/"
        val pagesHtml = javaClass.getResource("/scrapers/stellarsaber_pages.html")!!.readText()
        val keyJson = javaClass.getResource("/scrapers/stellarsaber_key_synthetic.json")!!.readText()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val (code, body) = when {
                    req.method == "POST" && path.endsWith("/wp-admin/admin-ajax.php") -> 200 to keyJson
                    path == "/chapter/kengan-ashura-chapter-6-5/" -> 200 to pagesHtml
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
        val store = StellarKeyStore()
        val manifest = ScriptTestSupport.manifest(
            id = "stellarsaber",
            engine = SourceEngine.MANGAREADER,
            baseUrl = "https://stellarsaber.pro",
            allowedHosts = setOf("stellarsaber.pro", "cdn-stellarsaber.com"),
            bridgeApi = null,
            scriptSha256 = null,
            config = mapOf("stellarFlavourReader" to "true")
        )
        val scraper = factory(client = client, stellarKeyStore = store)
            .createDescriptor(manifest)
        assertNotNull(scraper)

        val pages = scraper!!.getChapterPages(chapterUrl).getOrThrow()
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.url.endsWith(".bin") })
        val expectedKey = Base64.getDecoder().decode("AAECAwQFBgcICQoLDA0ODw==")
        assertTrue(
            "factory-built flavour descriptor must store the key into the injected store",
            store.get(chapterUrl)?.contentEquals(expectedKey) == true
        )
    }
}
