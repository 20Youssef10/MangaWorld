package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.room.withTransaction
import com.exapps.mangaworld.core.data.ReadingPositionSyncManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.dao.AnnotationPushProjection
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.FavoritePushProjection
import com.exapps.mangaworld.core.data.local.dao.HistoryPushProjection
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReadMarkPushProjection
import com.exapps.mangaworld.core.data.local.dao.ReaderAnnotationDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.ReaderSettings
import com.exapps.mangaworld.domain.model.CloudRestorePreview
import com.exapps.mangaworld.domain.model.CloudRestoreStrategy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.WriteBatch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FirebaseSyncManager @Inject constructor(
    private val database: MangaDatabase,
    private val favoriteDao: FavoriteDao,
    private val historyDao: ReadingHistoryDao,
    private val readerAnnotationDao: ReaderAnnotationDao,
    private val readChapterDao: ReadChapterDao,
    private val progressDao: ReadingProgressDao,
    private val settingsRepository: SettingsRepository,
    private val sessionManager: FirebaseSessionManager,
    private val prefs: AppPreferences,
    private val readingStatsStore: ReadingStatsStore,
    private val firebaseTelemetry: FirebaseTelemetry,
    private val positionSyncManager: ReadingPositionSyncManager,
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry,
    private val indexStore: com.exapps.mangaworld.core.source.plugins.PluginIndexStore
) {
    private val firestore = FirebaseFirestore.getInstance()
    private val syncMutex = Mutex()

    /** FS-12: UI toggles share one full-library push — coalesce bursts. */
    @Volatile private var lastPushMs = 0L

    /**
     * U-27(c) cached-diff watermark: fingerprint of the last locally-read+
     * successfully pushed snapshot. When the next push's local inputs are
     * identical, the push short-circuits before the four remote collection
     * reads (Firestore billed reads) and the writes — re-pushing identical
     * bytes is idempotent, so this preserves gating semantics exactly
     * (debounce, force-bypass, `shouldPushLocal`, and tombstone handling
     * are untouched; a mid-push failure never stores a fingerprint, so the
     * next push re-runs in full). Guarded by [syncMutex]; in-memory only
     * (a restart always re-pushes in full).
     */
    private var lastLocalFingerprint: Long? = null

    /**
     * M-1 (account switch): drop the in-memory push watermarks tied to the
     * previous uid — the 60 s debounce ([lastPushMs]) and the cached-diff
     * fingerprint ([lastLocalFingerprint], uid-mixed in
     * [computeLocalPushFingerprint] so it can never collide across
     * accounts, but still the previous account's value). Neither is
     * persisted, so there is no stored key to clear (E report §5);
     * resetting here means the new account's first push is neither
     * debounced against the old account's last push nor skipped against
     * its fingerprint. Guarded by [syncMutex], the same lock that owns
     * the fingerprint.
     */
    suspend fun resetAccountScopedState() = syncMutex.withLock {
        lastPushMs = 0L
        lastLocalFingerprint = null
    }

    /**
     * FS-13: anonymous sessions never touch cloud sync. The anon identity is
     * per-install, so its cloud tree is unreachable from anywhere else —
     * pushing it only burns quota and seeds cross-account contamination.
     * (No session creation here either: sync must not mint anon sessions.)
     */
    private fun namedUid(): String? =
        sessionManager.currentUser()?.takeIf { !it.isAnonymous }?.uid

    /**
     * Push local state to cloud.
     *
     * @param force bypass the UI-burst debounce (worker, startup throttle,
     * manual sync, restore). Plain UI toggles use the debounced path.
     */
    suspend fun pushLocalSnapshot(force: Boolean = false) = syncMutex.withLock {
        if (!force && System.currentTimeMillis() - lastPushMs < PUSH_DEBOUNCE_MS) return@withLock
        val uid = namedUid() ?: return@withLock
        // ACC-01: a pending account gate for another uid freezes sync lanes
        // (worker/voluntary pushes included) until the gate passes.
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) return@withLock
        // SYNC-06: fingerprint from lightweight projections (every column the
        // fingerprint mixes, no payload columns) instead of four full-row
        // table loads; full rows are paged in below only when a push runs.
        val favoriteProjections = favoriteDao.getFavoritePushProjections()
        val historyProjections = historyDao.getHistoryPushProjections()
        val annotationProjections = readerAnnotationDao.getAnnotationPushProjections()
        val readMarkProjections = readChapterDao.getReadMarkPushProjections()
        val tombstones = prefs.getSyncTombstones()
        val settings = settingsRepository.getAppSettings().first()
        // U-10: push the *stored* set, not the RC-filtered view. A temporarily
        // server-disabled source must survive the push→pull round trip (the
        // filtered view is a read-time overlay — persisting it would disable
        // the source permanently once RC re-enables it).
        val storedEnabledSources = settingsRepository.getStoredEnabledSources()
        val reader = settingsRepository.getReaderSettings().first()

        // Hoisted so the cached-diff fingerprint (U-27(c)) covers every
        // value this push writes; the trace block reuses these.
        val totalReadingTimeMs = readingStatsStore.totalReadingTimeMs.first()
        val totalMangaRead = readingStatsStore.totalMangaRead.first()
        // U-27(c): identical local inputs since the last successful push →
        // skip the 4 remote reads + writes (idempotent no-op). Conservative
        // scope: only the debounced (non-force) path skips. Forced pushes
        // (worker/manual/restore) always run the full path, so a silently
        // failed Firestore chunk is still retried by the next forced push
        // -- debounce and force-bypass gating semantics are untouched.
        val fingerprint = computeLocalPushFingerprintFromProjections(
            uid = uid,
            favorites = favoriteProjections,
            history = historyProjections,
            annotations = annotationProjections,
            readMarks = readMarkProjections,
            tombstones = tombstones,
            settings = settings,
            reader = reader,
            storedEnabledSources = storedEnabledSources,
            totalReadingTimeMs = totalReadingTimeMs,
            totalMangaRead = totalMangaRead,
        )
        if (!force && fingerprint == lastLocalFingerprint) {
            lastPushMs = System.currentTimeMillis()
            return@withLock
        }

        firebaseTelemetry.traceDatabaseSync(
            operation = "push",
            metrics = mapOf(
                "favorites" to favoriteProjections.size.toLong(),
                "history" to historyProjections.size.toLong(),
                "annotations" to annotationProjections.size.toLong(),
                "readMarks" to readMarkProjections.size.toLong()
            )
        ) {
            val userRef = firestore.collection("users").document(uid)
            // FS-1: read remote timestamps first — a stale device must never
            // regress newer cloud rows. Ties keep the cloud row (skip).
            // SYNC-01 residual / SYNC-07: the guard reads page to completion
            // at the destructive 100k cap (same machinery as merge) instead
            // of the old 10k hot cap, so the FS-1 guard covers the tail. A
            // truncation beyond 100k still cannot delete anything — but it
            // must not be silent: it disables the guard for tail rows, so
            // surface it to telemetry instead of discarding it.
            val remoteFavs = fetchAllCollection(userRef.collection("favorites"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val remoteHist = fetchAllCollection(userRef.collection("readingHistory"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val remoteAnnos = fetchAllCollection(userRef.collection("readerAnnotations"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val remoteMarks = fetchAllCollection(userRef.collection("readMarks"), DESTRUCTIVE_FETCH_CAP_DOCS)
            if (FirebaseSyncMerge.anyTruncated(
                    listOf(remoteFavs.truncated, remoteHist.truncated, remoteAnnos.truncated, remoteMarks.truncated)
                )
            ) {
                firebaseTelemetry.crashlyticsLog("push_remote_ts_truncated")
            }
            val remoteFavTs = remoteFavs.docs
                .mapNotNull { FirebaseSyncMerge.favorite(it) }
                .associate { it.mangaId to it.addedAt }
            val remoteHistTs = remoteHist.docs
                .mapNotNull { FirebaseSyncMerge.history(it) }
                .associate { it.mangaId to it.lastReadAt }
            val remoteAnnoTs = remoteAnnos.docs
                .mapNotNull { FirebaseSyncMerge.annotation(it) }
                .associate { annotationDocId(it) to it.updatedAt }
            val remoteMarkTs = remoteMarks.docs
                .mapNotNull { parseReadMark(it) }
                .associate { (id, _, readAt) -> id to readAt }

            val writes = mutableListOf<Pair<DocumentReference, Any>>()
            // Entity collections ride as explicit maps with OVERWRITE semantics
            // (plain set, no merge): merge would preserve obfuscated junk keys
            // (a..g) from pre-v8.7.1 release POJO writes alongside the clean
            // fields. Overwrite heals those docs on the next push. Votes live
            // in subcollections, which set() never touches.
            writes += userRef to mapOf(
                "updatedAt" to System.currentTimeMillis(),
                // U-10: stored set exactly (see comment at the fold above) —
                // RC-disabled sources must survive the round trip.
                "enabledSources" to storedEnabledSources.toList(),
                "theme" to settings.theme.name,
                "useDynamicColors" to settings.useDynamicColors,
                // Theme customisation + Home shelf visibility roam with the
                // user doc (mirrored in firestore.rules validUserSyncDoc —
                // the hasOnly allowlist must land with this map or the
                // WHOLE doc write is denied). customAccentArgb is pushed
                // even when null: this doc writes via SetOptions.merge()
                // (commitChunked), so omitting the key would strand a
                // previously-roamed accent on every other device after a
                // clear — the explicit null is the clear. Same Map<String,
                // Any?> null precedent as favoriteToMap's readingStatus.
                "themePresetId" to settings.themePresetId,
                "customAccentArgb" to settings.customAccentArgb,
                "themeShape" to settings.themeShape.name,
                "themeDensity" to settings.themeDensity.name,
                "showFeaturedShelf" to settings.showFeaturedShelf,
                "showSuggestedShelf" to settings.showSuggestedShelf,
                "showTrendingShelf" to settings.showTrendingShelf,
                // biometricLockEnabled is device-local (never pushed/pulled, L-review)
                "secureReaderEnabled" to settings.secureReaderEnabled,
                "notificationDeliveryMode" to settings.notificationDeliveryMode.name,
                "autoCleanupReadDownloads" to settings.autoCleanupReadDownloads,
                "cleanupAfterHours" to settings.cleanupAfterHours,
                "imageCacheLimitMb" to settings.imageCacheLimitMb,
                "contentBlacklist" to settings.contentBlacklist.take(200).toList(),
                "spoilerCollapseDefault" to settings.spoilerCollapseDefault,
                "mutedUserIds" to settings.mutedUserIds.take(100).toList(),
                // Sync reading stats so they survive device switches.
                // (Hoisted above for the U-27(c) fingerprint.)
                "totalReadingTimeMs" to totalReadingTimeMs,
                "totalMangaRead" to totalMangaRead
            )
            writes += userRef.collection("preferences").document("reader") to mapOf(
                // U-10 finish: per-group updatedAt so the reader watermark gates it.
                "updatedAt" to System.currentTimeMillis(),
                "mode" to reader.mode.name,
                "fitMode" to reader.fitMode.name,
                "brightness" to reader.brightness.toDouble(),
                "pageSpacing" to reader.pageSpacing,
                "keepScreenOn" to reader.keepScreenOn,
                "showPageNumber" to reader.showPageNumber,
                "autoWebtoonDetection" to reader.autoWebtoonDetection,
                "incognitoMode" to reader.incognitoMode,
                "smartPrefetchEnabled" to reader.smartPrefetchEnabled,
                "hapticsEnabled" to reader.hapticsEnabled,
                "imageFilter" to reader.imageFilter.name,
                "autoOpenNextChapter" to reader.autoOpenNextChapter,
                "showLiveReadersOverlay" to reader.showLiveReadersOverlay,
                "showReactionOverlay" to reader.showReactionOverlay,
                "dualPageLandscape" to reader.dualPageLandscape,
                "webtoonAutoStitch" to reader.webtoonAutoStitch,
                "volumeButtonPageTurn" to reader.volumeButtonPageTurn,
                "doubleTapZoom" to reader.doubleTapZoom
            )
            // SYNC-06: full rows are paged (stable tie-broken order) instead
            // of materialised whole-table. Read-mark writes accumulate into
            // the shared `writes` list and flush through the existing
            // 400-doc chunking whenever it fills; the entity overwrites
            // commit page-by-page after every merged write, exactly as the
            // single-list version ordered them. Written values are
            // identical — only batch grouping and peak memory change.
            var readMarkOffset = 0
            while (true) {
                val page = readChapterDao.getAllPaged(PUSH_PAGE_SIZE, readMarkOffset)
                if (page.isEmpty()) break
                page.forEach { mark ->
                    val key = FirebaseSyncMerge.readMarkDocIdMilli(mark.mangaId, mark.chapterNumberMilli)
                    if (shouldPushLocal(mark.readAt, remoteMarkTs[key])) {
                        writes += userRef.collection("readMarks").document(key) to mapOf(
                            "mangaId" to mark.mangaId,
                            "chapterNumber" to ChapterNumberMilli.toDouble(mark.chapterNumberMilli),
                            "readAt" to mark.readAt
                        )
                    }
                }
                if (writes.size >= 400) {
                    commitChunked(writes)
                    writes.clear()
                }
                if (page.size < PUSH_PAGE_SIZE) break
                readMarkOffset += page.size
            }
            tombstones.forEach { tombstone ->
                writes += userRef.collection("syncTombstones").document(tombstoneDocumentId(tombstone)) to tombstone
            }

            // Achievements/goals are NOT part of this snapshot any more:
            // achievement progress is server-owned (dashboard events), goals
            // are device-local intentions (ReadingGoalsStore).

            commitChunked(writes)
            // Entity snapshots overwrite (see above) — merged writes would keep
            // the obfuscated legacy keys alive next to the clean fields.
            var favoriteOffset = 0
            while (true) {
                val page = favoriteDao.getAllLibraryEntriesPaged(PUSH_PAGE_SIZE, favoriteOffset)
                if (page.isEmpty()) break
                val pageOverwrites = mutableListOf<Pair<DocumentReference, Any>>()
                page.forEach { favorite ->
                    if (shouldPushLocal(favorite.addedAt, remoteFavTs[favorite.mangaId])) {
                        pageOverwrites += userRef.collection("favorites").document(favorite.mangaId) to
                            FirebaseSyncMerge.favoriteToMap(favorite)
                    }
                }
                commitOverwrite(pageOverwrites)
                if (page.size < PUSH_PAGE_SIZE) break
                favoriteOffset += page.size
            }
            var historyOffset = 0
            while (true) {
                val page = historyDao.getAllPaged(PUSH_PAGE_SIZE, historyOffset)
                if (page.isEmpty()) break
                val pageOverwrites = mutableListOf<Pair<DocumentReference, Any>>()
                page.forEach { item ->
                    if (shouldPushLocal(item.lastReadAt, remoteHistTs[item.mangaId])) {
                        pageOverwrites += userRef.collection("readingHistory").document(item.mangaId) to
                            FirebaseSyncMerge.historyToMap(item)
                    }
                }
                commitOverwrite(pageOverwrites)
                if (page.size < PUSH_PAGE_SIZE) break
                historyOffset += page.size
            }
            var annotationOffset = 0
            while (true) {
                val page = readerAnnotationDao.getAllPaged(PUSH_PAGE_SIZE, annotationOffset)
                if (page.isEmpty()) break
                val pageOverwrites = mutableListOf<Pair<DocumentReference, Any>>()
                page.forEach { annotation ->
                    val key = annotationDocId(annotation)
                    if (shouldPushLocal(annotation.updatedAt, remoteAnnoTs[key])) {
                        pageOverwrites += userRef.collection("readerAnnotations").document(key) to
                            FirebaseSyncMerge.annotationToMap(annotation)
                    }
                }
                commitOverwrite(pageOverwrites)
                if (page.size < PUSH_PAGE_SIZE) break
                annotationOffset += page.size
            }
            // Tombstoned rows must disappear from cloud too — otherwise new
            // devices resurrect them on first pull (their tombstones are local).
            commitChunkedDeletes(tombstones.map { userRef.collection(it.collection).document(it.documentId) })
            // FS-10: expired cloud tombstones are dead weight (local copies
            // pruned at TTL) — reap them so the fetch caps never drop live ones.
            pruneExpiredCloudTombstones(userRef)
        }
        lastLocalFingerprint = fingerprint
        lastPushMs = System.currentTimeMillis()
    }

    /** FS-1 guard: push only rows absent remotely or strictly newer (ties keep cloud). */
    private fun shouldPushLocal(localTs: Long, remoteTs: Long?): Boolean =
        FirebaseSyncMerge.shouldPushLocal(localTs, remoteTs)

    /**
     * Fetch documents from a Firestore collection using cursor-based pagination.
     * Caps at [maxDocs] total to prevent unbounded reads for power users.
     *
     * SYNC-01/07: `truncated` is exact — a collection of exactly [maxDocs]
     * docs probes one successor doc and reports NOT truncated (the old
     * code flagged every exactly-at-cap collection, which would have made
     * refuse-on-truncated paths unusable for precisely-at-cap libraries).
     *
     * U3 hybrid (owner-resolved): the merge and push-guard reads page to
     * completion at [DESTRUCTIVE_FETCH_CAP_DOCS] (SYNC-07/SYNC-01 residual);
     * the caller-less union pull and the restore preview keep the 10k hot
     * cap. DESTRUCTIVE paths (REMOTE_OVERWRITE staging, KEEP_LOCAL sweep)
     * pass the same cap and refuse when even that cap truncates.
     */
    private suspend fun fetchAllCollection(
        ref: CollectionReference,
        maxDocs: Int = FETCH_CAP_DOCS
    ): FetchResult {
        val result = mutableListOf<DocumentSnapshot>()
        var lastDocId: String? = null
        while (result.size < maxDocs) {
            val pageSize = minOf(1000, maxDocs - result.size)
            val query = if (lastDocId != null) {
                ref.orderBy(FieldPath.documentId())
                    .startAfter(lastDocId).limit(pageSize.toLong())
            } else {
                ref.orderBy(FieldPath.documentId()).limit(pageSize.toLong())
            }
            val snap = query.get().await()
            if (snap.isEmpty) break
            result.addAll(snap.documents)
            lastDocId = snap.documents.lastOrNull()?.id ?: break
            if (snap.size() < pageSize) break
        }
        var truncated = false
        if (result.size >= maxDocs && lastDocId != null) {
            val probe = ref.orderBy(FieldPath.documentId())
                .startAfter(lastDocId).limit(1).get().await()
            truncated = !probe.isEmpty
        }
        return FetchResult(result, truncated)
    }

    private data class FetchResult(val docs: List<DocumentSnapshot>, val truncated: Boolean)

    suspend fun pullRemoteSnapshot() = syncMutex.withLock {
        val uid = namedUid() ?: return@withLock
        // ACC-01: same pending-gate freeze as push/merge — this lane marks
        // tombstones (:389) and applies them, so it must not run against the
        // frozen previous account's Room while gated.
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) return@withLock
        firebaseTelemetry.traceDatabaseSync(operation = "pull") {
            val userRef = firestore.collection("users").document(uid)
            val profile = userRef.get().await()
            // SYNC-07-adjacent surfacing: the union pull is non-destructive,
            // so a truncated tail proceeds — but never silently (tail
            // tombstones missed here can resurrect tail rows elsewhere).
            val favFetch = fetchAllCollection(userRef.collection("favorites"))
            val histFetch = fetchAllCollection(userRef.collection("readingHistory"))
            val annoFetch = fetchAllCollection(userRef.collection("readerAnnotations"))
            val markFetch = fetchAllCollection(userRef.collection("readMarks"))
            val tombFetch = fetchAllCollection(userRef.collection("syncTombstones"))
            if (FirebaseSyncMerge.anyTruncated(
                    listOf(favFetch.truncated, histFetch.truncated, annoFetch.truncated, markFetch.truncated, tombFetch.truncated)
                )
            ) {
                firebaseTelemetry.crashlyticsLog("pull_remote_truncated")
            }
            val favorites = favFetch.docs
            val history = histFetch.docs
            val annotations = annoFetch.docs
            val readMarks = markFetch.docs
            val remoteTombstones = tombFetch.docs
                .mapNotNull { it.toObject(SyncTombstone::class.java) }
            val readerPrefs = userRef.collection("preferences").document("reader").get().await()

            remoteTombstones.forEach { prefs.markSyncTombstone(it.collection, it.documentId, it.deletedAt) }
            val tombstones = newestTombstones(prefs.getSyncTombstones())
            val parsedFavorites = favorites.mapNotNull { FirebaseSyncMerge.favorite(it) }
                .filterNot { isTombstoned("favorites", it.mangaId, it.addedAt, tombstones) }
            val parsedHistory = history.mapNotNull { FirebaseSyncMerge.history(it) }
                .filterNot { isTombstoned("readingHistory", it.mangaId, it.lastReadAt, tombstones) }
            val parsedAnnotations = annotations.mapNotNull { FirebaseSyncMerge.annotation(it) }
                .filterNot { isAnnotationTombstoned(it, tombstones) }
            // FS-7: read marks ride along (union — read is monotonic; unmarks
            // arrive as tombstones and are filtered here). SYNC-08: the
            // equivalence index is built once (O(1) lookup per mark).
            val readMarkTombstoneIndex = ReadMarkTombstoneIndex(tombstones)
            val parsedReadMarks = readMarks.mapNotNull { parseReadMark(it) }
                .filterNot { (id, _, readAt) -> readMarkTombstoneIndex.isTombstoned(id, readAt) }
            // U-11: one Room transaction for the whole multi-table apply — a
            // crash mid-apply must not leave torn state the next push uploads.
            database.withTransaction {
                applyTombstones(tombstones)
                parsedFavorites.forEach { favoriteDao.insert(it) }
                parsedHistory.forEach { historyDao.insertOrUpdate(it) }
                parsedAnnotations.forEach { readerAnnotationDao.upsert(it) }
                parsedReadMarks.forEach { (_, entity, _) -> readChapterDao.markRead(entity) }
            }

            applyUserDocSettings(profile)
            applyReaderSettings(readerPrefs)
            applyStatsAndAchievements(userRef)
        }
    }

    suspend fun previewRemoteSnapshot(): CloudRestorePreview {
        val uid = namedUid() ?: error("No user")
        val userRef = firestore.collection("users").document(uid)
        val profile = userRef.get().await()
        val remoteFavorites = fetchAllCollection(userRef.collection("favorites"))
        val remoteHistory = fetchAllCollection(userRef.collection("readingHistory"))
        val remoteAnnotations = fetchAllCollection(userRef.collection("readerAnnotations"))
        val remoteReadMarks = fetchAllCollection(userRef.collection("readMarks"))
        val parsedFavorites = remoteFavorites.docs.mapNotNull { FirebaseSyncMerge.favorite(it) }
        val parsedHistory = remoteHistory.docs.mapNotNull { FirebaseSyncMerge.history(it) }
        val parsedAnnotations = remoteAnnotations.docs.mapNotNull { FirebaseSyncMerge.annotation(it) }

        val localFavorites = favoriteDao.getAllLibraryEntries()
        val localHistory = historyDao.getAll()
        val localAnnotations = readerAnnotationDao.getAll()
        val localReadMarks = readChapterDao.getAll()
        val localTheme = settingsRepository.getAppSettings().first().theme
        val remoteTheme = profile.getString("theme")?.let { name -> AppTheme.entries.firstOrNull { it.name == name } }

        val localLatest = localHistory.maxOfOrNull { it.lastReadAt } ?: 0L
        val remoteLatest = parsedHistory.maxOfOrNull { it.lastReadAt } ?: 0L
        val localLatestAnnotation = localAnnotations.maxOfOrNull { it.updatedAt } ?: 0L
        val remoteLatestAnnotation = parsedAnnotations.maxOfOrNull { it.updatedAt } ?: 0L
        val strategy = suggestCloudRestoreStrategy(
            localFavorites = localFavorites.size,
            remoteFavorites = parsedFavorites.size,
            localLatestHistoryAt = localLatest,
            remoteLatestHistoryAt = remoteLatest,
            localLatestAnnotationAt = localLatestAnnotation,
            remoteLatestAnnotationAt = remoteLatestAnnotation
        )
        return CloudRestorePreview(
            localFavorites = localFavorites.size,
            remoteFavorites = parsedFavorites.size,
            localHistory = localHistory.size,
            remoteHistory = parsedHistory.size,
            localAnnotations = localAnnotations.size,
            remoteAnnotations = parsedAnnotations.size,
            localReadMarks = localReadMarks.size,
            remoteReadMarks = remoteReadMarks.docs.size,
            localLatestHistoryAt = localLatest,
            remoteLatestHistoryAt = remoteLatest,
            localLatestAnnotationAt = localLatestAnnotation,
            remoteLatestAnnotationAt = remoteLatestAnnotation,
            remoteTheme = remoteTheme,
            localTheme = localTheme,
            // FS-11: never silently truncate — the UI warns when capped.
            truncated = remoteFavorites.truncated || remoteHistory.truncated ||
                remoteAnnotations.truncated || remoteReadMarks.truncated,
            suggestedStrategy = strategy
        )
    }

    suspend fun applyRemoteRestore(strategy: CloudRestoreStrategy) {
        // ACC-01 (VM-02 security follow-up): a pending account-switch gate
        // for another uid freezes EVERY restore lane at entry — before any
        // tombstone marking, chunked deletes or strategy work. pushKeepLocal
        // previously ran its sweep + explicit deletes even though its forced
        // push was silently gated. Refusal mirrors REMOTE_OVERWRITE's
        // error() path; the caller maps it via suspendRunCatching.
        val restoreUid = namedUid()
        if (restoreUid != null &&
            FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), restoreUid)
        ) {
            error("applyRemoteRestore refused: account-switch gate pending for another account")
        }
        when (strategy) {
            CloudRestoreStrategy.KEEP_LOCAL -> pushKeepLocal()
            CloudRestoreStrategy.REMOTE_OVERWRITE -> pullRemoteOverwrite()
            CloudRestoreStrategy.MERGE -> mergeRemoteSnapshot()
        }
    }

    /**
     * FS-2 + SYNC-03: KEEP_LOCAL truly keeps local — cloud docs absent
     * locally are tombstoned, then a forced guarded push uploads local
     * truth; the push's own tombstone-delete tail removes the cloud-only
     * docs only AFTER the entity writes commit. (The old order committed
     * the cloud deletes BEFORE the push: a failed push left the cloud
     * copies gone while the local tombstones propagated the loss on the
     * next push.) Legacy-keyed duplicate docs carry no tombstone (the
     * canonical doc is the truth) and are deleted explicitly only after
     * a successful push.
     *
     * SYNC-01/U3: the sweep fetches paginate to completion (100k hard
     * cap) and REFUSE — before any tombstone is marked — when even that
     * truncates. All four fetches land first, so a failed/truncated
     * sweep marks nothing at all.
     */
    private suspend fun pushKeepLocal() {
        val explicitDeletes = mutableListOf<DocumentReference>()
        val sweepDone = syncMutex.withLock {
            val uid = namedUid() ?: return@withLock false
            val userRef = firestore.collection("users").document(uid)
            val now = System.currentTimeMillis()
            val localFavIds = favoriteDao.getAllLibraryEntries().map { it.mangaId }.toSet()
            val localHistIds = historyDao.getAll().map { it.mangaId }.toSet()
            val localAnnoIds = readerAnnotationDao.getAll().map { annotationDocId(it) }.toSet()
            val localMarkIds = readChapterDao.getAll()
                .map { FirebaseSyncMerge.readMarkDocIdMilli(it.mangaId, it.chapterNumberMilli) }.toSet()

            // Fetch-then-decide: no tombstone is marked unless every
            // collection arrived complete (SYNC-01 refuse-before-delete).
            val favFetch = fetchAllCollection(userRef.collection("favorites"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val histFetch = fetchAllCollection(userRef.collection("readingHistory"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val annoFetch = fetchAllCollection(userRef.collection("readerAnnotations"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val markFetch = fetchAllCollection(userRef.collection("readMarks"), DESTRUCTIVE_FETCH_CAP_DOCS)
            if (FirebaseSyncMerge.shouldRefuseDestructiveRestore(
                    listOf(favFetch.truncated, histFetch.truncated, annoFetch.truncated, markFetch.truncated)
                )
            ) {
                error("KEEP_LOCAL refused: a collection exceeds the $DESTRUCTIVE_FETCH_CAP_DOCS-doc destructive fetch cap")
            }

            suspend fun tombstone(collection: String, key: String) {
                suspendRunCatching { prefs.markSyncTombstone(collection, key, now) }
                    .onFailure { firebaseTelemetry.crashlyticsLog("keep_local_tombstone_failed $collection") }
            }

            favFetch.docs.forEach { doc ->
                val key = FirebaseSyncMerge.favorite(doc)?.mangaId ?: doc.id
                if (key !in localFavIds) {
                    tombstone("favorites", key)
                    if (doc.id != key) {
                        explicitDeletes += userRef.collection("favorites").document(doc.id)
                    }
                }
            }
            histFetch.docs.forEach { doc ->
                val key = FirebaseSyncMerge.history(doc)?.mangaId ?: doc.id
                if (key !in localHistIds) {
                    tombstone("readingHistory", key)
                    if (doc.id != key) {
                        explicitDeletes += userRef.collection("readingHistory").document(doc.id)
                    }
                }
            }
            annoFetch.docs.forEach { doc ->
                val key = FirebaseSyncMerge.annotation(doc)?.let { annotationDocId(it) } ?: doc.id
                // Legacy annotation dup: same content, old key — collect
                // for post-push deletion without tombstoning (the
                // new-keyed twin is the truth).
                if (key in localAnnoIds && doc.id != key) {
                    explicitDeletes += userRef.collection("readerAnnotations").document(doc.id)
                } else if (key !in localAnnoIds) {
                    tombstone("readerAnnotations", key)
                    if (doc.id != key) {
                        explicitDeletes += userRef.collection("readerAnnotations").document(doc.id)
                    }
                }
            }
            markFetch.docs.forEach { doc ->
                val key = parseReadMark(doc)?.first ?: doc.id
                // CODE-F7 F-2: readMarks parse to a computed milli id that
                // can differ from the listed legacy rendering for the same
                // chapter (e.g. >3dp labels). Decide on the listed doc id
                // so the divergent doc is actually deleted instead of only
                // the computed id (which may not exist in the cloud) — see
                // readMarkSweepDecision. SYNC-03: the canonical deletion
                // rides the push tombstone tail; only the divergent listed
                // id needs the explicit post-push delete.
                val decision = readMarkSweepDecision(
                    listedDocId = doc.id,
                    computedDocId = key,
                    localMarkIds = localMarkIds
                )
                decision.tombstoneKey?.let { tombstoneKey -> tombstone("readMarks", tombstoneKey) }
                decision.deletionIds
                    .filter { it != decision.tombstoneKey }
                    .forEach { explicitDeletes += userRef.collection("readMarks").document(it) }
            }
            // Positions are fully rewritten from local (+ stale chunks removed).
            suspendRunCatching { positionSyncManager.pushLocalPositions() }
            true
        }
        if (sweepDone) {
            // Forced guarded push FIRST: uploads local truth + tombstone
            // docs, and its tail deletes the tombstoned cloud docs only
            // after the writes commit. If it throws, nothing cloud-side
            // has been deleted by this strategy.
            pushLocalSnapshot(force = true)
            // Explicit legacy/divergent deletes run only on a verified push.
            commitChunkedDeletes(explicitDeletes.distinct())
        }
    }

    /**
     * FS-2 + SYNC-01/02: REMOTE_OVERWRITE truly overwrites — stage-once.
     *
     * Everything is fetched and parsed BEFORE anything local is mutated:
     * the five collections at the destructive cap (U3: paginate to
     * completion, refuse beyond 100k docs), the settings docs, and the
     * reading positions (fetch-only — pulled BEFORE the local clear, not
     * after). Any truncated fetch refuses here, before a single delete.
     * The delete-set and the inserts then come from that ONE staged
     * snapshot (the old code fetched twice, across a mutex release, so
     * the two could disagree), applied — local-only deletes, tombstone
     * application, progress replacement, staged inserts — inside ONE
     * Room transaction. A failure anywhere before/at the transaction
     * leaves local state untouched; the fresh tombstones are persisted
     * only AFTER the commit, so a rolled-back overwrite cannot propagate
     * phantom deletions on the next push. Positions are replaced
     * outright (no position tombstones — monotonic union, U4).
     */
    private suspend fun pullRemoteOverwrite() {
        syncMutex.withLock {
            val uid = namedUid() ?: return@withLock
            val userRef = firestore.collection("users").document(uid)
            val now = System.currentTimeMillis()

            // ── Stage (no local mutation above this line) ──
            val favFetch = fetchAllCollection(userRef.collection("favorites"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val histFetch = fetchAllCollection(userRef.collection("readingHistory"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val annoFetch = fetchAllCollection(userRef.collection("readerAnnotations"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val markFetch = fetchAllCollection(userRef.collection("readMarks"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val tombFetch = fetchAllCollection(userRef.collection("syncTombstones"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val stagedPositions = positionSyncManager.fetchRemotePositions()
            if (FirebaseSyncMerge.shouldRefuseDestructiveRestore(
                    listOf(
                        favFetch.truncated, histFetch.truncated, annoFetch.truncated,
                        markFetch.truncated, tombFetch.truncated, stagedPositions.truncated
                    )
                )
            ) {
                error("REMOTE_OVERWRITE refused: a collection exceeds the $DESTRUCTIVE_FETCH_CAP_DOCS-doc destructive fetch cap")
            }
            val profile = userRef.get().await()
            val readerPrefs = userRef.collection("preferences").document("reader").get().await()

            val parsedFavorites = favFetch.docs.mapNotNull { FirebaseSyncMerge.favorite(it) }
            val parsedHistory = histFetch.docs.mapNotNull { FirebaseSyncMerge.history(it) }
            val parsedAnnotations = annoFetch.docs.mapNotNull { FirebaseSyncMerge.annotation(it) }
            val parsedReadMarks = markFetch.docs.mapNotNull { parseReadMark(it) }
            val remoteTombstoneList = tombFetch.docs
                .mapNotNull { it.toObject(SyncTombstone::class.java) }

            val remoteFavIds = parsedFavorites.map { it.mangaId }.toSet()
            val remoteHistIds = parsedHistory.map { it.mangaId }.toSet()
            val remoteAnnoIds = parsedAnnotations.map { annotationDocId(it) }.toSet()
            val remoteAnnoRawIds = annoFetch.docs.map { it.id }.toSet()
            val remoteMarkIds = parsedReadMarks.map { it.first }.toSet()

            // ── Plan local-only deletions (still no mutation) ──
            val localOnlyFavorites = favoriteDao.getAllLibraryEntries()
                .filterNot { it.mangaId in remoteFavIds }
            val localOnlyHistory = historyDao.getAll()
                .filterNot { it.mangaId in remoteHistIds }
            val localOnlyAnnotations = readerAnnotationDao.getAll()
                .filterNot {
                    annotationDocId(it) in remoteAnnoIds ||
                        FirebaseSyncMerge.legacyAnnotationDocId(it) in remoteAnnoRawIds
                }
            val localOnlyReadMarks = readChapterDao.getAll()
                .filterNot { FirebaseSyncMerge.readMarkDocIdMilli(it.mangaId, it.chapterNumberMilli) in remoteMarkIds }

            val freshTombstones = mutableListOf<SyncTombstone>()
            freshTombstones += localOnlyFavorites.map { SyncTombstone("favorites", it.mangaId, deletedAt = now) }
            freshTombstones += localOnlyHistory.map { SyncTombstone("readingHistory", it.mangaId, deletedAt = now) }
            freshTombstones += localOnlyAnnotations.map {
                SyncTombstone("readerAnnotations", annotationDocId(it), deletedAt = now)
            }
            freshTombstones += localOnlyReadMarks.map {
                SyncTombstone(
                    "readMarks",
                    FirebaseSyncMerge.readMarkDocIdMilli(it.mangaId, it.chapterNumberMilli),
                    deletedAt = now
                )
            }
            val combinedTombstones = newestTombstones(
                prefs.getSyncTombstones() + remoteTombstoneList + freshTombstones
            )

            val stagedFavorites = parsedFavorites
                .filterNot { isTombstoned("favorites", it.mangaId, it.addedAt, combinedTombstones) }
            val stagedHistory = parsedHistory
                .filterNot { isTombstoned("readingHistory", it.mangaId, it.lastReadAt, combinedTombstones) }
            val stagedAnnotations = parsedAnnotations
                .filterNot { isAnnotationTombstoned(it, combinedTombstones) }
            val overwriteReadMarkIndex = ReadMarkTombstoneIndex(combinedTombstones)
            val stagedReadMarks = parsedReadMarks
                .filterNot { (id, _, readAt) -> overwriteReadMarkIndex.isTombstoned(id, readAt) }

            // ── Apply atomically ──
            database.withTransaction {
                localOnlyFavorites.forEach { favoriteDao.deleteIfOlder(it.mangaId, Long.MAX_VALUE) }
                localOnlyHistory.forEach { historyDao.delete(it.mangaId) }
                localOnlyAnnotations.forEach {
                    readerAnnotationDao.delete(it.mangaId, it.chapterUrl, it.pageIndex)
                }
                localOnlyReadMarks.forEach { readChapterDao.markUnread(it.mangaId, it.chapterNumberMilli) }
                applyTombstones(combinedTombstones)
                progressDao.clearAll()
                stagedFavorites.forEach { favoriteDao.insert(it) }
                stagedHistory.forEach { historyDao.insertOrUpdate(it) }
                stagedAnnotations.forEach { readerAnnotationDao.upsert(it) }
                stagedReadMarks.forEach { (_, entity, _) -> readChapterDao.markRead(entity) }
                if (stagedPositions.positions.isNotEmpty()) {
                    progressDao.insertAll(stagedPositions.positions)
                }
            }

            // Persist tombstones only AFTER the commit (see KDoc): a
            // rolled-back transaction must not leave deletion tombstones
            // behind for rows that were never deleted.
            (remoteTombstoneList + freshTombstones).forEach { tombstone ->
                suspendRunCatching {
                    prefs.markSyncTombstone(tombstone.collection, tombstone.documentId, tombstone.deletedAt)
                }.onFailure {
                    firebaseTelemetry.crashlyticsLog("overwrite_tombstone_persist_failed ${tombstone.collection}")
                }
            }

            applyUserDocSettings(profile)
            applyReaderSettings(readerPrefs)
            applyStatsAndAchievements(userRef)
        }
    }

    /**
     * Merge remote state into local (safe both directions — last-write-wins + tombstones).
     *
     * SYNC-07: the five fetches page to completion at the destructive 100k
     * cap (see [fetchAllCollection]) instead of refusing above the old 10k
     * hot cap; only a truncation beyond 100k THROWS, before anything is
     * applied — a partial merge must not look successful. The startup
     * coordinator stamps its once-per-uid `initial_merge_done` flag (and
     * pushes) only on a normal return, so throwing here means a truncated
     * first merge is retried on the next launch instead of suppressing
     * every later merge for that uid forever.
     */
    suspend fun mergeRemoteSnapshot() = syncMutex.withLock {
        val uid = namedUid() ?: return@withLock
        // ACC-01: same pending-gate freeze as pushLocalSnapshot — merging
        // the new uid's cloud into the frozen previous Room would entangle
        // both libraries before the snapshot/wipe gate runs.
        if (FirebaseSyncMerge.gateBlocks(prefs.pendingGateUid.first(), uid)) return@withLock
        firebaseTelemetry.traceDatabaseSync(operation = "merge") {
            val userRef = firestore.collection("users").document(uid)
            val favFetch = fetchAllCollection(userRef.collection("favorites"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val histFetch = fetchAllCollection(userRef.collection("readingHistory"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val annoFetch = fetchAllCollection(userRef.collection("readerAnnotations"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val markFetch = fetchAllCollection(userRef.collection("readMarks"), DESTRUCTIVE_FETCH_CAP_DOCS)
            val tombFetch = fetchAllCollection(userRef.collection("syncTombstones"), DESTRUCTIVE_FETCH_CAP_DOCS)
            if (FirebaseSyncMerge.anyTruncated(
                    listOf(favFetch.truncated, histFetch.truncated, annoFetch.truncated, markFetch.truncated, tombFetch.truncated)
                )
            ) {
                error("mergeRemoteSnapshot refused: a collection fetch was truncated at the $DESTRUCTIVE_FETCH_CAP_DOCS-doc cap")
            }
            val remoteFavorites = favFetch.docs
                .mapNotNull { FirebaseSyncMerge.favorite(it) }
            val remoteHistory = histFetch.docs
                .mapNotNull { FirebaseSyncMerge.history(it) }
            val remoteAnnotations = annoFetch.docs
                .mapNotNull { FirebaseSyncMerge.annotation(it) }
            val remoteReadMarks = markFetch.docs
                .mapNotNull { parseReadMark(it) }
            val remoteTombstones = tombFetch.docs
                .mapNotNull { it.toObject(SyncTombstone::class.java) }
            remoteTombstones.forEach { prefs.markSyncTombstone(it.collection, it.documentId, it.deletedAt) }
            val tombstones = newestTombstones(prefs.getSyncTombstones())
            val mergedFavorites = FirebaseSyncMerge.favorites(favoriteDao.getAllLibraryEntries(), remoteFavorites)
                .filterNot { isTombstoned("favorites", it.mangaId, it.addedAt, tombstones) }
            val mergedHistory = FirebaseSyncMerge.history(historyDao.getAll(), remoteHistory)
                .filterNot { isTombstoned("readingHistory", it.mangaId, it.lastReadAt, tombstones) }
            val mergedAnnotations = FirebaseSyncMerge.annotations(readerAnnotationDao.getAll(), remoteAnnotations)
                .filterNot { isAnnotationTombstoned(it, tombstones) }
            // FS-7: union read marks (read is monotonic; unmarks arrive as
            // tombstones and are filtered here).
            val localMarkIds = readChapterDao.getAll()
                .associate { FirebaseSyncMerge.readMarkDocIdMilli(it.mangaId, it.chapterNumberMilli) to it.readAt }
            val mergeReadMarkIndex = ReadMarkTombstoneIndex(tombstones)
            val mergedReadMarks = remoteReadMarks
                .filterNot { (id, _, readAt) -> mergeReadMarkIndex.isTombstoned(id, readAt) }
            // U-11: single transaction (reads above feed the computation; the
            // writes below are atomic).
            database.withTransaction {
                applyTombstones(tombstones)
                mergedFavorites.forEach { favoriteDao.insert(it) }
                mergedHistory.forEach { historyDao.insertOrUpdate(it) }
                mergedAnnotations.forEach { readerAnnotationDao.upsert(it) }
                mergedReadMarks.forEach { (id, entity, readAt) ->
                    val localTs = localMarkIds[id]
                    if (localTs == null || readAt > localTs) {
                        // Same mark, newer cloud timestamp — refresh readAt.
                        readChapterDao.markRead(entity)
                    }
                }
            }

            // FS-6: merge applies the full settings/stats/achievements picture,
            // not just the theme (shared appliers with the pull path).
            val profile = userRef.get().await()
            applyUserDocSettings(profile)
            val readerPrefs = userRef.collection("preferences").document("reader").get().await()
            applyReaderSettings(readerPrefs)
            applyStatsAndAchievements(userRef)
        }
    }

    /**
     * FS-6: user-doc settings applier shared by pull + merge + overwrite
     * restore (previously the merge path applied only the theme). Remote
     * values are last-writer-wins under the updatedAt guard below.
     */
    private suspend fun applyUserDocSettings(profile: DocumentSnapshot) {
        // U-10 timestamp guard: a stale device push must not revert newer
        // local settings on every other device. Compare the cloud doc's
        // updatedAt with the local watermark; skip strictly-older docs.
        // (Predicate lives in FirebaseSyncMerge so it is unit-testable —
        // DocumentSnapshot cannot be faked on the JVM; see SettingsGuardTest.)
        val remoteUpdatedAt = profile.getLong("updatedAt") ?: 0L
        if (!FirebaseSyncMerge.shouldApplySettings(remoteUpdatedAt, prefs.getSettingsAppliedAt())) return
        profile.getString("theme")?.let { name ->
            AppTheme.entries.firstOrNull { it.name == name }?.let { theme ->
                settingsRepository.updateTheme(theme)
            }
        }
        (profile.get("enabledSources") as? List<*>)?.mapNotNull { it?.toString() }
            ?.filter { it.isNotBlank() }?.toSet()?.let { sourceIds ->
            // SYNC-05: store the FULL cloud set — do not intersect with the
            // locally-known ids. An id enabled on device A that this device
            // has never fetched has no registry entry / plugin_index record
            // here yet; intersecting it away and then pushing the reduced
            // set permanently disables the source on A too. Unknown ids are
            // inert in the stored set (every list screen gates on SERVING +
            // enabled, and no runner exists for an unknown id), so filtering
            // stays render-time only. Blank ids are dropped above as
            // corrupt-doc hygiene. Seam: FirebaseSyncMerge.enabledSourcesToStore.
            val known = com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
                .knownOnlineIds(registry, indexStore)
            settingsRepository.setEnabledSources(FirebaseSyncMerge.enabledSourcesToStore(sourceIds, known))
        }
        profile.getBoolean("useDynamicColors")?.let { settingsRepository.setDynamicColors(it) }
        // Theme customisation + Home shelf visibility roam with the user
        // doc: remote values overwrite local ones (last-writer-wins under
        // the updatedAt guard above, same as the theme mode). Absent keys
        // (a pre-roaming cloud doc) preserve the local value — the `?.let`
        // idiom every neighbour uses, so a first pull from an old doc
        // never clobbers local customisation with defaults; present-but-
        // blank/invalid values resolve to their defaults instead.
        // customAccentArgb is presence-tested with contains(): getLong()
        // conflates "absent" with an explicit null, and a pushed null is
        // a real "accent cleared" that must reach this device.
        profile.getString("themePresetId")?.let { presetId ->
            settingsRepository.setThemePreset(
                presetId.take(64).takeIf { it.isNotBlank() } ?: "dark_core"
            )
        }
        if (profile.contains("customAccentArgb")) {
            settingsRepository.setCustomAccent(profile.getLong("customAccentArgb"))
        }
        profile.getString("themeShape")?.let { name ->
            settingsRepository.setThemeShape(
                com.exapps.mangaworld.domain.model.ThemeShapePreference.entries
                    .firstOrNull { it.name == name }
                    ?: com.exapps.mangaworld.domain.model.ThemeShapePreference.DEFAULT
            )
        }
        profile.getString("themeDensity")?.let { name ->
            settingsRepository.setThemeDensity(
                com.exapps.mangaworld.domain.model.ThemeDensityPreference.entries
                    .firstOrNull { it.name == name }
                    ?: com.exapps.mangaworld.domain.model.ThemeDensityPreference.STANDARD
            )
        }
        profile.getBoolean("showFeaturedShelf")?.let { settingsRepository.setShowFeaturedShelf(it) }
        profile.getBoolean("showSuggestedShelf")?.let { settingsRepository.setShowSuggestedShelf(it) }
        profile.getBoolean("showTrendingShelf")?.let { settingsRepository.setShowTrendingShelf(it) }
        // Security-sensitive: biometric lock is DEVICE-LOCAL and never pulled
        // from cloud — a hijacked session must not be able to disable it (L-review).
        // profile.getBoolean("biometricLockEnabled") intentionally not applied.
        profile.getBoolean("secureReaderEnabled")?.let { settingsRepository.setSecureReader(it) }
        profile.getString("notificationDeliveryMode")?.let { name ->
            com.exapps.mangaworld.domain.model.NotificationDeliveryMode.entries.firstOrNull { it.name == name }?.let { mode ->
                settingsRepository.setNotificationDeliveryMode(mode)
            }
        }
        profile.getBoolean("autoCleanupReadDownloads")?.let { settingsRepository.setAutoCleanupReadDownloads(it) }
        profile.getLong("cleanupAfterHours")?.toInt()?.let { settingsRepository.setCleanupAfterHours(it) }
        profile.getLong("imageCacheLimitMb")?.toInt()?.let { settingsRepository.setImageCacheLimitMb(it) }
        (profile.get("contentBlacklist") as? List<*>)?.mapNotNull { it?.toString() }?.take(200)?.toSet()?.let { blacklist ->
            settingsRepository.setContentBlacklist(blacklist)
        }
        profile.getBoolean("spoilerCollapseDefault")?.let { settingsRepository.setSpoilerCollapseDefault(it) }
        (profile.get("mutedUserIds") as? List<*>)?.mapNotNull { it?.toString() }?.take(100)?.toSet()?.let { muted ->
            settingsRepository.setMutedUserIds(muted)
        }
        prefs.setSettingsAppliedAt(remoteUpdatedAt)
    }

    /**
     * FS-6: reader-settings applier shared by pull + merge — including the 6
     * fields the old pull silently dropped (pageSpacing, showPageNumber,
     * dualPageLandscape, webtoonAutoStitch, volumeButtonPageTurn,
     * doubleTapZoom).
     */
    private suspend fun applyReaderSettings(readerPrefs: DocumentSnapshot) {
        // U-10 finish: reader doc has its own updatedAt + watermark (a stale
        // reader doc must not be masked by a fresh user doc, and vice versa).
        val remoteReaderUpdatedAt = readerPrefs.getLong("updatedAt") ?: 0L
        if (!FirebaseSyncMerge.shouldApplySettings(remoteReaderUpdatedAt, prefs.getSettingsReaderAppliedAt())) return
        readerPrefs.getString("mode")?.let { name ->
            com.exapps.mangaworld.domain.model.ReaderMode.entries.firstOrNull { it.name == name }?.let { mode ->
                settingsRepository.updateReaderMode(mode)
            }
        }
        readerPrefs.getString("fitMode")?.let { name ->
            com.exapps.mangaworld.domain.model.ReaderFitMode.entries.firstOrNull { it.name == name }?.let { fitMode ->
                settingsRepository.updateReaderFitMode(fitMode)
            }
        }
        readerPrefs.getDouble("brightness")?.toFloat()?.let { settingsRepository.updateBrightness(it) }
        readerPrefs.getLong("pageSpacing")?.toInt()?.let { settingsRepository.updatePageSpacing(it) }
        readerPrefs.getBoolean("keepScreenOn")?.let { settingsRepository.updateKeepScreenOn(it) }
        readerPrefs.getBoolean("showPageNumber")?.let { settingsRepository.updateShowPageNumber(it) }
        readerPrefs.getBoolean("autoWebtoonDetection")?.let { settingsRepository.updateAutoWebtoon(it) }
        readerPrefs.getBoolean("incognitoMode")?.let { settingsRepository.updateIncognitoMode(it) }
        readerPrefs.getBoolean("smartPrefetchEnabled")?.let { settingsRepository.updateSmartPrefetch(it) }
        readerPrefs.getBoolean("hapticsEnabled")?.let { settingsRepository.updateReaderHaptics(it) }
        readerPrefs.getBoolean("autoOpenNextChapter")?.let { settingsRepository.updateAutoOpenNextChapter(it) }
        readerPrefs.getBoolean("showLiveReadersOverlay")?.let { settingsRepository.updateShowLiveReadersOverlay(it) }
        readerPrefs.getBoolean("showReactionOverlay")?.let { settingsRepository.updateShowReactionOverlay(it) }
        readerPrefs.getBoolean("dualPageLandscape")?.let { settingsRepository.updateDualPageLandscape(it) }
        readerPrefs.getBoolean("webtoonAutoStitch")?.let { settingsRepository.updateWebtoonAutoStitch(it) }
        readerPrefs.getBoolean("volumeButtonPageTurn")?.let { settingsRepository.updateVolumeButtonPageTurn(it) }
        readerPrefs.getBoolean("doubleTapZoom")?.let { settingsRepository.updateDoubleTapZoom(it) }
        readerPrefs.getString("imageFilter")?.let { name ->
            com.exapps.mangaworld.domain.model.ReaderImageFilter.entries.firstOrNull { it.name == name }?.let { filter ->
                settingsRepository.updateImageFilter(filter)
            }
        }
        prefs.setSettingsReaderAppliedAt(remoteReaderUpdatedAt)
    }

    /**
     * FS-6/FS-8: stats applier shared by pull + merge. Reading totals
     * restore with max-merge (monotonic), so pulling after offline progress
     * can never destroy it. (Achievement progress used to ride here; it is
     * server-owned now and streamed read-only via AchievementRepository.)
     */
    private suspend fun applyStatsAndAchievements(userRef: com.google.firebase.firestore.DocumentReference) {
        // FS-8: totals were pushed but never pulled — new devices started at zero.
        val profile = userRef.get().await()
        val statsJson = JSONObject()
        profile.getLong("totalReadingTimeMs")?.let { statsJson.put("totalReadingTimeMs", it) }
        // Pushed as Int (stored Long) — tolerate both.
        (profile.getLong("totalMangaRead") ?: (profile.getDouble("totalMangaRead"))?.toInt()?.toLong())
            ?.let { statsJson.put("totalMangaRead", it.toInt()) }
        if (statsJson.length() > 0) {
            suspendRunCatching { readingStatsStore.restore(statsJson) }
        }
    }

    private fun annotationDocId(entity: ReaderAnnotationEntity): String =
        FirebaseSyncMerge.annotationDocId(entity)

    /** Tolerantly parse a readMarks doc: (docId, entity, readAt) or null. */
    private fun parseReadMark(doc: DocumentSnapshot): Triple<String, ReadChapterEntity, Long>? = runCatching {
        val mangaId = doc.getString("mangaId")?.takeIf { it.isNotBlank() } ?: return null
        val rawChapter = doc.getDouble("chapterNumber") ?: return null
        val chapterMilli = ChapterNumberMilli.fromDouble(rawChapter) ?: return null
        val readAt = doc.getLong("readAt") ?: 0L
        Triple(
            FirebaseSyncMerge.readMarkDocIdMilli(mangaId, chapterMilli),
            ReadChapterEntity(mangaId, chapterMilli, readAt),
            readAt
        )
    }.getOrNull()

    private suspend fun commitChunked(writes: List<Pair<DocumentReference, Any>>) {
        val chunks = writes.chunked(400)
        var failedChunks = 0
        for ((index, chunk) in chunks.withIndex()) {
            // U-13: suspendRunCatching rethrows CancellationException, so a
            // cancelled push ABORTS the remaining chunks instead of counting
            // them as failures and pushing on (zombie writes after the caller
            // went away). The fail-loud contract below is unchanged for real
            // errors: a partial push still reports failure so the worker retries.
            suspendRunCatching {
                val batch: WriteBatch = firestore.batch()
                chunk.forEach { (ref, value) -> batch.set(ref, value, SetOptions.merge()) }
                batch.commit().await()
            }.onFailure { e ->
                android.util.Log.e("FirebaseSync", "Chunk ${index + 1}/${chunks.size} failed: ${e.message}")
                failedChunks++
            }
        }
        if (failedChunks > 0) {
            // Partial push must NOT report success: the worker maps this to retry,
            // and silent success would park lost chunks behind the hourly throttle.
            error("FirebaseSync: $failedChunks/${chunks.size} sync chunks failed")
        }
    }

    /**
     * Plain-set variant for full entity snapshots (favorites/history/
     * annotations). Unlike [commitChunked] this does NOT merge, so legacy
     * obfuscated keys from pre-v8.7.1 release POJO writes are dropped instead
     * of preserved next to the clean fields. Same fail-loud contract.
     */
    private suspend fun commitOverwrite(writes: List<Pair<DocumentReference, Any>>) {
        if (writes.isEmpty()) return
        val chunks = writes.chunked(400)
        var failedChunks = 0
        for ((index, chunk) in chunks.withIndex()) {
            suspendRunCatching {
                val batch: WriteBatch = firestore.batch()
                chunk.forEach { (ref, value) -> batch.set(ref, value) }
                batch.commit().await()
            }.onFailure { e ->
                android.util.Log.e("FirebaseSync", "Overwrite chunk ${index + 1}/${chunks.size} failed: ${e.message}")
                failedChunks++
            }
        }
        if (failedChunks > 0) {
            error("FirebaseSync: $failedChunks/${chunks.size} sync overwrite chunks failed")
        }
    }

    /**
     * FS-10: reap expired cloud tombstone docs (best-effort — never fails the
     * push). Local copies prune at TTL; without this the 10k fetch cap would
     * eventually drop live tombstones in favor of dead ones.
     */
    private suspend fun pruneExpiredCloudTombstones(userRef: DocumentReference) {
        suspendRunCatching {
            val cutoff = System.currentTimeMillis() - AppPreferences.TOMBSTONE_TTL_MS
            userRef.collection("syncTombstones")
                .whereLessThan("deletedAt", cutoff).limit(100).get().await()
                .documents.forEach { suspendRunCatching { it.reference.delete().await() } }
        }
    }

    /** Fail-loud batched deletes (tombstone application, restore sweeps). */    private suspend fun commitChunkedDeletes(refs: List<DocumentReference>) {
        if (refs.isEmpty()) return
        val chunks = refs.chunked(400)
        var failedChunks = 0
        for ((index, chunk) in chunks.withIndex()) {
            suspendRunCatching {
                val batch: WriteBatch = firestore.batch()
                chunk.forEach { batch.delete(it) }
                batch.commit().await()
            }.onFailure { e ->
                android.util.Log.e("FirebaseSync", "Delete chunk ${index + 1}/${chunks.size} failed: ${e.message}")
                failedChunks++
            }
        }
        if (failedChunks > 0) {
            error("FirebaseSync: $failedChunks/${chunks.size} delete chunks failed")
        }
    }

    private suspend fun applyTombstones(tombstones: Map<String, SyncTombstone>) {
        // SYNC-08: build the annotation + read-mark indexes ONCE (only when
        // such tombstones exist) instead of getAll() + linear find per
        // tombstone — O(tombstones × table) with a full materialisation
        // each time. Favourites/history were already single-statement.
        val annotationIndex: Map<String, ReaderAnnotationEntity> =
            if (tombstones.values.any { it.collection == "readerAnnotations" }) {
                FirebaseSyncMerge.annotationIndexByDocId(readerAnnotationDao.getAll())
            } else {
                emptyMap()
            }
        val readMarkIndex: Map<Pair<String, Long>, ReadChapterEntity> =
            if (tombstones.values.any { it.collection == "readMarks" }) {
                FirebaseSyncMerge.readMarkIndex(readChapterDao.getAll())
            } else {
                emptyMap()
            }
        tombstones.values.forEach { tombstone ->
            when (tombstone.collection) {
                "favorites" -> favoriteDao.deleteIfOlder(tombstone.documentId, tombstone.deletedAt)
                "readingHistory" -> historyDao.deleteIfOlder(tombstone.documentId, tombstone.deletedAt)
                "readerAnnotations" -> {
                    // annotationDocId = "mangaId_chapterUrlHash_pageIndex" —
                    // the chapterUrl hash cannot be reversed, so resolve the
                    // row through the prebuilt dual-scheme index and delete
                    // atomically by PK.
                    val entity = annotationIndex[tombstone.documentId]
                    if (entity != null && entity.updatedAt <= tombstone.deletedAt) {
                        readerAnnotationDao.deleteIfOlder(
                            entity.mangaId, entity.chapterUrl, entity.pageIndex, tombstone.deletedAt
                        )
                    }
                }
                // FS-7: read-mark tombstones (unmark propagates like any delete).
                "readMarks" -> {
                    val (mangaId, chapter) = FirebaseSyncMerge.parseReadMarkDocId(tombstone.documentId)
                        ?: return@forEach
                    val milli = ChapterNumberMilli.fromFloat(chapter) ?: return@forEach
                    val mark = readMarkIndex[mangaId to milli]
                    if (mark != null && mark.readAt <= tombstone.deletedAt) {
                        readChapterDao.markUnread(mangaId, milli)
                    }
                }
            }
        }
    }

    private fun newestTombstones(tombstones: List<SyncTombstone>): Map<String, SyncTombstone> =
        FirebaseSyncMerge.newestTombstones(tombstones)

    private fun isTombstoned(
        collection: String,
        documentId: String,
        updatedAt: Long,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = FirebaseSyncMerge.isTombstoned(collection, documentId, updatedAt, tombstones)

    /**
     * FS-9: annotations match tombstones on BOTH id schemes — the old pull
     * filter only checked the new scheme, resurrecting legacy deletions.
     */
    private fun isAnnotationTombstoned(
        entity: ReaderAnnotationEntity,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = FirebaseSyncMerge.isAnnotationTombstoned(entity, tombstones)

    // SYNC-13: reversible percent-encoding lives in FirebaseSyncMerge
    // ("%"/ -> "%25" first, then "/" -> "%2F") — the old "/" -> "_" replace
    // collided "a/b" with "a_b" and lost cloud deletions.
    private fun tombstoneDocumentId(tombstone: SyncTombstone): String =
        FirebaseSyncMerge.tombstoneDocumentId(tombstone.collection, tombstone.documentId)

    private companion object {
        /** FS-12: UI-toggle pushes closer than this are coalesced (force bypasses). */
        const val PUSH_DEBOUNCE_MS = 60_000L

        /** SYNC-06: full-row page size for the paged push (writes flush per page). */
        const val PUSH_PAGE_SIZE = 500

        /** Hot-path fetch cap (push guard / pull / merge). */
        const val FETCH_CAP_DOCS = 10_000

        /**
         * U3 hybrid hard cap for destructive-path fetches (REMOTE_OVERWRITE
         * staging, KEEP_LOCAL sweep): paginate to completion up to this
         * many docs, refuse beyond it — a pathological collection must
         * still fail closed before any delete.
         */
        const val DESTRUCTIVE_FETCH_CAP_DOCS = 100_000
    }
}

/**
 * CODE-F7 F-2: one readMarks KEEP_LOCAL sweep decision for one listed
 * cloud doc. [computedDocId] is the milli-canonical id parsed from the
 * doc fields; [listedDocId] is the doc's actual id in the collection,
 * which can be a legacy rendering of the same chapter (e.g. "m|10.1234"
 * for milli 10123, whose canonical rendering is "m|10.123").
 *
 * - Equivalence class local: keep the canonical truth; collect only the
 *   divergent listed duplicate for deletion, with no new tombstone (the
 *   annotation-dup precedent — the canonical doc/push is the truth).
 * - Equivalence class not local: delete the canonical key (prior
 *   behaviour) AND the listed id when divergent, so the legacy doc is
 *   actually removed, and tombstone the canonical key.
 *
 * Pure (no Firestore/Android) so the sweep logic is JVM-testable; the
 * caller supplies the already-listed docs, so this adds no new query.
 */
internal data class ReadMarkSweepDecision(
    val deletionIds: List<String>,
    val tombstoneKey: String?
)

internal fun readMarkSweepDecision(
    listedDocId: String,
    computedDocId: String,
    localMarkIds: Set<String>
): ReadMarkSweepDecision {
    return if (computedDocId in localMarkIds) {
        ReadMarkSweepDecision(
            deletionIds = if (listedDocId != computedDocId) listOf(listedDocId) else emptyList(),
            tombstoneKey = null
        )
    } else {
        ReadMarkSweepDecision(
            deletionIds = if (listedDocId != computedDocId) {
                listOf(computedDocId, listedDocId)
            } else {
                listOf(computedDocId)
            },
            tombstoneKey = computedDocId
        )
    }
}

/**
 * CODE-F7 F-2: readMarks tombstone test by milli equivalence, not raw
 * string. A tombstone stored under any rendering of the same
 * (mangaId, chapter milli) — legacy Float rendering such as "m|10.1234"
 * or the current milli rendering "m|10.123" — suppresses the mark at or
 * before its deletion time. This closes the same-pull resurrection
 * path: the pull/merge filters run before `applyTombstones` + reinsert,
 * so an equivalence-tombstoned remote mark is excluded from the
 * transaction instead of being deleted and re-inserted by it. The
 * exact-string check runs first, preserving prior behaviour for every
 * non-divergent pair. Pure and JVM-testable.
 */
internal fun isReadMarkTombstoned(
    computedDocId: String,
    updatedAt: Long,
    tombstones: Map<String, SyncTombstone>
): Boolean = ReadMarkTombstoneIndex(tombstones).isTombstoned(computedDocId, updatedAt)

/**
 * SYNC-08: prebuilt read-mark tombstone index for the pull/merge/overwrite
 * filters. The equivalence half of [isReadMarkTombstoned] used to linearly
 * scan every tombstone (re-parsing each id) for every remote mark —
 * O(marks × tombstones). Here the parseable readMarks tombstones are
 * folded ONCE into a `(mangaId, chapterMilli) -> max deletedAt` map, so
 * each lookup is O(1). Semantics are identical to the scan: the
 * exact-string check runs first (via the caller's map), then milli
 * equivalence with `deletedAt >= updatedAt`; unparseable ids never match
 * by equivalence. Pure and JVM-testable.
 */
internal class ReadMarkTombstoneIndex(private val tombstones: Map<String, SyncTombstone>) {

    private val equivalenceMaxDeletedAt: Map<Pair<String, Long>, Long> = buildMap {
        tombstones.values.forEach { tombstone ->
            if (tombstone.collection != "readMarks") return@forEach
            val (tombMangaId, tombChapter) =
                FirebaseSyncMerge.parseReadMarkDocId(tombstone.documentId) ?: return@forEach
            val tombMilli = ChapterNumberMilli.fromFloat(tombChapter) ?: return@forEach
            val key = tombMangaId to tombMilli
            val previous = get(key)
            if (previous == null || tombstone.deletedAt > previous) {
                put(key, tombstone.deletedAt)
            }
        }
    }

    fun isTombstoned(computedDocId: String, updatedAt: Long): Boolean {
        if (FirebaseSyncMerge.isTombstoned("readMarks", computedDocId, updatedAt, tombstones)) return true
        val (mangaId, chapter) = FirebaseSyncMerge.parseReadMarkDocId(computedDocId) ?: return false
        val milli = ChapterNumberMilli.fromFloat(chapter) ?: return false
        val deletedAt = equivalenceMaxDeletedAt[mangaId to milli] ?: return false
        return deletedAt >= updatedAt
    }
}

/**
 * U-27(c) cached-diff fingerprint over every value [FirebaseSyncManager.pushLocalSnapshot]
 * writes. Identical inputs ⇒ the push would write identical bytes, so the
 * second push is a safe no-op. Collection rows combine commutatively
 * (sum+xor of per-row hashes — SYNC-06, no sorted copies; Room
 * `ORDER BY <ts>` tie order can vary between reads); all pushed scalar/map
 * fields are included so any user-visible change fails the match. Pure
 * function (no Android/Firestore) → unit-tested.
 *
 * SYNC-06: the production path feeds this from lightweight push
 * projections (every fingerprinted column, no payload columns) so the
 * fingerprint never materialises full entity rows; the entity overload
 * below maps 1:1 and produces identical hashes (pinned by
 * LocalPushFingerprintTest).
 */
internal fun computeLocalPushFingerprintFromProjections(
    uid: String,
    favorites: List<FavoritePushProjection>,
    history: List<HistoryPushProjection>,
    annotations: List<AnnotationPushProjection>,
    readMarks: List<ReadMarkPushProjection>,
    tombstones: List<SyncTombstone>,
    settings: AppSettings,
    reader: ReaderSettings,
    storedEnabledSources: Set<String>,
    totalReadingTimeMs: Long,
    totalMangaRead: Int,
): Long {
    var h = 17L
    fun Long.mix(): Long {
        h = h * 31 + this
        return h
    }
    fun Int.mix(): Long {
        h = h * 31 + this.toLong()
        return h
    }
    fun String.mix(): Long {
        h = h * 31 + hashCode().toLong()
        return h
    }
    fun Double.mix(): Long {
        // java.lang.Double hashCode (bits of the double, not Float's)
        h = h * 31 + java.lang.Double.doubleToLongBits(this)
        return h
    }
    fun Float.mix(): Long {
        h = h * 31 + java.lang.Float.floatToIntBits(this).toLong()
        return h
    }
    fun Boolean.mix(): Long {
        h = h * 31 + (if (this) 1 else 0)
        return h
    }

    // SYNC-06: collection rows combine COMMUTATIVELY (sum + xor of
    // per-row hashes) instead of folding sorted copies — Room's ORDER BY
    // tie order can shuffle between reads, and sorting four full lists
    // just to fingerprint them materialised sorted duplicates of an
    // already fully-loaded push on every call. Row ORDER no longer
    // matters; the collection size is mixed separately so any
    // add/remove still changes the value. Scalar settings below stay
    // sequential (fixed field order, bounded).
    fun mixLong(seed: Long, value: Long): Long = seed * 31 + value
    fun mixInt(seed: Long, value: Int): Long = seed * 31 + value.toLong()
    fun mixStr(seed: Long, value: String): Long = seed * 31 + value.hashCode().toLong()
    fun mixBool(seed: Long, value: Boolean): Long = seed * 31 + (if (value) 1 else 0)

    uid.mix()
    favorites.size.mix()
    run {
        var sum = 0L; var xor = 0L
        favorites.forEach { e ->
            var r = 17L
            r = mixStr(r, e.mangaId); r = mixLong(r, e.addedAt); r = mixInt(r, e.readChapters)
            r = mixInt(r, e.totalChapters); r = mixBool(r, e.isFavorite); r = mixStr(r, e.readingStatus.orEmpty())
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    history.size.mix()
    run {
        var sum = 0L; var xor = 0L
        history.forEach { e ->
            var r = 17L
            r = mixStr(r, e.mangaId); r = mixLong(r, e.lastReadAt); r = mixLong(r, e.lastChapterNumberMilli)
            r = mixInt(r, e.readChapters); r = mixInt(r, e.totalChapters); r = mixLong(r, e.durationMs)
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    annotations.size.mix()
    run {
        var sum = 0L; var xor = 0L
        annotations.forEach { e ->
            var r = 17L
            r = mixStr(r, e.mangaId); r = mixStr(r, e.chapterUrl); r = mixInt(r, e.pageIndex)
            r = mixLong(r, e.updatedAt); r = mixStr(r, e.note); r = mixBool(r, e.isBookmarked)
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    readMarks.size.mix()
    run {
        var sum = 0L; var xor = 0L
        readMarks.forEach { e ->
            var r = 17L
            r = mixStr(r, e.mangaId); r = mixLong(r, e.chapterNumberMilli); r = mixLong(r, e.readAt)
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    tombstones.size.mix()
    run {
        var sum = 0L; var xor = 0L
        tombstones.forEach { e ->
            var r = 17L
            r = mixStr(r, e.collection); r = mixStr(r, e.documentId); r = mixLong(r, e.deletedAt)
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    storedEnabledSources.size.mix()
    run {
        var sum = 0L; var xor = 0L
        storedEnabledSources.forEach { e ->
            val r = mixStr(17L, e)
            sum += r; xor = xor xor r
        }
        sum.mix(); xor.mix()
    }
    settings.theme.name.mix()
    settings.useDynamicColors.mix()
    // Roaming theme customisation + shelf toggles: every pushed scalar must
    // dirty the fingerprint or a preset-only change would be skipped as an
    // "identical snapshot" and never roam. customAccentArgb mixes a
    // presence flag plus the value (or a -1 sentinel no packed ARGB long
    // can take — accents are positive 0xFFxxxxxx), so null ↔ value and
    // value ↔ value changes all differ.
    settings.themePresetId.mix()
    (settings.customAccentArgb != null).mix()
    (settings.customAccentArgb ?: -1L).mix()
    settings.themeShape.name.mix()
    settings.themeDensity.name.mix()
    settings.showFeaturedShelf.mix()
    settings.showSuggestedShelf.mix()
    settings.showTrendingShelf.mix()
    settings.secureReaderEnabled.mix()
    settings.notificationDeliveryMode.name.mix()
    settings.autoCleanupReadDownloads.mix()
    settings.cleanupAfterHours.mix()
    settings.imageCacheLimitMb.mix()
    settings.contentBlacklist.take(200).forEach { it.mix() }
    settings.spoilerCollapseDefault.mix()
    settings.mutedUserIds.take(100).forEach { it.mix() }
    totalReadingTimeMs.mix(); totalMangaRead.mix()
    reader.mode.name.mix(); reader.fitMode.name.mix(); reader.brightness.mix(); reader.pageSpacing.mix()
    reader.keepScreenOn.mix(); reader.showPageNumber.mix(); reader.autoWebtoonDetection.mix()
    reader.incognitoMode.mix(); reader.smartPrefetchEnabled.mix(); reader.hapticsEnabled.mix()
    reader.imageFilter.name.mix(); reader.autoOpenNextChapter.mix(); reader.showLiveReadersOverlay.mix()
    reader.showReactionOverlay.mix(); reader.dualPageLandscape.mix(); reader.webtoonAutoStitch.mix()
    reader.volumeButtonPageTurn.mix(); reader.doubleTapZoom.mix()
    return h
    }

/**
 * Entity-typed delegate of [computeLocalPushFingerprintFromProjections]:
 * maps each entity to its push projection (every fingerprinted field,
 * same names/order), so hashes are identical. Kept for the existing
 * JVM pin (LocalPushFingerprintTest) and any entity-shaped caller.
 */
internal fun computeLocalPushFingerprint(
    uid: String,
    favorites: List<FavoriteEntity>,
    history: List<ReadingHistoryEntity>,
    annotations: List<ReaderAnnotationEntity>,
    readMarks: List<ReadChapterEntity>,
    tombstones: List<SyncTombstone>,
    settings: AppSettings,
    reader: ReaderSettings,
    storedEnabledSources: Set<String>,
    totalReadingTimeMs: Long,
    totalMangaRead: Int,
): Long = computeLocalPushFingerprintFromProjections(
    uid = uid,
    favorites = favorites.map {
        FavoritePushProjection(it.mangaId, it.addedAt, it.readChapters, it.totalChapters, it.readingStatus, it.isFavorite)
    },
    history = history.map {
        HistoryPushProjection(it.mangaId, it.lastReadAt, it.lastChapterNumberMilli, it.readChapters, it.totalChapters, it.durationMs)
    },
    annotations = annotations.map {
        AnnotationPushProjection(it.mangaId, it.chapterUrl, it.pageIndex, it.updatedAt, it.note, it.isBookmarked)
    },
    readMarks = readMarks.map {
        ReadMarkPushProjection(it.mangaId, it.chapterNumberMilli, it.readAt)
    },
    tombstones = tombstones,
    settings = settings,
    reader = reader,
    storedEnabledSources = storedEnabledSources,
    totalReadingTimeMs = totalReadingTimeMs,
    totalMangaRead = totalMangaRead,
)
