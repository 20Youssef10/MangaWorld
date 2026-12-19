package com.exapps.mangaworld.core.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.source.plugins.CappedBytes
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.sync.PluginSyncScheduler
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * M-2/M-2b/B-M5 importFrom integration tests. The provider double reports
 * no SIZE (relaxed query returns no row/cursor, so the size fast-path reads
 * -1) — exactly the cloud-SAF case that used to fall through to an
 * unbounded readText(). Room 2.8.5's withTransaction runs its block on
 * transactionExecutor and resumes the caller from there — the database
 * mock pins every member that path touches (async executor, real
 * ThreadLocal, explicit transaction calls); see the stub site below.
 */
class LocalBackupManagerImportTest {

    private val storedSettings = AppSettings(
        theme = AppTheme.DARK,
        enabledSources = setOf("azora"),
        biometricLockEnabled = true,
        secureReaderEnabled = true,
        showLibraryPublic = false
    )

    private class Harness(
        val result: LocalBackupManager.ImportResult,
        val settings: SettingsRepository,
        val favoriteDao: FavoriteDao
    )

    private fun importBytes(bytes: ByteArray): Harness = runBlocking {
        val settings: SettingsRepository = mockk(relaxed = true)
        every { settings.getAppSettings() } returns flowOf(storedSettings)
        coEvery { settings.getStoredEnabledSources() } returns setOf("azora")

        val favoriteDao: FavoriteDao = mockk(relaxed = true)
        coEvery { favoriteDao.getById(any()) } returns null

        val resolver: ContentResolver = mockk(relaxed = true)
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(bytes) }
        val context: Context = mockk(relaxed = true)
        every { context.contentResolver } returns resolver

        val database: MangaDatabase = mockk(relaxed = true)
        // Room 2.8.5 withTransaction hands the block to transactionExecutor
        // and resumes the caller from a nested runBlocking inside that task,
        // in a context built from suspendingTransactionContext plus
        // begin/setSuccessful/endTransaction. The Room 2.6-era direct-
        // executor stub hangs that hand-off under an outer runBlocking
        // (CI run 50433899417), and a relaxed mock's ThreadLocal is a child
        // mock — pin every member Room touches: a real async executor
        // (daemon, so pools cannot block JVM exit), a real ThreadLocal, and
        // explicit no-op transaction calls.
        every { database.transactionExecutor } returns
            java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                Thread(task).apply { isDaemon = true }
            }
        every { database.suspendingTransactionContext } returns ThreadLocal<CoroutineContext>()
        every { database.beginTransaction() } returns Unit
        every { database.setTransactionSuccessful() } returns Unit
        every { database.endTransaction() } returns Unit
        every { database.inTransaction() } returns false

        val manager = LocalBackupManager(
            context = context,
            database = database,
            favoriteDao = favoriteDao,
            historyDao = mockk(relaxed = true),
            readChapterDao = mockk(relaxed = true),
            progressDao = mockk(relaxed = true),
            annotationDao = mockk(relaxed = true),
            readingStatsStore = mockk(relaxed = true),
            collectionManager = mockk(relaxed = true),
            bookmarkManager = mockk(relaxed = true),
            settingsRepository = settings,
            pluginIndex = mockk<PluginIndexStore>(relaxed = true),
            pluginSyncScheduler = mockk<PluginSyncScheduler>(relaxed = true),
            downloadTaskDao = mockk(relaxed = true),
            pluginStore = mockk(relaxed = true)
        )
        Harness(manager.importFrom(mockk<Uri>(relaxed = true)), settings, favoriteDao)
    }

    private fun fixtureJson(includeSecurityKeys: Boolean): String {
        val appSettings = JSONObject()
            .put("theme", "LIGHT")
            .put("enabledSources", JSONArray(listOf("asq3")))
            .put("imageCacheLimitMb", 99999)
            .put("cleanupAfterHours", -5)
            .put("downloadOnWifiOnly", false)
        if (includeSecurityKeys) {
            appSettings
                .put("biometricLockEnabled", false)
                .put("secureReaderEnabled", false)
                .put("showLibraryPublic", true)
        }
        val favorite = JSONObject()
            .put("mangaId", "azora_some-slug")
            .put("slug", "some-slug")
            .put("title", "Some Title")
            .put("coverUrl", "https://example.com/cover.jpg")
            .put("sourceId", "azora")
            .put("addedAt", 123L)
            .put("readChapters", 1)
            .put("totalChapters", 10)
        return JSONObject()
            .put("schemaVersion", 4)
            .put("favorites", JSONArray().put(favorite))
            .put("appSettings", appSettings)
            .put("readerSettings", JSONObject().put("brightness", 5.0).put("pageSpacing", 999))
            // B-M5: download sections must be ignored entirely — the manager
            // holds no download DAO and import reads no download keys.
            .put("downloads", JSONArray().put(JSONObject().put("mangaId", "azora_some-slug")))
            .put("downloadTasks", JSONArray().put(JSONObject().put("id", "task-1")))
            .put("downloadedManga", JSONArray().put(JSONObject().put("mangaId", "azora_some-slug")))
            .toString()
    }

    // Round-3 C L-1: import NEVER writes the trio — exactly zero calls
    // to all three setters (stronger than value-echo assertions; a
    // snapshot write-back or fail-open default write would fail here).
    private fun assertStoredSecurityKept(settings: SettingsRepository) {
        coVerify(exactly = 0) { settings.setBiometricLock(any()) }
        coVerify(exactly = 0) { settings.setSecureReader(any()) }
        coVerify(exactly = 0) { settings.setShowLibraryPublic(any()) }
    }

    @Test
    fun importFromPresentSecurityKeysDoNotOverwriteStoredValues() {
        val harness = importBytes(fixtureJson(includeSecurityKeys = true).toByteArray())

        val success = harness.result as? LocalBackupManager.ImportResult.Success
        assertTrue("expected Success but was ${harness.result}", success != null)
        assertEquals(1, success!!.favorites)
        coVerify(exactly = 1) { harness.favoriteDao.insert(any()) }

        assertStoredSecurityKept(harness.settings)
        // Non-security settings from the same file still apply, clamped.
        coVerify { harness.settings.updateTheme(AppTheme.LIGHT) }
        coVerify { harness.settings.setEnabledSources(setOf("asq3")) }
        coVerify { harness.settings.setDownloadOnWifiOnly(false) }
        coVerify { harness.settings.setImageCacheLimitMb(2000) }
        coVerify { harness.settings.setCleanupAfterHours(1) }
        coVerify { harness.settings.updateBrightness(1f) }
        coVerify { harness.settings.updatePageSpacing(30) }
    }

    // Roaming theme customisation + shelf toggles also ride the local
    // backup (additive schema v4): a backup carrying the keys imports them
    // through the repository setters with the parsed values.
    @Test
    fun importFromThemeKeysAppliesParsedValues() {
        val appSettings = JSONObject()
            .put("theme", "LIGHT")
            .put("themePresetId", "emerald")
            .put("customAccentArgb", 0xFF00FF00L)
            .put("themeShape", "SHARP")
            .put("themeDensity", "COMPACT")
            .put("showFeaturedShelf", false)
            .put("showSuggestedShelf", true)
            .put("showTrendingShelf", false)
        val json = JSONObject()
            .put("schemaVersion", 4)
            .put("favorites", JSONArray())
            .put("appSettings", appSettings)
            .put("readerSettings", JSONObject())
            .toString()
        val harness = importBytes(json.toByteArray())

        assertTrue(harness.result is LocalBackupManager.ImportResult.Success)
        coVerify(exactly = 1) { harness.settings.setThemePreset("emerald") }
        coVerify(exactly = 1) { harness.settings.setCustomAccent(0xFF00FF00L) }
        coVerify(exactly = 1) { harness.settings.setThemeShape(ThemeShapePreference.SHARP) }
        coVerify(exactly = 1) { harness.settings.setThemeDensity(ThemeDensityPreference.COMPACT) }
        coVerify(exactly = 1) { harness.settings.setShowFeaturedShelf(false) }
        coVerify(exactly = 1) { harness.settings.setShowSuggestedShelf(true) }
        coVerify(exactly = 1) { harness.settings.setShowTrendingShelf(false) }
    }

    // An old backup without the theme keys parses them to their defaults
    // (dark_core / null / DEFAULT / STANDARD, shelves shown) and importing
    // one therefore resets customisation — the documented semantics.
    @Test
    fun importFromOldBackupWithoutThemeKeysAppliesDefaults() {
        val harness = importBytes(fixtureJson(includeSecurityKeys = false).toByteArray())

        assertTrue(harness.result is LocalBackupManager.ImportResult.Success)
        coVerify(exactly = 1) { harness.settings.setThemePreset("dark_core") }
        coVerify(exactly = 1) { harness.settings.setCustomAccent(null) }
        coVerify(exactly = 1) { harness.settings.setThemeShape(ThemeShapePreference.DEFAULT) }
        coVerify(exactly = 1) { harness.settings.setThemeDensity(ThemeDensityPreference.STANDARD) }
        coVerify(exactly = 1) { harness.settings.setShowFeaturedShelf(true) }
        coVerify(exactly = 1) { harness.settings.setShowSuggestedShelf(true) }
        coVerify(exactly = 1) { harness.settings.setShowTrendingShelf(true) }
    }

    @Test
    fun importFromAbsentSecurityKeysKeepStoredValues() {
        val harness = importBytes(fixtureJson(includeSecurityKeys = false).toByteArray())

        assertTrue(harness.result is LocalBackupManager.ImportResult.Success)
        assertStoredSecurityKept(harness.settings)
    }

    @Test
    fun importFromUnknownSizeOversizedStreamReturnsTooLarge() {
        val oversized = ByteArray(32 * 1024 * 1024 + 1)
        val harness = importBytes(oversized)

        assertEquals(LocalBackupManager.ImportResult.TooLarge, harness.result)
        coVerify(exactly = 0) { harness.favoriteDao.insert(any()) }
        coVerify(exactly = 0) { harness.settings.updateTheme(any()) }
    }

    @Test
    fun readCappedBackupTextAtCapPassesAndPastCapThrows() {
        val atCap = readCappedBackupText(ByteArrayInputStream("12345678".toByteArray()), maxBytes = 8)
        assertEquals("12345678", atCap)
        try {
            readCappedBackupText(ByteArrayInputStream("123456789".toByteArray()), maxBytes = 8)
            fail("expected CappedBytes.TooLarge past the cap")
        } catch (e: CappedBytes.TooLarge) {
            // Expected.
        }
    }

    // M-1b: downloads-only data counts as local library data (the account
    // switch must snapshot/confirm rather than wipe blind), and a fully
    // empty library does not.
    @Test
    fun hasLocalLibraryDataDownloadsOnlyTrueEmptyFalse() = runBlocking {
        val downloadTaskDao: DownloadTaskDao = mockk(relaxed = true)
        val readingStatsStore: ReadingStatsStore = mockk(relaxed = true)
        coEvery { readingStatsStore.snapshot() } returns JSONObject()
        val collectionManager: CollectionManager = mockk(relaxed = true)
        coEvery { collectionManager.snapshot() } returns emptyList()
        val bookmarkManager: BookmarkManager = mockk(relaxed = true)
        every { bookmarkManager.snapshot() } returns emptyMap()
        val favoriteDao: FavoriteDao = mockk(relaxed = true)
        coEvery { favoriteDao.getAllLibraryEntries() } returns emptyList()
        val manager = LocalBackupManager(
            context = mockk(relaxed = true),
            database = mockk(relaxed = true),
            favoriteDao = favoriteDao,
            historyDao = mockk(relaxed = true),
            readChapterDao = mockk(relaxed = true),
            progressDao = mockk(relaxed = true),
            annotationDao = mockk(relaxed = true),
            readingStatsStore = readingStatsStore,
            collectionManager = collectionManager,
            bookmarkManager = bookmarkManager,
            settingsRepository = mockk(relaxed = true),
            pluginIndex = mockk(relaxed = true),
            pluginSyncScheduler = mockk(relaxed = true),
            downloadTaskDao = downloadTaskDao,
            pluginStore = mockk(relaxed = true)
        )
        coEvery { downloadTaskDao.hasDownloadData() } returns true
        assertTrue(manager.hasLocalLibraryData())
        coEvery { downloadTaskDao.hasDownloadData() } returns false
        assertTrue(!manager.hasLocalLibraryData())
    }

    // Round-3 C L-1: the withStoredDeviceLocalSecurity unit test is
    // deleted with the helper — import simply never writes the trio
    // (pinned by assertStoredSecurityKept's exactly=0 above).
}
