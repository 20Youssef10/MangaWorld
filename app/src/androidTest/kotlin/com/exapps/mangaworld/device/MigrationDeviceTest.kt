package com.exapps.mangaworld.device

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.testing.MigrationTestHelper
import com.exapps.mangaworld.core.data.local.MangaDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * U-08 regression net (Stage 0): executed Room migrations over schema files —
 * the gap that let MW-DB-001 (MIGRATION_8_9/9_10 crash-loop on v8/v9 devices)
 * ship. The inherited crash path is guarded in `addAllIndices` (indices only
 * where table+column exist), so 14→16 must succeed on a bare v14 database;
 * rows and the 13_14-era `batchId`/`download_batches` data must survive.
 *
 * Schema files live in `app/schemas/.../` and are wired into androidTest
 * assets via sourceSets (see `app/build.gradle.kts`). This suite only runs on
 * device (Firebase Test Lab) — it opens real SQLite.
 *
 * Naming note: this class previously needed the `ZZ` prefix because the
 * `PluginLifecycleDeviceTest` was racing the boot `PluginSyncWorker`
 * (upgrading pilots to the published v2 mid-run). That suite now seeds
 * `last_sync_ms` to now, making itself hermetic — no ordering requirement
 * remains here.
 */
@RunWith(AndroidJUnit4::class)
class MigrationDeviceTest {

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        MangaDatabase::class.java
    )

    @Test
    fun migrate15to16_preservesRowsAndCreatesPluginIndex() {
        helper.createDatabase("mig15", 15).apply {
            execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, isFavorite) VALUES ('m1','s1','T1','https://example.com/a.jpg','hijala',1,0,0,1)")
            execSQL("INSERT INTO download_batches (id, mangaId, mangaTitle, totalChapters, completedChapters, failedChapters, completionNotified, createdAt, updatedAt) VALUES ('b1','m1','T1',3,1,0,0,1,1)")
            close()
        }
        val db = helper.runMigrationsAndValidate("mig15", 16, true, MangaDatabase.MIGRATION_15_16)
        db.query("SELECT COUNT(*) FROM favorites").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        db.query("PRAGMA table_info(plugin_index)").use { cur ->
            val cols = mutableListOf<String>()
            while (cur.moveToNext()) cols.add(cur.getString(cur.getColumnIndexOrThrow("name")))
            assertEquals(
                listOf("id", "activeVersion", "previousVersion", "origin", "status", "manifestJson", "updatedAt"),
                cols
            )
        }
        db.close()
    }

    @Test
    fun migrate14to16_doesNotCrashAndPreservesBatchData() {
        // v14-era database: no batchId column, no download_batches table, no
        // home_cache, no plugin_index. Running 14→15→16 exercises the full
        // current chain on the smallest schema the repo actually commits.
        helper.createDatabase("mig14", 14).apply {
            execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, isFavorite) VALUES ('m2','s2','T2','https://example.com/b.jpg','hijala',2,0,0,1)")
            close()
        }
        val db = helper.runMigrationsAndValidate(
            "mig14", 16, true,
            MangaDatabase.MIGRATION_14_15,
            MangaDatabase.MIGRATION_15_16
        )
        db.query("SELECT COUNT(*) FROM favorites").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('home_cache','plugin_index')").use { cur ->
            val tables = mutableListOf<String>()
            while (cur.moveToNext()) tables.add(cur.getString(0))
            assertEquals(listOf("home_cache", "plugin_index"), tables.sorted())
        }
        db.close()
    }

    @Test
    fun migration8to9_indexGuardDoesNotCrashOnPreBatchSchema() {
        // Direct guard check: a v8 database predates batchId/download_batches,
        // so addAllIndices must skip those indices instead of throwing
        // "no such column: batchId" (MW-DB-001).
        val factory = FrameworkSQLiteOpenHelperFactory()
        val cfg = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("mig8guard").callback(
                object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(8) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE reading_history (mangaId TEXT NOT NULL PRIMARY KEY, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL DEFAULT '', lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL DEFAULT 0, totalChapters INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE read_chapters (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, readAt INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE TABLE download_tasks (mangaId TEXT NOT NULL, chapterUrl TEXT NOT NULL, status TEXT NOT NULL, updatedAt INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE reading_progress (mangaId TEXT NOT NULL PRIMARY KEY, chapterNumber REAL NOT NULL DEFAULT 0, pageNumber INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE manga_cache (mangaId TEXT NOT NULL PRIMARY KEY, sourceId TEXT NOT NULL, chaptersJson TEXT NOT NULL DEFAULT '', cachedAt INTEGER NOT NULL DEFAULT 0)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, old: Int, new: Int) = Unit
                }
            ).build()
        val helper8 = factory.create(cfg)
        val db8 = helper8.writableDatabase
        MangaDatabase.MIGRATION_8_9.migrate(db8)
        // If we reach here, the guard held — pre-fix this threw SQLiteException.
        db8.query("SELECT name FROM sqlite_master WHERE type='index' AND name='index_download_tasks_batchId'").use { cur ->
            assertFalse("batchId index must be skipped on pre-batch schema", cur.moveToFirst())
        }
        db8.query("SELECT name FROM sqlite_master WHERE type='index' AND name='index_download_tasks_mangaId'").use { cur ->
            assertEquals(true, cur.moveToFirst())
        }
        db8.close()
        helper8.close()
    }

    @Test
    fun migration8to9_recreatesStaleColumnTablesAndPreservesRows() {
        // F4 (H-5 triage): the committed 8.json is idealised (hand-derived)
        // and carries neither stale column, so no MigrationTestHelper-created
        // v8 database can enter the
        // recreation branches of MIGRATION_8_9. Hand-build the stale-column
        // variant (same FrameworkSQLiteOpenHelperFactory pattern as the
        // guard test above), seed rows, run the migration directly, and
        // assert the recreated tables keep the rows under the new shape.
        context.deleteDatabase("mig8stale")
        val factory = FrameworkSQLiteOpenHelperFactory()
        val cfg = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("mig8stale").callback(
                object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(8) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE reading_history (mangaId TEXT NOT NULL PRIMARY KEY, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterId TEXT NOT NULL DEFAULT '', lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL DEFAULT '', lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL DEFAULT 0, totalChapters INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE read_chapters (mangaId TEXT NOT NULL, chapterId TEXT NOT NULL DEFAULT '', chapterNumber REAL NOT NULL, readAt INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE TABLE download_tasks (mangaId TEXT NOT NULL, chapterUrl TEXT NOT NULL, status TEXT NOT NULL, updatedAt INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE reading_progress (mangaId TEXT NOT NULL PRIMARY KEY, chapterNumber REAL NOT NULL DEFAULT 0, currentPage INTEGER NOT NULL DEFAULT 0, totalPages INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0)")
                        db.execSQL("CREATE TABLE manga_cache (mangaId TEXT NOT NULL PRIMARY KEY, sourceId TEXT NOT NULL, chaptersJson TEXT NOT NULL DEFAULT '', cachedAt INTEGER NOT NULL DEFAULT 0)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, old: Int, new: Int) = Unit
                }
            ).build()
        val helper8 = factory.create(cfg)
        val db8 = helper8.writableDatabase
        db8.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters) VALUES ('m8s','s8s','T8S','https://example.com/s.jpg','hijala','legacy-chapter-id',7.5,'https://example.com/ch7',100,3,12)")
        db8.execSQL("INSERT INTO read_chapters (mangaId, chapterId, chapterNumber, readAt) VALUES ('m8s','legacy-7',7.5,99)")
        MangaDatabase.MIGRATION_8_9.migrate(db8)
        db8.query("PRAGMA table_info(reading_history)").use { cur ->
            val cols = mutableListOf<String>()
            while (cur.moveToNext()) cols.add(cur.getString(cur.getColumnIndexOrThrow("name")))
            assertEquals(
                listOf("mangaId", "slug", "title", "coverUrl", "sourceId", "lastChapterNumber", "lastChapterUrl", "lastReadAt", "readChapters", "totalChapters"),
                cols
            )
        }
        db8.query("SELECT lastChapterNumber, readChapters, totalChapters FROM reading_history WHERE mangaId = 'm8s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(7.5, cur.getDouble(0), 0.0)
            assertEquals(3, cur.getInt(1))
            assertEquals(12, cur.getInt(2))
        }
        db8.query("PRAGMA table_info(read_chapters)").use { cur ->
            val cols = mutableListOf<String>()
            while (cur.moveToNext()) cols.add(cur.getString(cur.getColumnIndexOrThrow("name")))
            assertEquals(listOf("mangaId", "chapterNumber", "readAt"), cols)
        }
        db8.query("SELECT chapterNumber, readAt FROM read_chapters WHERE mangaId = 'm8s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(7.5, cur.getDouble(0), 0.0)
            assertEquals(99, cur.getInt(1))
        }
        db8.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('reading_history_new','read_chapters_new')").use { cur ->
            assertFalse("recreation scratch tables must not survive the migration", cur.moveToFirst())
        }
        db8.query("SELECT name FROM sqlite_master WHERE type='index' AND name='index_reading_history_lastReadAt'").use { cur ->
            assertEquals(true, cur.moveToFirst())
        }
        db8.query("SELECT name FROM sqlite_master WHERE type='index' AND name='index_read_chapters_mangaId'").use { cur ->
            assertEquals(true, cur.moveToFirst())
        }
        db8.close()
        helper8.close()
    }

    /**
     * U-08 completion: run the FULL 8→16 chain step-by-step. Room's
     * `runMigrationsAndValidate` compares the resulting schema against the
     * committed 16.json, but migrations 10_11→13_14 `ADD COLUMN ... DEFAULT`
     * which SQLite records as `dflt_value` while the Room export carries no
     * `defaultValue` (Room-canonical catch — `@ColumnInfo(defaultValue=...)`
     * is absent codebase-wide).
     *
     * Provenance correction (H-5, 2026-12-14): 14.json is a genuine KSP
     * export (commit 3af4be4b, from the CI room-schemas artifact) and the
     * committed 16.json is likewise genuine KSP-generated — regenerated in
     * CI run 49389878135 (2026-12-14) after the Generate step was fixed to
     * delete + force-rerun, and installed verbatim. That replaced the
     * hand-derived 16.json from d345a2fd (derived from 15.json +
     * plugin_index "pending CI KSP regeneration"; copied 3f4b3515…
     * identityHash, literal plugin_index table name). An earlier version of
     * this KDoc claimed byte-identity with the CI KSP artifact as proof
     * strict comparison was unnecessary; that claim was withdrawn — at HEAD
     * the uploaded artifact was byte-identical to the committed files only
     * because the KSP step was UP-TO-DATE and never rewrote them (run
     * 49334312372). 8..13 and 15 remain hand-derived (15's identityHash is
     * the copied 3f4b3515… placeholder), so this test still asserts
     * *behaviour* (each migration applies without crash and seeded rows
     * survive intact) and semantic shape for the chain as a whole. See
     * tmp/review/fix-DB-schema-provenance-2026-12-14.md (§1-3) and CI run
     * 49389878135.
     */
    @Test
    fun migrate8to16_fullChainSurvivesSeedData() {
        // Stepwise migration over the committed 8..16 JSONs. `validateDropped`
        // is false for the ALTER steps because SQLite persists the migration's
        // DEFAULT clause (`dflt_value`) which Room's exported schema does not
        // carry (see KDoc): strict comparison would fail on the export format,
        // not on real drift — so behaviour (rows + tables) is asserted instead.
        helper.createDatabase("mig8", 8).apply {
            execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters) VALUES ('m3','s3','T3','https://example.com/c.jpg','hijala',3,0,0)")
            execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters) VALUES ('m3','s3','T3','https://example.com/c.jpg','hijala',2.5,'https://example.com/ch2',4,1,9)")
            execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m3',2.5,5)")
            close()
        }
        val steps = listOf(
            8 to MangaDatabase.MIGRATION_8_9,
            9 to MangaDatabase.MIGRATION_9_10,
            10 to MangaDatabase.MIGRATION_10_11,
            11 to MangaDatabase.MIGRATION_11_12,
            12 to MangaDatabase.MIGRATION_12_13,
            13 to MangaDatabase.MIGRATION_13_14,
            14 to MangaDatabase.MIGRATION_14_15
        )
        for ((from, mig) in steps) {
            // MigrationTestHelper: the DB file is NAMED by the database name,
            // not versioned — `runMigrationsAndValidate("mig8", from+1, ...)`
            // migrates mig8 in place each hop. validateDropped=false for the
            // ALTER-with-DEFAULT steps (SQLite dflt_value vs Room export).
            helper.runMigrationsAndValidate("mig8", from + 1, false, mig).close()
        }
        val out = helper.runMigrationsAndValidate("mig8", 16, true, MangaDatabase.MIGRATION_15_16)
        out.query("SELECT COUNT(*) FROM favorites").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        out.query("SELECT COUNT(*) FROM reading_history").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        out.query("SELECT COUNT(*) FROM read_chapters").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        out.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('download_batches','home_cache','plugin_index')").use { cur ->
            val tables = mutableListOf<String>()
            while (cur.moveToNext()) tables.add(cur.getString(0))
            assertEquals(listOf("download_batches", "home_cache", "plugin_index"), tables.sorted())
        }
        out.close()
    }

    private fun dbPath(name: String): String =
        context.getDatabasePath(name).absolutePath

    private fun copyDb(from: String, to: String) {
        val src = java.io.File(from)
        val dst = java.io.File(to).also { it.parentFile?.mkdirs() }
        if (src.exists() && !dst.exists()) {
            src.copyTo(dst, overwrite = false)
        }
    }
}
