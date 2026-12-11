package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.ScriptPluginLoader
import com.exapps.mangaworld.core.source.script.ScriptContextFactory
import com.exapps.mangaworld.core.source.script.ScriptLogger
import com.exapps.mangaworld.core.source.script.ScriptRunnerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 3 canary gate: the `manonga` Rhino script payload verifies and
 * executes through the REAL engine on JVM CI (plan §11 — fixture smoke).
 *
 * Retargeted by the manonga v12 WASM promotion (7cdd92a): the promoted
 * public payload is now `v12/source.wasm` (`minAppVersion 9.9.0`), which
 * the Rhino runner must never be pointed at. This suite therefore drives
 * the ARCHIVED v11 payload (`dashboard/plugins/_archive/manonga/v11/` —
 * the formerly promoted stock, byte-identical to the `_incoming` staging
 * copy) — exactly the bytes the Rhino engine still serves to pre-9.9.0
 * apps. The v12 WASM guest is gated separately (`ManongaWasmTest`,
 * `WasmDeviceTest`); pointing this canary at it would silently change
 * what it proves.
 *
 * Asserts the same properties as before, against the archived stock:
 * - `source.js` bytes identical staging ↔ archived v11 (drift fails loudly);
 * - archived `plugin.json` verifies against the PINNED key via the real
 *   `ManifestParser` (same code path as devices) on production capabilities
 *   (v11 `minAppVersion 9.1.0` fits the 9.1.0 test host unchanged);
 * - `scriptSha256` pins the exact archived bytes (checked again at build);
 * - all five entries + `genres` execute against CAPTURED fixtures through a
 *   fake fetcher (no sockets) with shaped assertions.
 *
 * Paths resolve like `BundledPilotTest`: unit-test workdir is the `:app`
 * module dir, with a repo-root fallback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScriptCanaryTest {

    private fun dashboardFile(vararg parts: String): File {
        val rootChildren = System.getProperty("canary.root.children")
        val rel = "dashboard/" + parts.joinToString("/")
        // Primary: repo-anchored dir handed down by Gradle (see
        // testOptions.systemProperty in app/build.gradle.kts) — immune to
        // workdir/symlink layout guesses. Fallback: upward search for IDE runs.
        val anchored = System.getProperty("canary.dashboard.dir")
            ?.takeIf { it.isNotBlank() }
            ?.let { File(it, parts.joinToString("/")) }
        if (anchored != null) {
            if (anchored.isFile) return anchored
            error(
                "canary file missing: ${anchored.path} (repo-anchored; " +
                    "config-time rootChildren=$rootChildren; " +
                    "dir listing: ${anchored.parentFile?.list()?.take(12)})"
            )
        }
        val start = runCatching { File(System.getProperty("user.dir")).canonicalFile }
            .getOrElse { File(".").absoluteFile }
        val chain = generateSequence(start) { it.parentFile }.take(6).toList()
        val candidates = chain.map { File(it, rel) } + File(rel)
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "canary file missing: $rel (start=$start " +
                    "children=${start.list()?.take(12)} tried ${candidates.map { it.path }})"
            )
    }

    /**
     * The last Rhino-served manonga stock, pinned deliberately: unlike the
     * public promotion (which follows `index.json` and moved to the v12 WASM
     * guest), this canary must keep exercising the archived script payload
     * pre-9.9.0 devices still receive. Bump only when the Rhino-served stock
     * itself is superseded by a newer archived script version.
     */
    private val archivedVersion = 11

    private fun staging(name: String): ByteArray =
        dashboardFile("plugins", "_incoming", "manonga", name).readBytes()

    private fun archived(name: String): ByteArray =
        dashboardFile("plugins", "_archive", "manonga", "v$archivedVersion", name).readBytes()

    private fun fixture(name: String): ByteArray =
        dashboardFile("plugins", "_incoming", "manonga", "fixtures", name).readBytes()

    @Test
    fun stagedAndArchivedPayloadsAgree() {
        // source.js must be byte-identical staging ↔ archived v11; plugin.json
        // differs ONLY by the promote-time fields (scriptSha256 pin + signature).
        assertTrue(
            staging("source.js").contentEquals(archived("source.js"))
        )
        val staged = String(staging("plugin.json"), Charsets.UTF_8)
        val archivedJson = String(archived("plugin.json"), Charsets.UTF_8)
        assertTrue(archivedJson.contains("\"signature\": \"ed25519:official-1:"))
        assertTrue(!staged.contains("ed25519:official-1:"))
    }

    private fun verifiedManifest(): com.exapps.mangaworld.core.source.plugins.PluginManifest {
        val bytes = archived("plugin.json")
        // 9.1.0 host is deliberate and unchanged: archived v11 carries
        // minAppVersion 9.1.0, so the compat gate admits it exactly as a
        // pre-9.9.0 device would (the promoted v12 WASM manifest would be
        // INCOMPATIBLE here — by design; it is not this suite's subject).
        val parser = ManifestParser(
            trustedKeys = PluginTrust.pinnedKeys(),
            host = PluginTrust.productionCapabilities("9.1.0")
        )
        val result = parser.parseAndVerify(bytes)
        assertTrue(
            "archived v$archivedVersion Rhino canary must verify: $result",
            result is ManifestResult.Valid
        )
        result as ManifestResult.Valid
        assertEquals("manonga", result.manifest.id.value)
        assertEquals(archivedVersion, result.manifest.version)
        // The pin binds the exact archived bytes (checked again at build).
        assertEquals(
            result.manifest.scriptSha256,
            ScriptPluginLoader.sha256Hex(archived("source.js")).lowercase()
        )
        return result.manifest
    }

    private fun runner(): com.exapps.mangaworld.core.data.remote.scraper.MangaScraper {
        val manifest = verifiedManifest()
        val factory = ScriptRunnerFactory(
            ScriptContextFactory(),
            ScriptTestSupport.FakeFetcher(
                mutableMapOf(
                    "https://manonga.online/" to fixture("home.html"),
                    "https://manonga.online/manga-list?page=1" to fixture("browse-p1.html"),
                    "https://manonga.online/search?query=naruto" to fixture("search-naruto.json"),
                    "https://manonga.online/manga/a-dimwitted-monk-fell-from-heaven/" to
                        fixture("detail-a-dimwitted-monk.html"),
                    "https://manonga.online/manga/a-dimwitted-monk-fell-from-heaven/44" to
                        fixture("pages-ch44.html"),
                    "https://manonga.online/manga-list" to fixture("browse-p1.html")
                )
            ),
            ScriptLogger { _, _, _ -> },
            RecordingPluginTelemetry(),
            Dispatchers.Unconfined
        )
        return factory.create(manifest, archived("source.js")).getOrThrow()
    }

    @Test
    fun homeServes() = runTest {
        val home = runner().getHomeData().getOrThrow()
        assertTrue(home.featured.isNotEmpty())
        assertEquals("One Piece", home.featured.first().title)
        assertEquals("one-piece-", home.featured.first().slug)
        assertTrue(home.latestChapters.isNotEmpty())
        val latest = home.latestChapters.first()
        assertEquals("one-piece-", latest.mangaSlug)
        assertTrue(latest.chapterUrl.startsWith("https://manonga.online/"))
    }

    @Test
    fun browseServes() = runTest {
        val items = runner().browseManga(
            page = 1, genre = null, status = null, type = null,
            sortBy = com.exapps.mangaworld.domain.model.SortBy.LATEST
        ).getOrThrow()
        assertTrue(items.isNotEmpty())
        assertEquals("2-jikanme-hoken-taiiku", items.first().slug)
        assertTrue(items.first().coverUrl.startsWith("https://www.onma.top/"))
    }

    @Test
    fun searchServes() = runTest {
        val items = runner().searchManga("naruto").getOrThrow()
        assertTrue(items.any { it.title == "Naruto" && it.slug == "naruto_" })
    }

    @Test
    fun detailServes() = runTest {
        val detail = runner().getMangaDetail("a-dimwitted-monk-fell-from-heaven").getOrThrow()
        assertEquals("A \"Dimwitted\" Monk fell from Heaven", detail.title)
        assertEquals(44, detail.chapters.size)
        assertEquals(44f, detail.chapters.first().number)
        assertTrue(detail.chapters.first().url.startsWith("https://manonga.online/"))
        assertTrue(detail.genres.contains("كوميدي"))
    }

    @Test
    fun pagesServeDeduped() = runTest {
        val pages = runner().getChapterPages(
            "https://manonga.online/manga/a-dimwitted-monk-fell-from-heaven/44"
        ).getOrThrow()
        // 9 imgs in fixture, one duplicate + one logo: 8 unique page images.
        assertEquals(8, pages.size)
        assertTrue(pages.all { it.url.startsWith("https://www.onma.top/uploads/manga/") })
        assertEquals(
            "https://manonga.online/manga/a-dimwitted-monk-fell-from-heaven/44",
            pages.first().headers["Referer"]
        )
    }

    @Test
    fun genresServe() = runTest {
        val genres = runner().getGenres().getOrThrow()
        assertTrue(genres.contains("أكشن"))
        assertTrue(genres.size >= 30)
    }

    @Test
    fun homeServesLiveSnapshot() = runTest {
        // v9.1.9 diagnostic: the 9.1.9 fleet post-smoke (live network) rolled
        // back while every fixture gate stays green. Drive the REAL home path
        // against a byte-identical live snapshot (no sockets): a throw here
        // reproduces with a full JVM stack; a pass isolates the failure to
        // the on-device bridge fetch/policy layer.
        val live = dashboardFile(
            "plugins", "_incoming", "manonga", "diagnostics", "home-20260928.html"
        ).readBytes()
        val manifest = verifiedManifest()
        val factory = ScriptRunnerFactory(
            ScriptContextFactory(),
            ScriptTestSupport.FakeFetcher(
                mutableMapOf("https://manonga.online/" to live)
            ),
            ScriptLogger { _, _, _ -> },
            RecordingPluginTelemetry(),
            Dispatchers.Unconfined
        )
        val scraper = factory.create(manifest, archived("source.js")).getOrThrow()
        val home = scraper.getHomeData().getOrThrow()
        println(
            "LIVE-SNAPSHOT: featured=${home.featured.size} " +
                "latest=${home.latestChapters.size}"
        )
        assertTrue(home.featured.isNotEmpty())
        assertTrue(home.latestChapters.isNotEmpty())
    }
}
