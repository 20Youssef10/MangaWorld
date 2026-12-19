package com.exapps.mangaworld.core.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.sync.PluginSyncScheduler
import com.exapps.mangaworld.domain.model.AppSettings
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
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * F7 (Room v18) backup compatibility: SCHEMA_VERSION stays 4, chapter rows
 * carry the legacy numeric field plus an additive milli field, and import
 * prefers milli. Old float-only backups must land on the same milli values
 * a v18 export produces. Exercises the internal codec seams directly plus
 * one importFrom pass through mocked DAOs (LocalBackupManagerImportTest
 * pattern).
 */
class BackupMilliChapterTest {

    private fun newManager(): LocalBackupManager {
        val settings: SettingsRepository = mockk(relaxed = true)
        every { settings.getAppSettings() } returns flowOf(AppSettings())
        coEvery { settings.getStoredEnabledSources() } returns emptySet()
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
        return LocalBackupManager(
            context = mockk(relaxed = true),
            database = database,
            favoriteDao = mockk<FavoriteDao>(relaxed = true),
            historyDao = mockk<ReadingHistoryDao>(relaxed = true),
            readChapterDao = mockk<ReadChapterDao>(relaxed = true),
            progressDao = mockk<ReadingProgressDao>(relaxed = true),
            annotationDao = mockk(relaxed = true),
            readingStatsStore = mockk(relaxed = true),
            collectionManager = mockk(relaxed = true),
            bookmarkManager = mockk(relaxed = true),
            settingsRepository = settings,
            pluginIndex = mockk<PluginIndexStore>(relaxed = true),
            pluginSyncScheduler = mockk<PluginSyncScheduler>(relaxed = true),
            downloadTaskDao = mockk<DownloadTaskDao>(relaxed = true),
            pluginStore = mockk(relaxed = true)
        )
    }

    private fun importBytes(bytes: ByteArray): Triple<LocalBackupManager.ImportResult, ReadChapterDao, ReadingProgressDao> = runBlocking {
        val readChapterDao: ReadChapterDao = mockk(relaxed = true)
        val progressDao: ReadingProgressDao = mockk(relaxed = true)
        coEvery { progressDao.get(any(), any()) } returns null
        val historyDao: ReadingHistoryDao = mockk(relaxed = true)
        coEvery { historyDao.getByMangaId(any()) } returns null
        val settings: SettingsRepository = mockk(relaxed = true)
        every { settings.getAppSettings() } returns flowOf(AppSettings())
        coEvery { settings.getStoredEnabledSources() } returns emptySet()
        val resolver: ContentResolver = mockk(relaxed = true)
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(bytes) }
        val context: Context = mockk(relaxed = true)
        every { context.contentResolver } returns resolver
        val database: MangaDatabase = mockk(relaxed = true)
        // Room 2.8.5 withTransaction pinning — see newManager().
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
            favoriteDao = mockk(relaxed = true),
            historyDao = historyDao,
            readChapterDao = readChapterDao,
            progressDao = progressDao,
            annotationDao = mockk(relaxed = true),
            readingStatsStore = mockk(relaxed = true),
            collectionManager = mockk(relaxed = true),
            bookmarkManager = mockk(relaxed = true),
            settingsRepository = settings,
            pluginIndex = mockk<PluginIndexStore>(relaxed = true),
            pluginSyncScheduler = mockk<PluginSyncScheduler>(relaxed = true),
            downloadTaskDao = mockk<DownloadTaskDao>(relaxed = true),
            pluginStore = mockk(relaxed = true)
        )
        Triple(manager.importFrom(mockk<Uri>(relaxed = true)), readChapterDao, progressDao)
    }

    // ---- Parser precedence: milli wins, float-only converts ----

    @Test
    fun oldFloatOnlyReadChapterParsesToMilli() {
        val manager = newManager()
        val entity = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 10.100000381469727)
                .put("readAt", 5L)
                .toReadChapterEntity()
        }
        assertEquals(10100L, entity.chapterNumberMilli)
    }

    @Test
    fun milliFieldWinsOverDisagreeingNumber() {
        val manager = newManager()
        val entity = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 99.9)
                .put("chapterNumberMilli", 10500L)
                .put("readAt", 5L)
                .toReadChapterEntity()
        }
        assertEquals(10500L, entity.chapterNumberMilli)
    }

    @Test
    fun oldFloatOnlyProgressAndHistoryParseToMilli() {
        val manager = newManager()
        val progress = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 0.5)
                .put("currentPage", 3)
                .put("totalPages", 20)
                .put("updatedAt", 9L)
                .toProgressEntity()
        }
        assertEquals(500L, progress.chapterNumberMilli)
        val history = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("slug", "s")
                .put("title", "t")
                .put("coverUrl", "")
                .put("sourceId", "azora")
                .put("lastChapterNumber", 2.5)
                .put("lastChapterUrl", "ch2")
                .put("lastReadAt", 11L)
                .toHistoryEntity()
        }
        assertEquals(2500L, history.lastChapterNumberMilli)
    }

    @Test
    fun progressAndHistoryCountsAreClamped() {
        // DB-13: inverted/negative page and chapter counters from a crafted
        // backup are clamped at parse instead of persisting verbatim.
        val manager = newManager()
        val inverted = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 0.5)
                .put("currentPage", 99)
                .put("totalPages", 10)
                .put("updatedAt", 9L)
                .toProgressEntity()
        }
        assertEquals(10, inverted.totalPages)
        assertEquals(10, inverted.currentPage)

        val negative = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 0.5)
                .put("currentPage", -5)
                .put("totalPages", -3)
                .put("updatedAt", 9L)
                .toProgressEntity()
        }
        assertEquals(0, negative.totalPages)
        assertEquals(0, negative.currentPage)

        val history = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("slug", "s")
                .put("title", "t")
                .put("coverUrl", "")
                .put("sourceId", "azora")
                .put("lastChapterNumber", 2.5)
                .put("lastChapterUrl", "ch2")
                .put("lastReadAt", 11L)
                .put("readChapters", 50)
                .put("totalChapters", -1)
                .put("durationMs", -7L)
                .toHistoryEntity()
        }
        assertEquals(0, history.totalChapters)
        assertEquals(0, history.readChapters)
        assertEquals(0L, history.durationMs)
    }

    @Test
    fun milliFieldWinsForHistoryAndNegativeIsPreserved() {
        val manager = newManager()
        val history = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("slug", "s")
                .put("title", "t")
                .put("coverUrl", "")
                .put("sourceId", "azora")
                .put("lastChapterNumber", 9.9)
                .put("lastChapterNumberMilli", -1500L)
                .put("lastChapterUrl", "ch")
                .put("lastReadAt", 11L)
                .toHistoryEntity()
        }
        assertEquals(-1500L, history.lastChapterNumberMilli)
    }

    // CODE-F7 F-3: a malformed-typed milli must fall back to the legacy
    // numeric field, never drop an otherwise-valid row or silently truncate.
    // The legacy values below deliberately disagree with the milli spellings
    // so the asserted milli can only have come from the fallback path.

    @Test
    fun malformedStringMilliFallsBackToLegacyNumber() {
        val manager = newManager()
        val entity = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 10.5)
                .put("chapterNumberMilli", "9999")
                .put("readAt", 5L)
                .toReadChapterEntity()
        }
        assertEquals(10500L, entity.chapterNumberMilli)
    }

    @Test
    fun malformedBooleanMilliFallsBackToLegacyNumber() {
        val manager = newManager()
        val entity = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 0.5)
                .put("chapterNumberMilli", true)
                .put("readAt", 5L)
                .toReadChapterEntity()
        }
        assertEquals(500L, entity.chapterNumberMilli)
    }

    @Test
    fun fractionalMilliFallsBackInsteadOfTruncating() {
        val manager = newManager()
        val entity = with(manager) {
            JSONObject()
                .put("mangaId", "m")
                .put("chapterNumber", 10.51)
                .put("chapterNumberMilli", 10500.9)
                .put("readAt", 5L)
                .toReadChapterEntity()
        }
        // Legacy-derived 10510, never the truncated 10500 of the milli field.
        assertEquals(10510L, entity.chapterNumberMilli)
    }

    @Test
    fun malformedMilliWithoutLegacyNumberThrowsSoRowDrops() {
        val manager = newManager()
        val byString = runCatching {
            with(manager) {
                JSONObject()
                    .put("mangaId", "m")
                    .put("chapterNumberMilli", "10500")
                    .put("readAt", 5L)
                    .toReadChapterEntity()
            }
        }
        assertTrue(byString.isFailure)
        val byFraction = runCatching {
            with(manager) {
                JSONObject()
                    .put("mangaId", "m")
                    .put("chapterNumberMilli", 10500.9)
                    .put("readAt", 5L)
                    .toReadChapterEntity()
            }
        }
        assertTrue(byFraction.isFailure)
    }

    @Test
    fun outOfRangeIntegralMilliStillHardDropsEvenWithLegacyNumber() {
        // Verifier guidance kept: the codec-range require stays a hard drop
        // for a well-typed integral milli; only malformed-typed/fractional
        // values fall back. Pins the distinction so a future refactor that
        // widens the fallback to range failures fails loudly here.
        val manager = newManager()
        val result = runCatching {
            with(manager) {
                JSONObject()
                    .put("mangaId", "m")
                    .put("chapterNumber", 10.5)
                    .put("chapterNumberMilli", 9_000_000_000_000_001L)
                    .put("readAt", 5L)
                    .toReadChapterEntity()
            }
        }
        assertTrue(result.isFailure)
    }

    @Test
    fun outOfRangeNumberWithoutMilliThrowsSoRowDrops() {
        val manager = newManager()
        val result = runCatching {
            with(manager) {
                JSONObject()
                    .put("mangaId", "m")
                    .put("chapterNumber", 1e20)
                    .put("readAt", 5L)
                    .toReadChapterEntity()
            }
        }
        assertTrue(result.isFailure)
    }

    // ---- Export shape: both fields, number derived from milli ----

    @Test
    fun exportContainsBothNumberAndMilliFields() {
        val manager = newManager()
        val readJson = with(manager) {
            com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity("m", 10100L, 7L).toJson()
        }
        assertEquals(10.1, readJson.getDouble("chapterNumber"), 0.0)
        assertEquals(10100L, readJson.getLong("chapterNumberMilli"))

        val progressJson = with(manager) {
            com.exapps.mangaworld.core.data.local.entity.ReadingProgressEntity("m", -1500L, 1, 9, 3L).toJson()
        }
        assertEquals(-1.5, progressJson.getDouble("chapterNumber"), 0.0)
        assertEquals(-1500L, progressJson.getLong("chapterNumberMilli"))

        val historyJson = with(manager) {
            com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity(
                mangaId = "m", slug = "s", title = "t", coverUrl = "", sourceId = "azora",
                lastChapterNumberMilli = 2500L, lastChapterUrl = "ch2", lastReadAt = 11L
            ).toJson()
        }
        assertEquals(2.5, historyJson.getDouble("lastChapterNumber"), 0.0)
        assertEquals(2500L, historyJson.getLong("lastChapterNumberMilli"))
    }

    // ---- End-to-end import: old backup lands on milli, v5 still rejected ----

    @Test
    fun oldFloatOnlyBackupImportsToSameMilli() {
        val backup = JSONObject()
            .put("schemaVersion", 4)
            .put("readChapters", JSONArray().put(
                JSONObject().put("mangaId", "m").put("chapterNumber", 10.100000381469727).put("readAt", 5L)
            ))
            .put("progress", JSONArray().put(
                JSONObject().put("mangaId", "m").put("chapterNumber", 0.5)
                    .put("currentPage", 3).put("totalPages", 20).put("updatedAt", 9L)
            ))
            .toString().toByteArray()
        val (result, readChapterDao, progressDao) = importBytes(backup)
        assertTrue(result is LocalBackupManager.ImportResult.Success)
        coVerify {
            readChapterDao.markRead(match { it.mangaId == "m" && it.chapterNumberMilli == 10100L })
        }
        coVerify {
            progressDao.save(match { it.mangaId == "m" && it.chapterNumberMilli == 500L })
        }
    }

    @Test
    fun newerSchemaVersionIsStillRejected() {
        val backup = JSONObject()
            .put("schemaVersion", 5)
            .put("readChapters", JSONArray())
            .toString().toByteArray()
        val (result, _, _) = importBytes(backup)
        assertTrue(result is LocalBackupManager.ImportResult.NewerSchema)
    }
}
