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

    // DB-F7 F-1 (round 3): strict hops against the committed 17.json/18.json
    // assets (genuine KSP exports, present at HEAD). These pin column types,
    // NOT NULL, dflt_value and PK composition via Room TableInfo validation —
    // the hand-built tests below assert names/values only. Hand-built tests
    // are kept: they cover fixture cohorts (ALTER-appended column order,
    // DEFAULT-0 readAt, beyond-guard rows) a schema-asset DB cannot express.

    @Test
    fun migrate16to17_strictValidationAgainstCommitted17() {
        helper.createDatabase("mig16strict", 16).apply {
            execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, readingStatus, isFavorite) VALUES ('m16s','s16s','T16S','https://example.com/a.jpg','hijala',10,2,9,'reading',1)")
            execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('m16s','s16s','T16S','https://example.com/a.jpg','hijala',2.5,'https://example.com/ch2',11,2,9,42)")
            execSQL("INSERT INTO download_tasks (id, mangaId, mangaTitle, chapterUrl, chapterTitle, sourceId, mangaSlug, batchId, wifiOnly, targetDir, referer, pagesJson, status, progress, totalPages, downloadedPages, retries, failureNotified, errorMessage, createdAt, updatedAt) VALUES ('t16s','m16s','T16S','https://example.com/ch1','Ch 1','hijala','s16s',NULL,1,'/tmp/t16s','', '[]','queued',0.0,12,3,0,0,NULL,10,11)")
            close()
        }
        val db = helper.runMigrationsAndValidate("mig16strict", 17, true, MangaDatabase.MIGRATION_16_17)
        db.query("SELECT readingStatus, isFavorite FROM favorites WHERE mangaId = 'm16s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals("reading", cur.getString(0))
            assertEquals(1, cur.getInt(1))
        }
        db.query("SELECT durationMs FROM reading_history WHERE mangaId = 'm16s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(42, cur.getInt(0))
        }
        db.query("SELECT wifiOnly, failureNotified FROM download_tasks WHERE id = 't16s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(1, cur.getInt(0))
            assertEquals(0, cur.getInt(1))
        }
        db.close()
    }

    @Test
    fun migrate17to18_strictValidationAgainstCommitted18() {
        helper.createDatabase("mig17strict", 17).apply {
            execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m17s',2.5,7)")
            execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m17s',2.5,3,9,8)")
            execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('m17s','s17s','T17S','https://example.com/a.jpg','hijala',2.5,'https://example.com/ch2',11,2,9,42)")
            close()
        }
        val db = helper.runMigrationsAndValidate("mig17strict", 18, true, MangaDatabase.MIGRATION_17_18)
        db.query("SELECT chapterNumberMilli, readAt FROM read_chapters WHERE mangaId = 'm17s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
            assertEquals(7L, cur.getLong(1))
        }
        db.query("SELECT chapterNumberMilli, currentPage, totalPages FROM reading_progress WHERE mangaId = 'm17s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
            assertEquals(3, cur.getInt(1))
            assertEquals(9, cur.getInt(2))
        }
        // Shape-only change under DB-F7 F-2 (row-preserving CASE): strict
        // validation against 18.json is unaffected by the SELECT expression.
        db.query("SELECT lastChapterNumberMilli, durationMs FROM reading_history WHERE mangaId = 'm17s'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
            assertEquals(42L, cur.getLong(1))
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
     * U-08 completion: run the FULL 8→18 chain step-by-step. Room's
     * `runMigrationsAndValidate` compares the resulting schema against the
     * committed 18.json, but migrations 10_11→13_14 `ADD COLUMN ... DEFAULT`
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
    fun migrate8to18_fullChainSurvivesSeedData() {
        // Stepwise migration over the committed 8..18 JSONs. `validateDropped`
        // is false for the intermediate ALTER steps because SQLite persists
        // the migration's DEFAULT clause (`dflt_value`) and the intermediate
        // assets 8..13/15 are hand-derived (fidelity limit documented in the
        // KDoc above): strict intermediate comparison would test fixture
        // fidelity, not migration correctness. The final hop validates
        // strictly against genuine 18.json — by then the 16_17/17_18
        // recreations have converged every ALTER-default and column-order
        // cohort onto the exported shape (DB-F7 round-3 F-1 unpinning; the
        // chain previously terminated strict at 16).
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
            14 to MangaDatabase.MIGRATION_14_15,
            15 to MangaDatabase.MIGRATION_15_16,
            16 to MangaDatabase.MIGRATION_16_17
        )
        for ((from, mig) in steps) {
            // MigrationTestHelper: the DB file is NAMED by the database name,
            // not versioned — `runMigrationsAndValidate("mig8", from+1, ...)`
            // migrates mig8 in place each hop. validateDropped=false for the
            // ALTER-with-DEFAULT steps (SQLite dflt_value vs Room export).
            helper.runMigrationsAndValidate("mig8", from + 1, false, mig).close()
        }
        val out = helper.runMigrationsAndValidate("mig8", 18, true, MangaDatabase.MIGRATION_17_18)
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
        // F7 conversion survived the whole sequential chain in one database.
        out.query("SELECT chapterNumberMilli FROM read_chapters WHERE mangaId = 'm3'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
        }
        out.query("SELECT lastChapterNumberMilli FROM reading_history WHERE mangaId = 'm3'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
        }
        out.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('download_batches','home_cache','plugin_index')").use { cur ->
            val tables = mutableListOf<String>()
            while (cur.moveToNext()) tables.add(cur.getString(0))
            assertEquals(listOf("download_batches", "home_cache", "plugin_index"), tables.sorted())
        }
        out.close()
    }

    @Test
    fun migration16to17_recreatesTablesWithDefaultsAndFavouritesIndices() {
        // F6 + F8 (H-5 v17 plan): hand-built, DB1 F4 pattern — it drives
        // MIGRATION_16_17 directly and asserts rows, the declared defaults
        // in dflt_value, and the F6 indices, rather than relying on
        // MigrationTestHelper strict validation against 17.json (committed
        // verbatim from CI transition run 49412124002's room-schemas
        // artifact). Hand-create the v16 favourites/reading_history/
        // download_tasks tables exactly as committed 16.json's createSql does
        // (no SQL defaults — the fresh-origin v16 shape), seed rows, run
        // MIGRATION_16_17 directly, and assert: rows preserved, the declared
        // defaults now present in dflt_value, F6 indices created, the indices
        // dropped with the recreated tables rebuilt, no scratch tables left.
        context.deleteDatabase("mig16to17")
        val factory = FrameworkSQLiteOpenHelperFactory()
        val cfg = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("mig16to17").callback(
                object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(16) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE favorites (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, addedAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, readingStatus TEXT, isFavorite INTEGER NOT NULL, PRIMARY KEY(mangaId))")
                        db.execSQL("CREATE TABLE reading_history (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL, lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, durationMs INTEGER NOT NULL, PRIMARY KEY(mangaId))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_lastReadAt ON reading_history(lastReadAt)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_mangaId ON reading_history(mangaId)")
                        db.execSQL("CREATE TABLE download_tasks (id TEXT NOT NULL, mangaId TEXT NOT NULL, mangaTitle TEXT, chapterUrl TEXT NOT NULL, chapterTitle TEXT, sourceId TEXT NOT NULL, mangaSlug TEXT NOT NULL, batchId TEXT, wifiOnly INTEGER NOT NULL, targetDir TEXT NOT NULL, referer TEXT NOT NULL, pagesJson TEXT NOT NULL, status TEXT NOT NULL, progress REAL NOT NULL, totalPages INTEGER NOT NULL, downloadedPages INTEGER NOT NULL, retries INTEGER NOT NULL, failureNotified INTEGER NOT NULL, errorMessage TEXT, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(id))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_mangaId ON download_tasks(mangaId)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_chapterUrl ON download_tasks(chapterUrl)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_batchId ON download_tasks(batchId)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_status ON download_tasks(status)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_updatedAt ON download_tasks(updatedAt)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, old: Int, new: Int) = Unit
                }
            ).build()
        val helper16 = factory.create(cfg)
        val db16 = helper16.writableDatabase
        db16.execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, readingStatus, isFavorite) VALUES ('m17a','s17a','T17A','https://example.com/a.jpg','hijala',10,2,9,'reading',1)")
        db16.execSQL("INSERT INTO favorites (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, readingStatus, isFavorite) VALUES ('m17b','s17b','T17B','https://example.com/b.jpg','hijala',9,0,0,NULL,0)")
        db16.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('m17a','s17a','T17A','https://example.com/a.jpg','hijala',2.5,'https://example.com/ch2',11,2,9,42)")
        db16.execSQL("INSERT INTO download_tasks (id, mangaId, mangaTitle, chapterUrl, chapterTitle, sourceId, mangaSlug, batchId, wifiOnly, targetDir, referer, pagesJson, status, progress, totalPages, downloadedPages, retries, failureNotified, errorMessage, createdAt, updatedAt) VALUES ('t17','m17a','T17A','https://example.com/ch1','Ch 1','hijala','s17a',NULL,1,'/tmp/t17','', '[]','queued',0.0,12,3,0,0,NULL,10,11)")
        MangaDatabase.MIGRATION_16_17.migrate(db16)
        // Rows preserved across all three recreations.
        db16.query("SELECT COUNT(*) FROM favorites").use { cur ->
            cur.moveToFirst()
            assertEquals(2, cur.getInt(0))
        }
        db16.query("SELECT readingStatus, isFavorite FROM favorites WHERE mangaId = 'm17a'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals("reading", cur.getString(0))
            assertEquals(1, cur.getInt(1))
        }
        db16.query("SELECT batchId, wifiOnly FROM download_tasks WHERE id = 't17'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(true, cur.isNull(0))
            assertEquals(1, cur.getInt(1))
        }
        db16.query("SELECT durationMs FROM reading_history WHERE mangaId = 'm17a'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(42, cur.getInt(0))
        }
        // F6 indices present; indices dropped with recreated tables rebuilt.
        for (index in listOf(
            "index_favorites_isFavorite", "index_favorites_addedAt",
            "index_reading_history_lastReadAt", "index_download_tasks_batchId"
        )) {
            db16.query("SELECT name FROM sqlite_master WHERE type='index' AND name='$index'").use { cur ->
                assertEquals(true, cur.moveToFirst())
            }
        }
        db16.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('favorites_new','reading_history_new','download_tasks_new')").use { cur ->
            assertFalse("recreation scratch tables must not survive the migration", cur.moveToFirst())
        }
        // F8: declared defaults are the physical defaults after recreation.
        fun defaultsOf(table: String): Map<String, String?> {
            val defaults = mutableMapOf<String, String?>()
            db16.query("PRAGMA table_info($table)").use { cur ->
                while (cur.moveToNext()) {
                    defaults[cur.getString(cur.getColumnIndexOrThrow("name"))] =
                        cur.getString(cur.getColumnIndexOrThrow("dflt_value"))
                }
            }
            return defaults
        }
        val favDefaults = defaultsOf("favorites")
        assertEquals("NULL", favDefaults["readingStatus"])
        assertEquals("1", favDefaults["isFavorite"])
        val historyDefaults = defaultsOf("reading_history")
        assertEquals("0", historyDefaults["durationMs"])
        assertEquals(null, historyDefaults["lastChapterUrl"])
        val taskDefaults = defaultsOf("download_tasks")
        assertEquals("''", taskDefaults["sourceId"])
        assertEquals("''", taskDefaults["mangaSlug"])
        assertEquals("NULL", taskDefaults["batchId"])
        assertEquals("1", taskDefaults["wifiOnly"])
        assertEquals("0", taskDefaults["failureNotified"])
        db16.close()
        helper16.close()
    }

    @Test
    fun migration17to18_convertsFloatPkToMilliAndCollapsesDuplicates() {
        // F7 (Room v18): hand-built, DB1 F4/16-to-17 pattern — drives
        // MIGRATION_17_18 directly and asserts converted milli values, the
        // newest-wins duplicate collapse, the reading_history conversion,
        // and PK/index presence, rather than relying on MigrationTestHelper
        // strict validation against 18.json (committed verbatim from CI
        // transition run 49431345500's room-schemas artifact).
        // Hand-create the v17 tables exactly as committed 17.json's createSql
        // does (chapterNumber REAL / lastChapterNumber REAL), seed rows,
        // run MIGRATION_17_18 directly, and assert.
        //
        // The collapse pairs use binary64 literals differing below milli
        // precision: SQLite REAL is binary64, so hand-seeding can express
        // neighbours Room could never write from a Float; the GROUP BY must
        // still collapse them onto one milli row, newest timestamp wins.
        context.deleteDatabase("mig17to18")
        val factory = FrameworkSQLiteOpenHelperFactory()
        val cfg = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("mig17to18").callback(
                object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(17) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE read_chapters (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, readAt INTEGER NOT NULL, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_mangaId ON read_chapters(mangaId)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_readAt ON read_chapters(readAt)")
                        db.execSQL("CREATE TABLE reading_progress (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, currentPage INTEGER NOT NULL, totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_progress_mangaId ON reading_progress(mangaId)")
                        db.execSQL("CREATE TABLE reading_history (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL, lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, durationMs INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_lastReadAt ON reading_history(lastReadAt)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_mangaId ON reading_history(mangaId)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, old: Int, new: Int) = Unit
                }
            ).build()
        val helper17 = factory.create(cfg)
        val db17 = helper17.writableDatabase
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 0.0, 10)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 0.5, 11)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 10.1, 12)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 10.5, 100)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 10.500000953674316, 200)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', -1.5, 13)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('m', 20240101.0, 14)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m', 10.5, 3, 20, 100)")
        // Differing totalPages (20 vs 10) on the collapse pair: the survivor
        // assertion below can then distinguish a whole newest row from a
        // per-column-MAX Franken-row (DB-F7 F-3.4).
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m', 10.500000953674316, 9, 10, 200)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m', 2.5, 1, 9, 5)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m', 7.5, 1, 9, 50)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('m', 7.500000953674316, 2, 9, 50)")
        db17.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('m','s','T','https://example.com/a.jpg','hijala',2.5,'https://example.com/ch2',11,2,9,42)")
        db17.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('m2','s2','T2','https://example.com/b.jpg','hijala',10.100000381469727,'https://example.com/ch10',12,3,9,7)")
        // DB-F7 F-2/F-3.3 cohorts. -0.0: SQLite treats -0.0 == +0.0 for the
        // source PK, so +0.0 and -0.0 cannot coexist for one manga (the +0.0
        // row for 'm' above is the separate-manga case); the positive
        // collapsing neighbour 0.0004 rounds to milli 0 as well, so the pair
        // must collapse to one milli-0 row, newest timestamp wins.
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('mzero', -0.0, 30)")
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber, readAt) VALUES ('mzero', 0.0004, 31)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('mzero', -0.0, 1, 9, 30)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('mzero', 0.0004, 2, 8, 31)")
        // Beyond-guard history (|x| = 2e13 > 9e12): row must survive with
        // milli 0 and every other column intact (CASE ... ELSE 0), unlike
        // the PK tables where the row is dropped.
        db17.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('mfar','sfar','TFar','https://example.com/far.jpg','hijala',20000000000000.0,'https://example.com/chfar',13,4,9,99)")
        MangaDatabase.MIGRATION_17_18.migrate(db17)

        // Converted milli values; the 10.5 collapse pair keeps MAX(readAt).
        db17.query("SELECT chapterNumberMilli, readAt FROM read_chapters WHERE mangaId = 'm' ORDER BY chapterNumberMilli").use { cur ->
            val rows = mutableListOf<Pair<Long, Long>>()
            while (cur.moveToNext()) rows.add(cur.getLong(0) to cur.getLong(1))
            assertEquals(
                listOf(0L to 10L, 500L to 11L, 10100L to 12L, 10500L to 200L, -1500L to 13L, 20240101000L to 14L)
                    .sortedBy { it.first },
                rows.sortedBy { it.first }
            )
            assertEquals(6, rows.size)
        }
        // -0.0 cohort: both neighbours collapse to a single milli-0 row.
        db17.query("SELECT chapterNumberMilli, readAt FROM read_chapters WHERE mangaId = 'mzero'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(0L, cur.getLong(0))
            assertEquals(31L, cur.getLong(1))
            assertEquals(false, cur.moveToNext())
        }
        db17.query("SELECT chapterNumberMilli, currentPage, totalPages, updatedAt FROM reading_progress WHERE mangaId = 'mzero'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(0L, cur.getLong(0))
            assertEquals(2, cur.getInt(1))
            assertEquals(8, cur.getInt(2))
            assertEquals(31L, cur.getLong(3))
            assertEquals(false, cur.moveToNext())
        }
        // Progress collapse keeps the whole MAX(updatedAt) row (page 9 with
        // ITS totalPages 10 — a per-column MAX would Franken-row totalPages
        // 20 from the older row); the equal-timestamp tie pair collapses to
        // exactly one row (page unspecified).
        db17.query("SELECT currentPage, totalPages, updatedAt FROM reading_progress WHERE mangaId = 'm' AND chapterNumberMilli = 10500").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(9, cur.getInt(0))
            assertEquals(10, cur.getInt(1))
            assertEquals(200L, cur.getLong(2))
            assertEquals(false, cur.moveToNext())
        }
        db17.query("SELECT COUNT(*) FROM reading_progress WHERE mangaId = 'm' AND chapterNumberMilli = 7500").use { cur ->
            cur.moveToFirst()
            assertEquals(1, cur.getInt(0))
        }
        db17.query("SELECT currentPage FROM reading_progress WHERE mangaId = 'm' AND chapterNumberMilli = 2500").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(1, cur.getInt(0))
        }
        // History conversion (chief decision 7): REAL -> Long milli, other
        // columns preserved.
        db17.query("SELECT lastChapterNumberMilli, lastChapterUrl, durationMs FROM reading_history WHERE mangaId = 'm'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
            assertEquals("https://example.com/ch2", cur.getString(1))
            assertEquals(42L, cur.getLong(2))
        }
        db17.query("SELECT lastChapterNumberMilli FROM reading_history WHERE mangaId = 'm2'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(10100L, cur.getLong(0))
        }
        // Beyond-guard history row preserved with milli 0, other columns intact.
        db17.query("SELECT lastChapterNumberMilli, title, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs FROM reading_history WHERE mangaId = 'mfar'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(0L, cur.getLong(0))
            assertEquals("TFar", cur.getString(1))
            assertEquals("https://example.com/chfar", cur.getString(2))
            assertEquals(13L, cur.getLong(3))
            assertEquals(4, cur.getInt(4))
            assertEquals(9, cur.getInt(5))
            assertEquals(99L, cur.getLong(6))
            assertEquals(false, cur.moveToNext())
        }
        // Exact v18 column lists.
        fun columnsOf(table: String): List<String> {
            val cols = mutableListOf<String>()
            db17.query("PRAGMA table_info($table)").use { cur ->
                while (cur.moveToNext()) cols.add(cur.getString(cur.getColumnIndexOrThrow("name")))
            }
            return cols
        }
        assertEquals(listOf("mangaId", "chapterNumberMilli", "readAt"), columnsOf("read_chapters"))
        assertEquals(
            listOf("mangaId", "chapterNumberMilli", "currentPage", "totalPages", "updatedAt"),
            columnsOf("reading_progress")
        )
        assertEquals(
            listOf("mangaId", "slug", "title", "coverUrl", "sourceId", "lastChapterNumberMilli", "lastChapterUrl", "lastReadAt", "readChapters", "totalChapters", "durationMs"),
            columnsOf("reading_history")
        )
        // Indices recreated; no scratch tables left.
        for (index in listOf(
            "index_read_chapters_mangaId", "index_read_chapters_readAt",
            "index_reading_progress_mangaId",
            "index_reading_history_lastReadAt", "index_reading_history_mangaId"
        )) {
            db17.query("SELECT name FROM sqlite_master WHERE type='index' AND name='$index'").use { cur ->
                assertEquals(true, cur.moveToFirst())
            }
        }
        db17.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('read_chapters_new','reading_progress_new','reading_history_new')").use { cur ->
            assertFalse("recreation scratch tables must not survive the migration", cur.moveToFirst())
        }
        db17.close()
        helper17.close()
    }

    @Test
    fun migration17to18_readAtDefaultZeroCohortSurvives() {
        // DB-F7 F-3.1/F-5: the migrated-origin v17 cohort. Devices that took
        // MIGRATION_8_9's stale-column recreation branch carry
        // read_chapters.readAt DEFAULT 0 physically through v17 (the entity
        // declares no default, converging only in this migration). A row
        // inserted omitting readAt therefore holds 0; the migration copies
        // readAt by explicit column list into the no-default v18 table and
        // must preserve it. Kept as its own hand-built DB so the main
        // fixture above stays byte-faithful to committed 17.json.
        context.deleteDatabase("mig17to18dflt")
        val factory = FrameworkSQLiteOpenHelperFactory()
        val cfg = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("mig17to18dflt").callback(
                object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(17) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE read_chapters (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, readAt INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_mangaId ON read_chapters(mangaId)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_readAt ON read_chapters(readAt)")
                        db.execSQL("CREATE TABLE reading_progress (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, currentPage INTEGER NOT NULL, totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(mangaId, chapterNumber))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_progress_mangaId ON reading_progress(mangaId)")
                        db.execSQL("CREATE TABLE reading_history (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL, lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, durationMs INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_lastReadAt ON reading_history(lastReadAt)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_mangaId ON reading_history(mangaId)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, old: Int, new: Int) = Unit
                }
            ).build()
        val helper17 = factory.create(cfg)
        val db17 = helper17.writableDatabase
        // readAt omitted on purpose: the DEFAULT 0 cohort.
        db17.execSQL("INSERT INTO read_chapters (mangaId, chapterNumber) VALUES ('mdef', 3.5)")
        db17.execSQL("INSERT INTO reading_progress (mangaId, chapterNumber, currentPage, totalPages, updatedAt) VALUES ('mdef', 3.5, 1, 9, 5)")
        db17.execSQL("INSERT INTO reading_history (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) VALUES ('mdef','sdef','TDef','https://example.com/d.jpg','hijala',2.5,'https://example.com/ch2',11,2,9,42)")
        MangaDatabase.MIGRATION_17_18.migrate(db17)
        db17.query("SELECT chapterNumberMilli, readAt FROM read_chapters WHERE mangaId = 'mdef'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(3500L, cur.getLong(0))
            assertEquals(0L, cur.getLong(1))
        }
        db17.query("SELECT chapterNumberMilli FROM reading_progress WHERE mangaId = 'mdef'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(3500L, cur.getLong(0))
        }
        db17.query("SELECT lastChapterNumberMilli FROM reading_history WHERE mangaId = 'mdef'").use { cur ->
            assertEquals(true, cur.moveToFirst())
            assertEquals(2500L, cur.getLong(0))
        }
        db17.close()
        helper17.close()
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
