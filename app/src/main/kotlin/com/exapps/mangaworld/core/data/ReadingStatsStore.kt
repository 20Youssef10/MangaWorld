package com.exapps.mangaworld.core.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.exapps.mangaworld.core.data.local.catchCorruptionToEmpty
import com.exapps.mangaworld.domain.model.DailyStat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

private val Context.readingStatsDataStore by preferencesDataStore(name = "reading_stats")

@Singleton
class ReadingStatsStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.readingStatsDataStore

    companion object {
        // Internal (not private) so the pure reset helper below can name the
        // exact key set on the JVM (ACC-08) — the DataStore itself has no
        // JVM harness, same seam as AppPreferences.removeAccountScopedSettings.
        internal val totalReadingTimeKey = longPreferencesKey("total_reading_time_ms")
        internal val dailyPagesKey = stringPreferencesKey("daily_pages")
        internal val dailyTimeKey = stringPreferencesKey("daily_time_ms")
        internal val lastReadDateKey = stringPreferencesKey("last_read_date")
        internal val currentStreakKey = intPreferencesKey("current_streak")
        internal val longestStreakKey = intPreferencesKey("longest_streak")
        internal val totalMangaReadKey = intPreferencesKey("total_manga_read")
        /** ~10 years of daily entries; boot pruning normally keeps 60 days. */
        const val MAX_DAILY_STATS_ENTRIES = 3665

        /**
         * Length pre-check for every daily-stats JSON parse, applied BEFORE
         * any JSON parsing so a crafted/legacy/corrupt blob cannot
         * transiently materialise a huge map that is only filtered
         * afterwards. The bounded variants ([parseMapBounded] /
         * [parseLongMapBounded]) are the single choke point: they return
         * null iff the blob is over-cap, distinguishing it from short
         * malformed JSON, which keeps its existing empty-map parse result.
         *
         * Arithmetic: a legitimate entry is a quoted 10-char ISO key, a
         * colon, value digits and a comma. The widest legitimate entry is a
         * Long.MAX daily-ms value: `"2026-09-10":9223372036854775807,` is
         * 12+1+19+1 = 33 chars (Int entries are ≤25 chars: 12+1+10+1, plus a
         * sign for negative values the merge clamps away). At 33 chars/entry
         * the 3665-entry ceiling needs 3665×33 = 120,945 chars (≈121k, plus
         * braces) < 128 KiB. 128 KiB (131072) is the round cap above that
         * (≈35 chars/entry), leaving ~10k chars of slack.
         * App-written blobs are compact (see [mapToJson]) and boot pruning
         * normally keeps ~60 days, so legitimate input sits far below it.
         */
        const val MAX_DAILY_STATS_JSON_CHARS = 128 * 1024
        val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
    }

    // M-11: uniform corruption policy — same operator as AppPreferences.
    private val safeData = dataStore.data.catchCorruptionToEmpty("ReadingStatsStore")

    val totalReadingTimeMs: Flow<Long> = safeData.map { it[totalReadingTimeKey] ?: 0L }

    val currentStreak: Flow<Int> = safeData.map { it[currentStreakKey] ?: 0 }

    val longestStreak: Flow<Int> = safeData.map { it[longestStreakKey] ?: 0 }

    val totalMangaRead: Flow<Int> = safeData.map { it[totalMangaReadKey] ?: 0 }

    val dailyStats: Flow<List<DailyStat>> = safeData.map { prefs ->
        val pagesJson = prefs[dailyPagesKey] ?: "[]"
        val timeJson = prefs[dailyTimeKey] ?: "[]"
        parseDailyStats(pagesJson, timeJson)
    }

    /**
     * VM-10: returns true when the write landed, false when nothing was
     * written (non-positive input, or the over-cap guard aborted). The
     * fail-safe no-overwrite guard itself is unchanged — the Boolean only
     * makes an aborted write observable to the caller.
     */
    suspend fun addReadingTime(durationMs: Long): Boolean {
        if (durationMs <= 0L) return false
        val today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        // Read previousDate AND update atomically inside dataStore.edit.
        // The daily-time blob is length-checked BEFORE any mutation: an
        // over-cap stored blob aborts the whole write (totals and streak
        // included) with every stored value untouched, while short
        // malformed JSON keeps its existing heal-to-empty behaviour inside
        // updatedTimeJson.
        var written = false
        dataStore.edit { prefs ->
            val previousDate = prefs[lastReadDateKey]
            val storedTimeJson = prefs[dailyTimeKey] ?: "{}"
            val newTimeJson = updatedTimeJson(storedTimeJson, today, durationMs)
            if (newTimeJson == null) {
                runCatching {
                    Log.w(
                        "ReadingStatsStore",
                        "addReadingTime aborted: daily time blob over cap " +
                            "(${storedTimeJson.length} chars); stored stats left untouched"
                    )
                }
            } else {
                prefs[totalReadingTimeKey] = (prefs[totalReadingTimeKey] ?: 0L) + durationMs
                prefs[lastReadDateKey] = today
                prefs[dailyTimeKey] = newTimeJson
                updateStreakInPlace(prefs, today, previousDate)
                written = true
            }
        }
        return written
    }

    /** VM-10: see [addReadingTime] — true iff the page count was written. */
    suspend fun recordPageRead(pagesRead: Int): Boolean {
        if (pagesRead <= 0) return false
        var written = false
        dataStore.edit { prefs ->
            val today = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
            val storedPagesJson = prefs[dailyPagesKey] ?: "{}"
            // Over-cap stored blob: abort without writing (see
            // updatedPagesJson) so legitimate history is never replaced by
            // a singleton map. Short malformed JSON still heals as before.
            val newPagesJson = updatedPagesJson(storedPagesJson, today, pagesRead)
            if (newPagesJson == null) {
                runCatching {
                    Log.w(
                        "ReadingStatsStore",
                        "recordPageRead aborted: daily pages blob over cap " +
                            "(${storedPagesJson.length} chars); stored stats left untouched"
                    )
                }
            } else {
                prefs[dailyPagesKey] = newPagesJson
                written = true
            }
        }
        return written
    }

    suspend fun incrementMangaRead() {
        dataStore.edit { prefs ->
            prefs[totalMangaReadKey] = (prefs[totalMangaReadKey] ?: 0) + 1
        }
    }

    private fun updateStreakInPlace(prefs: MutablePreferences, today: String, previousDate: String?) {
        val currentStreak = prefs[currentStreakKey] ?: 0
        val longestStreak = prefs[longestStreakKey] ?: 0

        if (previousDate == null || previousDate == today) {
            if (currentStreak == 0) {
                prefs[currentStreakKey] = 1
            }
        } else {
            val lastLocalDate = LocalDate.parse(previousDate, DateTimeFormatter.ISO_LOCAL_DATE)
            val todayLocalDate = LocalDate.parse(today, DateTimeFormatter.ISO_LOCAL_DATE)
            val daysDiff = java.time.temporal.ChronoUnit.DAYS.between(lastLocalDate, todayLocalDate)

            if (daysDiff == 1L) {
                val newStreak = currentStreak + 1
                prefs[currentStreakKey] = newStreak
                if (newStreak > longestStreak) {
                    prefs[longestStreakKey] = newStreak
                }
            } else if (daysDiff > 1L) {
                prefs[currentStreakKey] = 1
            }
        }
    }

    /**
     * Display-only projection of both daily blobs. An over-cap side
     * contributes an empty map for display (nothing is written back, so
     * nothing is lost and the other side still displays); short malformed
     * JSON keeps its existing empty-map behaviour.
     * Internal for unit tests — DataStore itself is untestable on JVM.
     */
    internal fun parseDailyStats(pagesJson: String, timeJson: String): List<DailyStat> {
        val pagesMap = parseMapBounded(pagesJson) ?: emptyMap<String, Int>()
        val timeMap = parseLongMapBounded(timeJson) ?: emptyMap<String, Long>()
        val allDates = (pagesMap.keys + timeMap.keys).distinct().sorted()

        return allDates.takeLast(30).map { date ->
            DailyStat(
                date = date,
                pagesRead = pagesMap[date] ?: 0,
                readingTimeMs = timeMap[date] ?: 0L
            )
        }
    }

    /**
     * Prune old daily stats to keep DataStore strings bounded. Called
     * periodically. VM-10: returns true iff the prune landed, false when
     * the over-cap guard aborted it (see [addReadingTime]).
     */
    suspend fun pruneOldStats(keepDays: Int = 60): Boolean {
        var written = false
        dataStore.edit { prefs ->
            val cutoff = java.time.LocalDate.now().minusDays(keepDays.toLong()).toString()
            val storedPagesJson = prefs[dailyPagesKey] ?: "{}"
            val storedTimeJson = prefs[dailyTimeKey] ?: "{}"
            // Either blob over-cap: abort the whole prune without writing
            // either key (see prunedStatsJson) — what we refuse to parse we
            // must not prune/rewrite. Short malformed JSON still heals to
            // empty inside that helper, exactly as before.
            val pruned = prunedStatsJson(storedPagesJson, storedTimeJson, cutoff)
            if (pruned == null) {
                runCatching {
                    Log.w(
                        "ReadingStatsStore",
                        "pruneOldStats aborted: daily stats blob over cap " +
                            "(pages=${storedPagesJson.length} chars, " +
                            "time=${storedTimeJson.length} chars); stored stats left untouched"
                    )
                }
            } else {
                prefs[dailyPagesKey] = pruned.first
                prefs[dailyTimeKey] = pruned.second
                written = true
            }
        }
        return written
    }

    /**
     * ACC-08: drop every account-scoped stat — totals, streaks and both
     * daily maps. Removing the keys restores the flow defaults (0 / empty),
     * so the outgoing account's totals can neither display under the next
     * account nor be pushed into its cloud doc (`FirebaseSyncManager` reads
     * the totals on every push). Called from the account-switch wipe and
     * the sign-out store reset in `FirebaseStartupCoordinator`, next to
     * `AppPreferences.resetAccountScopedSettings()` — pruneOldStats alone
     * left the totals behind as accepted residue.
     */
    suspend fun resetAccountStats() {
        dataStore.edit { prefs -> prefs.removeReadingStats() }
    }

    /** Full stats snapshot for local backup export. */
    suspend fun snapshot(): JSONObject {
        val prefs = safeData.first()
        return JSONObject().apply {
            put("totalReadingTimeMs", prefs[totalReadingTimeKey] ?: 0L)
            put("dailyPages", prefs[dailyPagesKey] ?: "{}")
            put("dailyTimeMs", prefs[dailyTimeKey] ?: "{}")
            put("lastReadDate", prefs[lastReadDateKey] ?: "")
            put("currentStreak", prefs[currentStreakKey] ?: 0)
            put("longestStreak", prefs[longestStreakKey] ?: 0)
            put("totalMangaRead", prefs[totalMangaReadKey] ?: 0)
        }
    }

    /** Restores a snapshot produced by [snapshot]; absent keys are left untouched. */
    suspend fun restore(snapshot: JSONObject) {
        dataStore.edit { prefs ->
            // Monotonic counters merge with max(): restoring an older backup
            // must not zero stats accumulated since the export.
            if (snapshot.has("totalReadingTimeMs")) {
                prefs[totalReadingTimeKey] = maxOf(
                    prefs[totalReadingTimeKey] ?: 0L,
                    snapshot.getLong("totalReadingTimeMs")
                )
            }
            // BK-4: daily charts merge per-date (max) like the totals — the old
            // overwrite wiped charts drawn since the export on mixed restores.
            if (snapshot.has("dailyPages")) {
                prefs[dailyPagesKey] = mergeIntMapJson(
                    prefs[dailyPagesKey] ?: "{}",
                    snapshot.getString("dailyPages")
                )
            }
            if (snapshot.has("dailyTimeMs")) {
                prefs[dailyTimeKey] = mergeLongMapJson(
                    prefs[dailyTimeKey] ?: "{}",
                    snapshot.getString("dailyTimeMs")
                )
            }
            if (snapshot.has("lastReadDate")) {
                prefs[lastReadDateKey] = mergeLastReadDate(
                    prefs[lastReadDateKey] ?: "",
                    snapshot.getString("lastReadDate")
                )
            }
            if (snapshot.has("currentStreak")) {
                prefs[currentStreakKey] = maxOf(
                    prefs[currentStreakKey] ?: 0,
                    snapshot.getInt("currentStreak")
                )
            }
            if (snapshot.has("longestStreak")) {
                prefs[longestStreakKey] = maxOf(
                    prefs[longestStreakKey] ?: 0,
                    snapshot.getInt("longestStreak")
                )
            }
            if (snapshot.has("totalMangaRead")) {
                prefs[totalMangaReadKey] = maxOf(
                    prefs[totalMangaReadKey] ?: 0,
                    snapshot.getInt("totalMangaRead")
                )
            }
        }
    }

    /**
     * BK-4 merge helpers. Per-date max() is conservative by design: same-device
     * re-imports stay exact, and cross-device merges never exceed either side
     * (summing would double-count one device's day onto the other).
     * Internal for unit tests — DataStore itself is untestable on JVM.
     */
    internal fun mergeIntMapJson(localJson: String, incomingJson: String): String {
        // Input length bound BEFORE any parse materialises either map
        // (2026-12-15, cap arithmetic at MAX_DAILY_STATS_JSON_CHARS),
        // enforced by parseMapBounded returning null iff over-cap:
        // - over-cap LOCAL (stored) blob: keep it verbatim — the merge is a
        //   no-op for this key. Over-cap is not malformed: it may be
        //   legitimate data we refuse to materialise transiently, so wiping
        //   it to an empty map (the short-garbage parseMap path) could
        //   destroy real stats. The blob stays exactly as stored; incoming
        //   entries are not merged in this restore.
        // - over-cap INCOMING blob: it contributes nothing, exactly as a
        //   malformed incoming string does today (parseMap -> empty map),
        //   so the result is the filtered/capped local map.
        val localBounded = parseMapBounded(localJson) ?: return localJson
        // M-3: only ISO-date keys survive a restore, newest entries win the
        // cap — a crafted backup must not plant a million synthetic dates
        // that every later stats read then re-parses.
        val local = localBounded.filterKeys { ISO_DATE_REGEX.matches(it) }
        val incomingBounded = parseMapBounded(incomingJson) ?: emptyMap<String, Int>()
        val incoming = incomingBounded.filterKeys { ISO_DATE_REGEX.matches(it) }
        val merged = (local.keys + incoming.keys).sorted().takeLast(MAX_DAILY_STATS_ENTRIES)
            .associateWith { date -> maxOf(local[date] ?: 0, incoming[date] ?: 0).coerceAtLeast(0) }
        return mapToJson(merged)
    }

    internal fun mergeLongMapJson(localJson: String, incomingJson: String): String {
        // Same pre-parse length bound and failure semantics as
        // mergeIntMapJson (see there): over-cap local is kept verbatim,
        // over-cap incoming contributes nothing (the malformed-incoming
        // behaviour), so neither side can wipe the other's legitimate stats.
        val localBounded = parseLongMapBounded(localJson) ?: return localJson
        val local = localBounded.filterKeys { ISO_DATE_REGEX.matches(it) }
        val incomingBounded = parseLongMapBounded(incomingJson) ?: emptyMap<String, Long>()
        val incoming = incomingBounded.filterKeys { ISO_DATE_REGEX.matches(it) }
        val merged = (local.keys + incoming.keys).sorted().takeLast(MAX_DAILY_STATS_ENTRIES)
            .associateWith { date -> maxOf(local[date] ?: 0L, incoming[date] ?: 0L).coerceAtLeast(0L) }
        return longMapToJson(merged)
    }

    internal fun mergeLastReadDate(local: String, incoming: String): String =
        listOf(local, incoming).filter { it.isNotBlank() }.maxOrNull() ?: ""

    /**
     * Length-bounded parse choke point for every daily-stats blob read.
     * Returns null iff [json] exceeds [MAX_DAILY_STATS_JSON_CHARS] — the
     * caller then applies its over-cap semantics (abort the write, keep
     * the stored string untouched, or contribute an empty map for
     * display). At or under the cap this delegates to [parseMap]
     * unchanged, so short malformed JSON keeps its exact existing
     * behaviour (empty map, never a throw). Internal for unit tests.
     */
    internal fun parseMapBounded(json: String): MutableMap<String, Int>? =
        if (json.length > MAX_DAILY_STATS_JSON_CHARS) null else parseMap(json)

    /**
     * Long twin of [parseMapBounded]. The [parseLongMap] Int fallback is
     * only reachable from here after the length check has passed, so its
     * re-parse of the same string is necessarily under-cap too.
     */
    internal fun parseLongMapBounded(json: String): MutableMap<String, Long>? =
        if (json.length > MAX_DAILY_STATS_JSON_CHARS) null else parseLongMap(json)

    /**
     * Pure daily-pages read-modify-write: the new stored JSON, or null
     * when the stored blob is over-cap. Callers must treat null as
     * "abort without writing anything" ([recordPageRead] does), so an
     * over-cap blob is never replaced by a singleton map. Short
     * malformed stored JSON parses to an empty base inside
     * [parseMapBounded], preserving the existing heal behaviour.
     * Internal for unit tests — DataStore itself is untestable on JVM.
     */
    internal fun updatedPagesJson(storedJson: String, today: String, pagesRead: Int): String? {
        val pagesMap = parseMapBounded(storedJson) ?: return null
        pagesMap[today] = (pagesMap[today] ?: 0) + pagesRead
        return mapToJson(pagesMap)
    }

    /**
     * Pure daily-time twin of [updatedPagesJson] for [addReadingTime]:
     * null iff the stored blob is over-cap (caller aborts the whole
     * write before mutating totals or streak).
     */
    internal fun updatedTimeJson(storedJson: String, today: String, durationMs: Long): String? {
        val timeMap = parseLongMapBounded(storedJson) ?: return null
        timeMap[today] = (timeMap[today] ?: 0L) + durationMs
        return longMapToJson(timeMap)
    }

    /**
     * Pure prune of both daily blobs: the pair of new stored strings, or
     * null when EITHER blob is over-cap. [pruneOldStats] treats null as
     * "abort without writing either key" — what we refuse to parse we
     * must not prune or rewrite. Short malformed JSON heals to empty
     * exactly as the unguarded prune did.
     */
    internal fun prunedStatsJson(
        pagesJson: String,
        timeJson: String,
        cutoff: String
    ): Pair<String, String>? {
        val pagesMap = parseMapBounded(pagesJson) ?: return null
        val timeMap = parseLongMapBounded(timeJson) ?: return null
        val prunedPages = pagesMap.filterKeys { it >= cutoff }
        val prunedTime = timeMap.filterKeys { it >= cutoff }
        return mapToJson(prunedPages) to longMapToJson(prunedTime)
    }

    /** Parse a JSON object into a mutable Int map (used for page counts). */
    private fun parseMap(json: String): MutableMap<String, Int> {
        return try {
            val obj = JSONObject(json)
            obj.keys().asSequence().associateWith { key -> obj.getInt(key) }.toMutableMap()
        } catch (e: Exception) {
            // runCatching: android.util.Log is a stub that throws on plain JVM
            // unit tests — logging must never break the garbage-tolerant path.
            runCatching { Log.w("ReadingStatsStore", "Failed to parse page stats JSON: ${e.message}") }
            mutableMapOf()
        }
    }

    /** Parse a JSON object into a mutable Long map (used for reading time in ms). */
    private fun parseLongMap(json: String): MutableMap<String, Long> {
        return try {
            val obj = JSONObject(json)
            obj.keys().asSequence().associateWith { key -> obj.getLong(key) }.toMutableMap()
        } catch (e: Exception) {
            try {
                parseMap(json).mapValues { it.value.toLong() }.toMutableMap()
            } catch (e2: Exception) {
                runCatching { Log.w("ReadingStatsStore", "Failed to parse reading time JSON: ${e2.message}") }
                mutableMapOf()
            }
        }
    }

    /** Serialize a String→Int map to JSON. */
    private fun mapToJson(map: Map<String, Int>): String {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }

    /** Serialize a String→Long map to JSON. */
    private fun longMapToJson(map: Map<String, Long>): String {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }
}

/**
 * ACC-08 pure key list for [ReadingStatsStore.resetAccountStats] — removes
 * totals, streaks, last-read date and both daily blobs so every flow reads
 * its zero/empty default afterwards. Top-level so the exact removed set is
 * unit-testable on a bare [MutablePreferences] (the DataStore wrapper is not).
 */
internal fun MutablePreferences.removeReadingStats() {
    remove(ReadingStatsStore.totalReadingTimeKey)
    remove(ReadingStatsStore.dailyPagesKey)
    remove(ReadingStatsStore.dailyTimeKey)
    remove(ReadingStatsStore.lastReadDateKey)
    remove(ReadingStatsStore.currentStreakKey)
    remove(ReadingStatsStore.longestStreakKey)
    remove(ReadingStatsStore.totalMangaReadKey)
}
