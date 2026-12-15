package com.exapps.mangaworld.core.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.exapps.mangaworld.core.data.local.dao.*
import com.exapps.mangaworld.core.data.local.entity.*

@Database(
    entities = [
        FavoriteEntity::class,
        ReadingHistoryEntity::class,
        ReadChapterEntity::class,
        ReadingProgressEntity::class,
        ReaderAnnotationEntity::class,
        MangaCacheEntity::class,
        DownloadTaskEntity::class,
        DownloadBatchEntity::class,
        DownloadedMangaEntity::class,
        HomeCacheEntity::class,
        PluginEntity::class,
    ],
    version = 18,         // v18: F7 chapter keys as Long milli (read_chapters/reading_progress PKs, reading_history.lastChapterNumberMilli); v17: favourites indices (F6) + dflt_value convergence (F8); v16: plugin_index (Phase 2A local activation pointers)
    exportSchema = true   // Schemas exported to app/schemas via KSP arg — enables MigrationTestHelper coverage
)
abstract class MangaDatabase : RoomDatabase() {
    abstract fun favoriteDao(): FavoriteDao
    abstract fun readingHistoryDao(): ReadingHistoryDao
    abstract fun readChapterDao(): ReadChapterDao
    abstract fun readingProgressDao(): ReadingProgressDao
    abstract fun readerAnnotationDao(): ReaderAnnotationDao
    abstract fun mangaCacheDao(): MangaCacheDao
    abstract fun downloadTaskDao(): DownloadTaskDao
    abstract fun downloadBatchDao(): DownloadBatchDao
    abstract fun downloadedMangaDao(): DownloadedMangaDao
    abstract fun homeCacheDao(): HomeCacheDao
    abstract fun pluginDao(): PluginDao

    companion object {
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Recreate reading_history to remove stale lastChapterId column
                val historyCols = getColumnNames(db, "reading_history")
                if ("lastChapterId" in historyCols) {
                    db.execSQL("CREATE TABLE IF NOT EXISTS reading_history_new (mangaId TEXT NOT NULL PRIMARY KEY, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL DEFAULT '', lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL DEFAULT 0, totalChapters INTEGER NOT NULL DEFAULT 0)")
                    db.execSQL("INSERT INTO reading_history_new (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters) SELECT mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters FROM reading_history")
                    db.execSQL("DROP TABLE reading_history")
                    db.execSQL("ALTER TABLE reading_history_new RENAME TO reading_history")
                }
                // Recreate read_chapters to remove stale chapterId column
                val chapterCols = getColumnNames(db, "read_chapters")
                if ("chapterId" in chapterCols) {
                    db.execSQL("CREATE TABLE IF NOT EXISTS read_chapters_new (mangaId TEXT NOT NULL, chapterNumber REAL NOT NULL, readAt INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId, chapterNumber))")
                    db.execSQL("INSERT INTO read_chapters_new (mangaId, chapterNumber, readAt) SELECT mangaId, chapterNumber, readAt FROM read_chapters")
                    db.execSQL("DROP TABLE read_chapters")
                    db.execSQL("ALTER TABLE read_chapters_new RENAME TO read_chapters")
                }
                addAllIndices(db)
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Verify and add any missing indices
                addAllIndices(db)
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE favorites ADD COLUMN readingStatus TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE reading_history ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE favorites ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_tasks ADD COLUMN sourceId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE download_tasks ADD COLUMN mangaSlug TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE download_tasks ADD COLUMN batchId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE download_tasks ADD COLUMN wifiOnly INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE download_tasks ADD COLUMN failureNotified INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS download_batches (
                        id TEXT NOT NULL PRIMARY KEY,
                        mangaId TEXT NOT NULL,
                        mangaTitle TEXT NOT NULL,
                        totalChapters INTEGER NOT NULL,
                        completedChapters INTEGER NOT NULL,
                        failedChapters INTEGER NOT NULL,
                        completionNotified INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_download_tasks_batchId ON download_tasks(batchId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_download_batches_mangaId ON download_batches(mangaId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_download_batches_updatedAt ON download_batches(updatedAt)")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS home_cache (
                        sourceId TEXT NOT NULL PRIMARY KEY,
                        payloadJson TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS plugin_index (
                        id TEXT NOT NULL PRIMARY KEY,
                        activeVersion INTEGER,
                        previousVersion INTEGER,
                        origin TEXT NOT NULL,
                        status TEXT NOT NULL,
                        manifestJson TEXT,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // F6 + F8 (H-5 v17 plan, tmp/review/fix-DB-schema-provenance-2026-12-14.md
                // Step A/B). F8 direction: declare-and-recreate — the entities now
                // declare @ColumnInfo(defaultValue) for every column MIGRATION_10_11
                // ..13_14 added WITH a SQL DEFAULT, and the three affected tables
                // are recreated with those defaults so fresh-origin installs (Room
                // created the v16 tables with no defaults) converge with
                // migrated-origin installs (ALTER ... DEFAULT) on one shape.
                // reading_history.lastChapterUrl/readChapters/totalChapters carry
                // DEFAULTs only on devices that took the 8_9 recreation branch;
                // they are deliberately NOT declared and converge to no-default
                // here (plan: "include or explicitly drop them ... consistently"
                // — dropped). No FKs exist on any of the three tables.
                db.execSQL("CREATE TABLE IF NOT EXISTS favorites_new (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, addedAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, readingStatus TEXT DEFAULT NULL, isFavorite INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(mangaId))")
                db.execSQL("INSERT INTO favorites_new (mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, readingStatus, isFavorite) SELECT mangaId, slug, title, coverUrl, sourceId, addedAt, readChapters, totalChapters, readingStatus, isFavorite FROM favorites")
                db.execSQL("DROP TABLE favorites")
                db.execSQL("ALTER TABLE favorites_new RENAME TO favorites")
                db.execSQL("CREATE TABLE IF NOT EXISTS reading_history_new (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumber REAL NOT NULL, lastChapterUrl TEXT NOT NULL, lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, durationMs INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId))")
                db.execSQL("INSERT INTO reading_history_new (mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) SELECT mangaId, slug, title, coverUrl, sourceId, lastChapterNumber, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs FROM reading_history")
                db.execSQL("DROP TABLE reading_history")
                db.execSQL("ALTER TABLE reading_history_new RENAME TO reading_history")
                db.execSQL("CREATE TABLE IF NOT EXISTS download_tasks_new (id TEXT NOT NULL, mangaId TEXT NOT NULL, mangaTitle TEXT, chapterUrl TEXT NOT NULL, chapterTitle TEXT, sourceId TEXT NOT NULL DEFAULT '', mangaSlug TEXT NOT NULL DEFAULT '', batchId TEXT DEFAULT NULL, wifiOnly INTEGER NOT NULL DEFAULT 1, targetDir TEXT NOT NULL, referer TEXT NOT NULL, pagesJson TEXT NOT NULL, status TEXT NOT NULL, progress REAL NOT NULL, totalPages INTEGER NOT NULL, downloadedPages INTEGER NOT NULL, retries INTEGER NOT NULL, failureNotified INTEGER NOT NULL DEFAULT 0, errorMessage TEXT, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(id))")
                db.execSQL("INSERT INTO download_tasks_new (id, mangaId, mangaTitle, chapterUrl, chapterTitle, sourceId, mangaSlug, batchId, wifiOnly, targetDir, referer, pagesJson, status, progress, totalPages, downloadedPages, retries, failureNotified, errorMessage, createdAt, updatedAt) SELECT id, mangaId, mangaTitle, chapterUrl, chapterTitle, sourceId, mangaSlug, batchId, wifiOnly, targetDir, referer, pagesJson, status, progress, totalPages, downloadedPages, retries, failureNotified, errorMessage, createdAt, updatedAt FROM download_tasks")
                db.execSQL("DROP TABLE download_tasks")
                db.execSQL("ALTER TABLE download_tasks_new RENAME TO download_tasks")
                // F6 indices (entity-declared; Room creates them on fresh installs).
                // Created here, not via addAllIndices: that helper is the pre-v14
                // guard for MIGRATION_8_9/9_10 and must not create v17 indices at
                // the v9 hop. Its remaining entries recreate the indices dropped
                // with reading_history/download_tasks above.
                db.execSQL("CREATE INDEX IF NOT EXISTS index_favorites_isFavorite ON favorites(isFavorite)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_favorites_addedAt ON favorites(addedAt)")
                addAllIndices(db)
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // F7: read_chapters / reading_progress recreated with chapterNumberMilli
                // (INTEGER) replacing chapterNumber (REAL) in the composite PK, and
                // reading_history.lastChapterNumber (REAL) recreated as
                // lastChapterNumberMilli (INTEGER). Conversion
                // CAST(ROUND(x*1000) AS INTEGER) mirrors ChapterNumberMilli.fromDouble
                // on every Room-written value (ties are unreachable from binary32-sourced
                // rows — design section 2). Near-duplicate REALs differing below milli
                // precision collapse via GROUP BY: read_chapters keeps MAX(readAt);
                // reading_progress keeps the row with MAX(updatedAt) (SQLite bare-column
                // rule: with exactly one MAX aggregate, bare columns come from the
                // attaining row). PK-table rows beyond +/-9e12 (incl. +/-Infinity) are
                // dropped by the ABS guard — misparse artefacts, not chapters, and
                // the row IS the progress. reading_history instead preserves the
                // row via CASE ... ELSE 0 (DB-F7 round-3): a beyond-guard garbage
                // chapter must not lose the unrelated history fields, and 0 matches
                // the tolerant missing-field default in history sync pull. Neither
                // PK table nor reading_history has FKs in any schema version, so
                // DROP is safe; Room runs this in a transaction.
                db.execSQL("CREATE TABLE IF NOT EXISTS read_chapters_new (mangaId TEXT NOT NULL, chapterNumberMilli INTEGER NOT NULL, readAt INTEGER NOT NULL, PRIMARY KEY(mangaId, chapterNumberMilli))")
                db.execSQL("INSERT INTO read_chapters_new (mangaId, chapterNumberMilli, readAt) SELECT mangaId, CAST(ROUND(chapterNumber*1000) AS INTEGER), MAX(readAt) FROM read_chapters WHERE ABS(chapterNumber) <= 9000000000000.0 GROUP BY mangaId, CAST(ROUND(chapterNumber*1000) AS INTEGER)")
                db.execSQL("DROP TABLE read_chapters")
                db.execSQL("ALTER TABLE read_chapters_new RENAME TO read_chapters")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_mangaId ON read_chapters(mangaId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_read_chapters_readAt ON read_chapters(readAt)")

                db.execSQL("CREATE TABLE IF NOT EXISTS reading_progress_new (mangaId TEXT NOT NULL, chapterNumberMilli INTEGER NOT NULL, currentPage INTEGER NOT NULL, totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(mangaId, chapterNumberMilli))")
                db.execSQL("INSERT INTO reading_progress_new (mangaId, chapterNumberMilli, currentPage, totalPages, updatedAt) SELECT mangaId, CAST(ROUND(chapterNumber*1000) AS INTEGER), currentPage, totalPages, MAX(updatedAt) FROM reading_progress WHERE ABS(chapterNumber) <= 9000000000000.0 GROUP BY mangaId, CAST(ROUND(chapterNumber*1000) AS INTEGER)")
                db.execSQL("DROP TABLE reading_progress")
                db.execSQL("ALTER TABLE reading_progress_new RENAME TO reading_progress")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_progress_mangaId ON reading_progress(mangaId)")

                db.execSQL("CREATE TABLE IF NOT EXISTS reading_history_new (mangaId TEXT NOT NULL, slug TEXT NOT NULL, title TEXT NOT NULL, coverUrl TEXT NOT NULL, sourceId TEXT NOT NULL, lastChapterNumberMilli INTEGER NOT NULL, lastChapterUrl TEXT NOT NULL, lastReadAt INTEGER NOT NULL, readChapters INTEGER NOT NULL, totalChapters INTEGER NOT NULL, durationMs INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(mangaId))")
                db.execSQL("INSERT INTO reading_history_new (mangaId, slug, title, coverUrl, sourceId, lastChapterNumberMilli, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs) SELECT mangaId, slug, title, coverUrl, sourceId, CASE WHEN ABS(lastChapterNumber) <= 9000000000000.0 THEN CAST(ROUND(lastChapterNumber*1000) AS INTEGER) ELSE 0 END, lastChapterUrl, lastReadAt, readChapters, totalChapters, durationMs FROM reading_history")
                db.execSQL("DROP TABLE reading_history")
                db.execSQL("ALTER TABLE reading_history_new RENAME TO reading_history")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_lastReadAt ON reading_history(lastReadAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_history_mangaId ON reading_history(mangaId)")
            }
        }

        private fun getColumnNames(db: SupportSQLiteDatabase, table: String): Set<String> {
            val cols = mutableSetOf<String>()
            val cursor = db.query("PRAGMA table_info($table)")
            while (cursor.moveToNext()) cols.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            cursor.close()
            return cols
        }

        /**
         * Defence-in-depth for pre-v14 installs: pre-13_14 databases lack
         * `download_tasks.batchId` and the whole `download_batches` table
         * (created only in MIGRATION_13_14 below), so an unconditional index
         * create crashes every v8/v9-era device on upgrade (no destructive
         * fallback by design). Create each index only when its table — and
         * for single-column defs, its column — already exists.
         */
        private fun addAllIndices(db: SupportSQLiteDatabase) {
            listOf(
                "index_reading_history_lastReadAt" to "reading_history(lastReadAt)",
                "index_reading_history_mangaId" to "reading_history(mangaId)",
                "index_read_chapters_mangaId" to "read_chapters(mangaId)",
                "index_read_chapters_readAt" to "read_chapters(readAt)",
                "index_reading_progress_mangaId" to "reading_progress(mangaId)",
                "index_download_tasks_mangaId" to "download_tasks(mangaId)",
                "index_download_tasks_chapterUrl" to "download_tasks(chapterUrl)",
                "index_download_tasks_batchId" to "download_tasks(batchId)",
                "index_download_tasks_status" to "download_tasks(status)",
                "index_download_tasks_updatedAt" to "download_tasks(updatedAt)",
                "index_download_batches_mangaId" to "download_batches(mangaId)",
                "index_download_batches_updatedAt" to "download_batches(updatedAt)",
                "index_manga_cache_sourceId" to "manga_cache(sourceId)",
                "index_manga_cache_cachedAt" to "manga_cache(cachedAt)"
            ).forEach { (name, def) ->
                val (table, col) = def.substringBefore("(") to def.substringAfter("(").removeSuffix(")").trim()
                if (getColumnNames(db, table).contains(col)) {
                    db.execSQL("CREATE INDEX IF NOT EXISTS $name ON $def")
                }
            }
        }
    }
}
