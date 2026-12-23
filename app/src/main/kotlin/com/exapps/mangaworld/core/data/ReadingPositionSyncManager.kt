package com.exapps.mangaworld.core.data

import android.util.Log
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.exapps.mangaworld.core.data.local.entity.ReadingProgressEntity
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.firebase.FirebaseSyncMerge
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SYNC-04 owner decision U4 (resolved): reading positions are a MONOTONIC
 * UNION by design. Positions only ever accumulate/restore (per-(mangaId,
 * milli) newest-wins on both push and pull); there is no per-position
 * delete producer anywhere in the app, and none is planned. Stale cloud
 * keys therefore correctly restore on a fresh device instead of being
 * deleted — the SYNC-04 residue is chunk bloat/duplication only, handled
 * by the dedupe chunk plan below plus tail-chunk cleanup (which now also
 * runs for a deletion-only change via [pendingCleanup]). If a "clear
 * progress" feature is ever built, position tombstones are a prerequisite,
 * not a follow-up.
 */
@Singleton
class ReadingPositionSyncManager @Inject constructor(
    private val progressDao: ReadingProgressDao,
    private val sessionManager: FirebaseSessionManager,
    private val prefs: AppPreferences
) {
    private val firestore = FirebaseFirestore.getInstance()

    // U-12: serialize push/pull — the old read-then-write pair raced (a pull
    // landing between the get-then-push and save dropped the newest write).
    private val mutex = Mutex()

    /** Max positions per Firestore document to stay safely under the 1 MB limit. */
    private val CHUNK_SIZE = 200

    /** Pull document cap (safety bound only — pagination walks until empty). */
    private val MAX_PULL_DOCS = 500

    private val PULL_PAGE_SIZE = 50

    // SYNC-12: a cleanup that failed (chunk-list fetch or any delete) must
    // be retried on the next push even when no row is dirty any more.
    // Guarded by [mutex]; in-memory only (a restart retries naturally
    // because the watermark was never stamped — see shouldStamp… below).
    private var pendingCleanup = false

    // SYNC-16: position-pull cache (guarded by [mutex]). Chapter-open pulls
    // at most once per POSITION_PULL_CACHE_MS per account; destructive
    // restore passes force = true and always re-reads.
    private var lastPullMs = 0L
    private var lastPullUid: String? = null

    /** FS-13: anonymous sessions never touch cloud sync (no session creation either). */
    private fun namedUid(): String? =
        sessionManager.currentUser()?.takeIf { !it.isAnonymous }?.uid

    suspend fun pushLocalPositions() = mutex.withLock {
        val uid = namedUid() ?: return@withLock
        // VM-02 (ACC-01): while an account-switch gate is pending for another
        // uid, the frozen previous account's rows must not push into the new
        // account's cloud tree (mirrors FirebaseSyncManager:114).
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) return@withLock
        val localProgress = progressDao.getAll()
        // Monotonic union (SYNC-04/U4): an EMPTY local table never deletes
        // cloud chunks — a fresh device that has not pulled yet must not
        // wipe the cloud copy.
        if (localProgress.isEmpty()) return@withLock
        // FS-5: watermark gate — skip the whole push when nothing changed
        // since the last successful one (writes stay full-rewrite so the
        // stable chunk layout + stale cleanup below remain correct).
        // First run (watermark 0) always pushes, preserving old behavior.
        // SYNC-12: a pending cleanup also re-enters, even with no dirty rows.
        val watermark = prefs.getLastPositionsPush()
        val dirty = localProgress.filter { it.updatedAt > watermark }
        if (dirty.isEmpty() && !pendingCleanup) return@withLock

        val userRef = firestore.collection("users").document(uid)
            .collection("preferences")

        // SYNC-12: stamp the SNAPSHOT max, never wall-clock now — a row
        // saved during this push (reader saves do not take this mutex)
        // must stay dirty for the next push instead of being watermarked
        // past without ever being uploaded.
        val snapshotMaxUpdatedAt = localProgress.maxOfOrNull { it.updatedAt } ?: 0L

        // Stable chunk layout (sorted): chunk indexes must not shift between
        // pushes or stale-chunk cleanup deletes live data. SYNC-04: the
        // plan dedupes (mangaId, milli) across chunks (first occurrence
        // wins), so a layout shift can never write the same key twice in
        // one push.
        val sorted = localProgress.sortedWith(compareBy({ it.mangaId }, { it.chapterNumberMilli }))
        val plannedChunks = planPositionChunks(sorted, CHUNK_SIZE)
        val chunksWritten = plannedChunks.size
        plannedChunks.forEachIndexed { chunkIndex, chunk ->
            // U-12 push guard (mirror of the pull guard): read the remote
            // chunk's per-position timestamps and only set strictly newer
            // entries. An untouched SetOptions.merge() rewrite used to let a
            // stale device regress a newer position (push order won).
            // SYNC-11: keys are milli-direct; the guard dual-looks-up the
            // legacy Float-rendered key written by old builds (any newer
            // copy, under either key, blocks the push).
            val remoteData = userRef.document("reading_positions_$chunkIndex").get().await().data
            val remoteTs: Map<String, Long?> = remoteData?.mapValues { (_, value) ->
                @Suppress("UNCHECKED_CAST")
                ((value as? Map<String, Any>)?.get("updatedAt") as? Number)?.toLong()
            } ?: emptyMap()
            val newer = chunk.filter { progress ->
                val remoteUpdatedAt = remotePositionUpdatedAt(
                    remoteTs,
                    milliKey = positionKeyMilli(progress.mangaId, progress.chapterNumberMilli),
                    legacyKey = legacyPositionKey(progress.mangaId, progress.chapterNumberMilli)
                )
                shouldPushPosition(progress.updatedAt, remoteUpdatedAt)
            }
            if (newer.isEmpty()) return@forEachIndexed
            val positionsMap = mutableMapOf<String, Any>()
            newer.forEach { progress ->
                val milliKey = positionKeyMilli(progress.mangaId, progress.chapterNumberMilli)
                positionsMap[milliKey] = mapOf(
                    "mangaId" to progress.mangaId,
                    "chapterNumber" to ChapterNumberMilli.toFloat(progress.chapterNumberMilli),
                    // SYNC-11 additive field: pull prefers this exact Long;
                    // the Float field stays for old-build/dashboard compat.
                    "chapterNumberMilli" to progress.chapterNumberMilli,
                    "currentPage" to progress.currentPage,
                    "totalPages" to progress.totalPages,
                    "updatedAt" to progress.updatedAt
                )
                // SYNC-11: retire the superseded legacy Float key in this
                // chunk (merge would otherwise orphan it forever). A legacy
                // copy in a DIFFERENT chunk is deduped pull-side by
                // updatedAt (newest wins), monotonic-safe under U4.
                val legacyKey = legacyPositionKey(progress.mangaId, progress.chapterNumberMilli)
                if (legacyKey != milliKey && remoteData?.containsKey(legacyKey) == true) {
                    positionsMap[legacyKey] = FieldValue.delete()
                }
            }
            userRef.document("reading_positions_$chunkIndex").set(positionsMap, SetOptions.merge()).await()
        }
        // Shrunk libraries leave stale high-index chunks behind — remove them
        // so pulls stay dense and orphaned positions can't resurrect.
        // U-13: cancellation-aware — a cancelled cleanup aborts the push
        // BEFORE the watermark below is stamped, so the next attempt retries
        // instead of silently skipping the stale-chunk sweep.
        // SYNC-12: the watermark is stamped ONLY on full cleanup success,
        // with the snapshot max (above); any cleanup failure re-arms
        // [pendingCleanup] so the next push retries cleanup even when no
        // row is dirty.
        var cleanupSucceeded = true
        val cleanupResult = suspendRunCatching {
            val stale = userRef.get().await().documents
                .mapNotNull { it.id.removePrefix(CHUNK_PREFIX).toIntOrNull() }
                .filter { it >= chunksWritten }
            stale.forEach { index ->
                val deleteResult = suspendRunCatching {
                    userRef.document("$CHUNK_PREFIX$index").delete().await()
                }
                if (deleteResult.isFailure) cleanupSucceeded = false
            }
        }
        if (cleanupResult.isFailure) cleanupSucceeded = false
        pendingCleanup = !cleanupSucceeded
        if (shouldStampPositionWatermark(cleanupSucceeded)) {
            prefs.setLastPositionsPush(snapshotMaxUpdatedAt)
            pendingCleanup = false
        }
    }

    /** Remote positions staged for a destructive restore (no local writes). */
    data class RemotePositions(
        val positions: List<ReadingProgressEntity>,
        val truncated: Boolean
    )

    /**
     * Fetch-only variant of the position pull (SYNC-02): walks every
     * `reading_positions_*` chunk and returns the deduped-by-newest
     * snapshot WITHOUT touching local state, so [com.exapps.mangaworld.core.firebase.FirebaseSyncManager]'s
     * REMOTE_OVERWRITE can stage it and apply it inside the same Room
     * transaction as the entity replacement — no clear-then-hope window.
     * Bypasses the SYNC-16 pull cache (a restore must see current cloud
     * state); callers must refuse on [RemotePositions.truncated].
     */
    suspend fun fetchRemotePositions(): RemotePositions = mutex.withLock {
        val uid = namedUid() ?: return@withLock RemotePositions(emptyList(), truncated = false)
        // VM-02 (ACC-01): gated fetch reports truncated so a destructive
        // restore refuses instead of staging an empty REMOTE_OVERWRITE.
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) {
            return@withLock RemotePositions(emptyList(), truncated = true)
        }
        fetchRemotePositionsLocked(uid)
    }

    /**
     * Pull every reading_positions_* doc via document-id pagination.
     *
     * SYNC-16: cached — at most one real walk per
     * [Companion.POSITION_PULL_CACHE_MS] per account unless [force].
     * Returns true when a chunk tail was truncated (safety bound hit) —
     * callers surface it (SYNC-10) instead of discarding it.
     */
    suspend fun pullRemotePositions(force: Boolean = false): Boolean = mutex.withLock {
        val uid = namedUid() ?: return@withLock false
        // VM-02 (ACC-01): gated pull refuses (mirrors FirebaseSyncManager:737).
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) return@withLock false
        val nowMs = System.currentTimeMillis()
        if (!shouldPullPositions(nowMs, lastPullMs, lastPullUid, uid, force)) {
            return@withLock false
        }
        val fetched = fetchRemotePositionsLocked(uid)
        // Newest-wins per (mangaId, milli) across chunks (a key duplicated
        // by a layout shift in an older build's write resolves here), then
        // the local guard: only strictly newer remote rows save.
        fetched.positions.forEach { remote ->
            val localProgress = progressDao.get(remote.mangaId, remote.chapterNumberMilli)
            if (localProgress == null || remote.updatedAt > localProgress.updatedAt) {
                progressDao.save(remote)
            }
        }
        if (!fetched.truncated) {
            lastPullMs = nowMs
            lastPullUid = uid
        }
        if (fetched.truncated) {
            Log.w("ReadingPositionSync", "Position pull truncated at $MAX_PULL_DOCS pages")
        }
        fetched.truncated
    }

    /** Caller holds [mutex]. Pagination + parse only; no local writes. */
    private suspend fun fetchRemotePositionsLocked(uid: String): RemotePositions {
        val userRef = firestore.collection("users").document(uid)
            .collection("preferences")

        // U-12: paginate with a start-after cursor until the collection is
        // exhausted — the old fixed 50-chunk scan (10k) silently dropped the
        // tail and never told anyone.
        val collected = mutableListOf<ReadingProgressEntity>()
        var lastDocId: String? = null
        var pages = 0
        var truncated = false
        while (true) {
            val query = if (lastDocId == null) {
                userRef.orderBy(FieldPath.documentId()).limit(PULL_PAGE_SIZE.toLong())
            } else {
                userRef.orderBy(FieldPath.documentId()).startAfter(lastDocId).limit(PULL_PAGE_SIZE.toLong())
            }
            val snap = query.get().await()
            if (snap.isEmpty) break
            snap.documents.forEach { doc ->
                if (!doc.id.startsWith(CHUNK_PREFIX)) return@forEach
                val remoteData = doc.data ?: return@forEach
                for ((_, value) in remoteData) {
                    @Suppress("UNCHECKED_CAST")
                    val positionMap = value as? Map<String, Any> ?: continue
                    val mangaId = positionMap["mangaId"] as? String ?: continue
                    // SYNC-11: prefer the additive exact milli field; fall
                    // back to the legacy Float rendering for old-build docs.
                    // Keys are ignored entirely (read-side back-compatible).
                    val chapterNumberMilli =
                        (positionMap["chapterNumberMilli"] as? Number)?.toLong()
                            ?: (positionMap["chapterNumber"] as? Number)?.toFloat()
                                ?.let { ChapterNumberMilli.fromFloat(it) } ?: continue
                    val currentPage = (positionMap["currentPage"] as? Number)?.toInt() ?: continue
                    val totalPages = (positionMap["totalPages"] as? Number)?.toInt() ?: continue
                    val updatedAt = (positionMap["updatedAt"] as? Number)?.toLong() ?: continue
                    collected += ReadingProgressEntity(
                        mangaId = mangaId,
                        chapterNumberMilli = chapterNumberMilli,
                        currentPage = currentPage,
                        totalPages = totalPages,
                        updatedAt = updatedAt
                    )
                }
            }
            pages++
            // Exhausted (partial page) is NOT truncated, even at the cap;
            // truncated only when a FULL page lands exactly on the cap.
            if (snap.size() < PULL_PAGE_SIZE) break
            if (isPullTruncated(pages, snap.size(), PULL_PAGE_SIZE, MAX_PULL_DOCS)) {
                truncated = true
                break
            }
            lastDocId = snap.documents.last().id
        }
        return RemotePositions(dedupePositionsByNewest(collected), truncated)
    }

    suspend fun syncPositions() {
        pushLocalPositions()
        pullRemotePositions()
    }

    companion object {
        /** U-12 push guard: only strictly newer locals push (ties keep cloud). Internal for unit tests. */
        internal fun shouldPushPosition(localUpdatedAt: Long, remoteUpdatedAt: Long?): Boolean =
            remoteUpdatedAt == null || localUpdatedAt > remoteUpdatedAt

        // ─── SYNC-11 position keys ───────────────────────────────────────
        // Milli-direct keys: distinct milli values can never collide the
        // way Float renderings do at large chapters (binary32 spacing
        // exceeds 0.001 above ~16384). The legacy key stays readable for
        // the dual-lookup guard and is field-deleted on push when seen.

        internal fun positionKeyMilli(mangaId: String, chapterNumberMilli: Long): String =
            "${mangaId}_$chapterNumberMilli"

        internal fun legacyPositionKey(mangaId: String, chapterNumberMilli: Long): String =
            "${mangaId}_${ChapterNumberMilli.toFloat(chapterNumberMilli)}"

        /**
         * Dual-lookup remote timestamp for a position: the newest of the
         * milli key and the legacy Float key (either scheme's newer copy
         * blocks a stale push), or null when neither exists remotely.
         */
        internal fun remotePositionUpdatedAt(
            remoteTs: Map<String, Long?>,
            milliKey: String,
            legacyKey: String
        ): Long? = listOfNotNull(remoteTs[milliKey], remoteTs[legacyKey]).maxOrNull()

        // ─── SYNC-04 chunk plan (monotonic dedupe) ───────────────────────

        /**
         * Chunk [positions] (already in stable sorted order) with each
         * (mangaId, milli) appearing in at most one chunk — first
         * occurrence wins. Local rows are PK-unique, so this is a guard
         * against duplicate-producing inputs/layout shifts, never a
         * semantic change under the monotonic-union posture (U4).
         */
        internal fun planPositionChunks(
            positions: List<ReadingProgressEntity>,
            chunkSize: Int
        ): List<List<ReadingProgressEntity>> {
            require(chunkSize > 0) { "chunkSize must be positive" }
            val seen = mutableSetOf<Pair<String, Long>>()
            val deduped = positions.filter { seen.add(it.mangaId to it.chapterNumberMilli) }
            return deduped.chunked(chunkSize)
        }

        /** Newest updatedAt wins per (mangaId, milli) across all chunks. */
        internal fun dedupePositionsByNewest(
            positions: Collection<ReadingProgressEntity>
        ): List<ReadingProgressEntity> =
            positions.groupBy { it.mangaId to it.chapterNumberMilli }.values
                .map { candidates -> candidates.maxBy { it.updatedAt } }

        // ─── SYNC-12 watermark ───────────────────────────────────────────

        /** Stamp only on full cleanup success (snapshot-max value is the caller's). */
        internal fun shouldStampPositionWatermark(cleanupSucceeded: Boolean): Boolean =
            cleanupSucceeded

        // ─── SYNC-16 pull cache + SYNC-10 truncation ─────────────────────

        /** Minimum interval between real position-pull walks, per account. */
        internal const val POSITION_PULL_CACHE_MS = 15 * 60_000L

        internal fun shouldPullPositions(
            nowMs: Long,
            lastPullMs: Long,
            lastPullUid: String?,
            uid: String,
            force: Boolean
        ): Boolean =
            force || uid != lastPullUid || nowMs - lastPullMs >= POSITION_PULL_CACHE_MS

        /**
         * Truncated iff the cap was hit on a FULL page (a partial final
         * page means the collection was exhausted, cap or not).
         */
        internal fun isPullTruncated(
            pages: Int,
            lastPageSize: Int,
            pageSize: Int,
            maxPages: Int
        ): Boolean = pages >= maxPages && lastPageSize >= pageSize

        private const val CHUNK_PREFIX = "reading_positions_"
    }
}
