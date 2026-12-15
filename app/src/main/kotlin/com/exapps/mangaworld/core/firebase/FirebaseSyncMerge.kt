package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import com.google.firebase.firestore.DocumentSnapshot

internal object FirebaseSyncMerge {
    /**
     * ACC-01 gate suppression (pure seam): while an account-switch gate is
     * pending for [gateUid] (persisted mirror in AppPreferences), merge/push
     * lanes for any OTHER uid must refuse — the frozen previous account's
     * Room rows would otherwise merge into/push over the new account's
     * cloud tree before the interactive gate completes. Same-uid re-login
     * is never blocked (its merge is the normal path).
     */
    fun gateBlocks(gateUid: String?, uid: String): Boolean =
        !gateUid.isNullOrBlank() && gateUid != uid

    // Local entries win ties so an equal clock value cannot roll a device back.
    // (Holds because maxBy returns the FIRST maximal element and local is
    // concatenated first — the groups below preserve that order.)
    fun favorites(
        local: Collection<FavoriteEntity>,
        remote: Collection<FavoriteEntity>
    ): List<FavoriteEntity> =
        (local + remote)
            .groupBy { it.mangaId }
            .values
            .map { candidates -> candidates.maxBy { it.addedAt } }

    fun history(
        local: Collection<ReadingHistoryEntity>,
        remote: Collection<ReadingHistoryEntity>
    ): List<ReadingHistoryEntity> =
        (local + remote)
            .groupBy { it.mangaId }
            .values
            .map { candidates -> candidates.maxBy { it.lastReadAt } }

    fun annotations(
        local: Collection<ReaderAnnotationEntity>,
        remote: Collection<ReaderAnnotationEntity>
    ): List<ReaderAnnotationEntity> =
        (local + remote)
            .groupBy(::annotationDocId)
            .values
            .map { candidates -> candidates.maxBy { it.updatedAt } }

    fun annotationDocId(entity: ReaderAnnotationEntity): String {
        // 64-bit SHA-256 prefix: 32-bit hashCode() collisions across chapter
        // URLs of one manga silently merged distinct annotations (F11).
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(entity.chapterUrl.toByteArray())
        val short = digest.take(8).joinToString("") { "%02x".format(it) }
        return listOf(entity.mangaId, short, entity.pageIndex.toString())
            .joinToString("_")
    }

    /** Pre-v8.2.7 key — matches old docs/tombstones during migration. */
    fun legacyAnnotationDocId(entity: ReaderAnnotationEntity): String =
        listOf(entity.mangaId, entity.chapterUrl.hashCode().toString(), entity.pageIndex.toString())
            .joinToString("_")

    /**
     * Cloud doc id for a read-chapter mark (FS-7). "|" separates the parts:
     * mangaIds never contain it and Firestore permits it in document ids.
     */
    fun readMarkDocId(mangaId: String, chapterNumber: Float): String =
        "$mangaId|$chapterNumber"

    /**
     * Milli-keyed twin of [readMarkDocId]. The rendering is deliberately the
     * Float rendering of the milli value, so for every realistic chapter
     * (<= 3 decimal places) the doc id is byte-identical to the id the
     * pre-v18 code built from the parsed Float — existing cloud docs and
     * tombstones keep matching with no cloud migration.
     */
    fun readMarkDocIdMilli(mangaId: String, chapterNumberMilli: Long): String =
        readMarkDocId(mangaId, ChapterNumberMilli.toFloat(chapterNumberMilli))

    // ─── Settings-staleness guard (U-10) ─────────────────────────────────
    //
    // Pure predicate behind FirebaseSyncManager.applyUserDocSettings so the
    // two-device settings drill has a JVM-level equivalent (DocumentSnapshot
    // cannot be faked on the JVM). A stale device push must not revert newer
    // local settings on every other device: skip strictly-older docs only —
    // an equal watermark re-applies (idempotent push, same bytes).
    //
    // SYNC-14 / owner decision U6 (accepted): this is deliberately plain
    // document-updatedAt last-writer-wins. The applied watermark is the last
    // *remote* doc applied, never a local-edit time, so an unpushed local
    // edit (inside the 60 s debounce or after a failed push) can be
    // overwritten by a newer cloud doc — and the next push then propagates
    // the overwritten values. Prompting on settings conflicts was rejected
    // as disproportionate for theme/toggles; the hourly/worker flush keeps
    // the unpushed window short in practice.
    fun shouldApplySettings(remoteUpdatedAt: Long, appliedAt: Long): Boolean =
        remoteUpdatedAt >= appliedAt

    /**
     * SYNC-05: the cloud `enabledSources` set to persist verbatim. Unknown
     * ids are PRESERVED, never intersected away at apply time: an id enabled
     * on device A that device B has not fetched yet (no registry entry, no
     * plugin_index record) must survive B's apply+push round trip, or B's
     * push permanently disables it on A too. Filtering is a render-time
     * concern only (screens already gate on SERVING + enabled), so an
     * unknown id in the stored set is inert until a runner exists for it;
     * only blank ids are dropped (corrupt-doc hygiene).
     */
    @Suppress("UNUSED_PARAMETER")
    fun enabledSourcesToStore(cloudSourceIds: Set<String>, knownIds: Set<String>): Set<String> {
        // knownIds is deliberately NOT intersected (see KDoc) — it is taken
        // so callers make the preserve-vs-filter choice explicitly and the
        // seam stays regression-testable in the BuiltinKnownIdsTest style.
        return cloudSourceIds.filter { it.isNotBlank() }.toSet()
    }

    // ─── Fetch-completeness guards (SYNC-01 / SYNC-07) ───────────────────
    //
    // Pure predicates behind the destructive-restore and merge paths.
    // A capped fetch that reports truncated must never drive deletes
    // (SYNC-01) and must never be recorded as a completed merge
    // (SYNC-07 — the startup coordinator only stamps its once-per-uid
    // merge flag, and only pushes, when merge returns normally).
    fun anyTruncated(truncatedFlags: Collection<Boolean>): Boolean =
        truncatedFlags.any { it }

    /** True when a destructive path must refuse before deleting anything. */
    fun shouldRefuseDestructiveRestore(truncatedFlags: Collection<Boolean>): Boolean =
        anyTruncated(truncatedFlags)

    // ─── Tombstone application indexes (SYNC-08) ─────────────────────────
    //
    // Built ONCE per applyTombstones call (was: getAll() + linear find per
    // annotation/read-mark tombstone — O(tombstones × table) with a full
    // materialisation each time). Keys cover both annotation id schemes so
    // legacy tombstones still resolve (FS-9).

    fun annotationIndexByDocId(
        entities: Collection<ReaderAnnotationEntity>
    ): Map<String, ReaderAnnotationEntity> =
        entities.flatMap { entity ->
            listOf(annotationDocId(entity) to entity, legacyAnnotationDocId(entity) to entity)
        }.toMap()

    fun readMarkIndex(
        marks: Collection<ReadChapterEntity>
    ): Map<Pair<String, Long>, ReadChapterEntity> =
        marks.associateBy { it.mangaId to it.chapterNumberMilli }

    // ─── Cloud tombstone doc ids (SYNC-13) ───────────────────────────────
    //
    // Reversible percent-encoding: "%" -> "%25" FIRST, then "/" -> "%2F".
    // The old replace("/", "_") collided ("a/b" == "a_b" in one collection),
    // losing the loser's cloud deletion. Cloud tombstone bodies carry
    // (collection, documentId) fields and readers read fields, not doc ids,
    // so the new encoding needs no read migration; newestTombstones dedupes
    // any transition duplicates by key.

    fun tombstoneDocumentId(collection: String, documentId: String): String =
        "${encodeTombstonePart(collection)}_${encodeTombstonePart(documentId)}"

    /** Inverse of [tombstoneDocumentId]'s encoding, as one `collection_documentId` string. */
    fun decodeTombstoneDocumentId(encoded: String): String {
        val out = StringBuilder(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%' && i + 2 < encoded.length) {
                when (encoded.substring(i + 1, i + 3)) {
                    "25" -> { out.append('%'); i += 3; continue }
                    "2F" -> { out.append('/'); i += 3; continue }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun encodeTombstonePart(part: String): String =
        part.replace("%", "%25").replace("/", "%2F")

    // ─── Tombstone predicates (U-11) ─────────────────────────────────────
    //
    // Pure versions of the FirebaseSyncManager/LocalBackupManager filters —
    // restore-vs-resurrect and push-guard tests exercise these directly.
    fun isTombstoned(
        collection: String,
        documentId: String,
        updatedAt: Long,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = tombstones["$collection|$documentId"]?.deletedAt?.let { it >= updatedAt } == true

    fun isAnnotationTombstoned(
        entity: ReaderAnnotationEntity,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = isTombstoned("readerAnnotations", annotationDocId(entity), entity.updatedAt, tombstones) ||
        isTombstoned("readerAnnotations", legacyAnnotationDocId(entity), entity.updatedAt, tombstones)

    fun newestTombstones(tombstones: List<SyncTombstone>): Map<String, SyncTombstone> =
        tombstones.groupBy { it.key }.mapValues { (_, candidates) -> candidates.maxBy { it.deletedAt } }

    /** FS-1 push guard: null remote pushes; ties keep the cloud row. */
    fun shouldPushLocal(localTs: Long, remoteTs: Long?): Boolean =
        remoteTs == null || localTs > remoteTs

    /** Inverse of [readMarkDocId]; null when the id is malformed. */
    fun parseReadMarkDocId(documentId: String): Pair<String, Float>? {
        val parts = documentId.split("|")
        if (parts.size != 2) return null
        val chapter = parts[1].toFloatOrNull() ?: return null
        if (parts[0].isBlank()) return null
        return parts[0] to chapter
    }

    // ─── Pull deserialization ─────────────────────────────────────────────
    //
    // Firestore's toObject() requires a public no-arg constructor, which none
    // of these Room entities have (only SyncTombstone is all-defaults). Using
    // toObject here throws on the first remote doc and aborts the whole pull,
    // so history/favorites silently never download (item 6). These tolerant
    // field readers return null for corrupt docs instead.

    /** mangaId falls back to the doc id (push writes use mangaId as doc id). */
    fun favorite(doc: DocumentSnapshot): FavoriteEntity? = runCatching {
        // Junk guard: release POJOs predating explicit-map writes were stored
        // under obfuscated single-letter keys (R8 renamed the getters). Such
        // docs carry none of the stable keys — skip them so pulls never
        // resurrect blank rows (they heal on the next overwrite push).
        // Empty/missing data keeps the legacy lenient path (unit-test mocks).
        if (isObfuscatedDoc(doc, FAVORITE_SYNC_KEYS)) return null
        val mangaId = doc.getString("mangaId")?.takeIf { it.isNotBlank() } ?: doc.id
        if (mangaId.isBlank()) return null
        FavoriteEntity(
            mangaId = mangaId,
            slug = doc.getString("slug").orEmpty(),
            title = doc.getString("title").orEmpty(),
            coverUrl = doc.getString("coverUrl").orEmpty(),
            sourceId = doc.getString("sourceId").orEmpty(),
            addedAt = doc.getLong("addedAt") ?: 0L,
            readChapters = doc.getLong("readChapters")?.toInt() ?: 0,
            totalChapters = doc.getLong("totalChapters")?.toInt() ?: 0,
            readingStatus = doc.getString("readingStatus"),
            isFavorite = doc.getBoolean("isFavorite") ?: true
        )
    }.getOrNull()

    fun history(doc: DocumentSnapshot): ReadingHistoryEntity? = runCatching {
        if (isObfuscatedDoc(doc, HISTORY_SYNC_KEYS)) return null
        val mangaId = doc.getString("mangaId")?.takeIf { it.isNotBlank() } ?: doc.id
        if (mangaId.isBlank()) return null
        // F7: storage is milli now. A missing field keeps the legacy
        // tolerant default (0); a present-but-unconvertible value drops
        // the doc (codec hardening, same contract as the other pulls).
        val rawLastChapter = doc.getDouble("lastChapterNumber")
        val lastChapterMilli = if (rawLastChapter == null) 0L
            else ChapterNumberMilli.fromDouble(rawLastChapter) ?: return null
        ReadingHistoryEntity(
            mangaId = mangaId,
            slug = doc.getString("slug").orEmpty(),
            title = doc.getString("title").orEmpty(),
            coverUrl = doc.getString("coverUrl").orEmpty(),
            sourceId = doc.getString("sourceId").orEmpty(),
            lastChapterNumberMilli = lastChapterMilli,
            lastChapterUrl = doc.getString("lastChapterUrl").orEmpty(),
            lastReadAt = doc.getLong("lastReadAt") ?: 0L,
            readChapters = doc.getLong("readChapters")?.toInt() ?: 0,
            totalChapters = doc.getLong("totalChapters")?.toInt() ?: 0,
            durationMs = doc.getLong("durationMs") ?: 0L
        )
    }.getOrNull()

    fun annotation(doc: DocumentSnapshot): ReaderAnnotationEntity? = runCatching {
        if (isObfuscatedDoc(doc, ANNOTATION_SYNC_KEYS)) return null
        val mangaId = doc.getString("mangaId")?.takeIf { it.isNotBlank() } ?: return null
        val chapterUrl = doc.getString("chapterUrl")?.takeIf { it.isNotBlank() } ?: return null
        ReaderAnnotationEntity(
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            pageIndex = doc.getLong("pageIndex")?.toInt() ?: 0,
            note = doc.getString("note").orEmpty(),
            isBookmarked = doc.getBoolean("isBookmarked") == true,
            updatedAt = doc.getLong("updatedAt") ?: 0L
        )
    }.getOrNull()

    // ─── Push serialization ───────────────────────────────────────────────
    //
    // NEVER push Room POJOs directly: R8 renames Kotlin getters in release
    // builds, so FavoriteEntity et al. landed in Firestore under obfuscated
    // single-letter keys (a..g) with no readingStatus — invisible to every
    // named-field query (public library) and reader. Explicit maps keep stable
    // keys regardless of shrinking (proguard keeps are a second net, below).

    private val FAVORITE_SYNC_KEYS = setOf(
        "mangaId", "slug", "title", "coverUrl", "sourceId", "addedAt",
        "readChapters", "totalChapters", "readingStatus", "isFavorite"
    )

    private val HISTORY_SYNC_KEYS = setOf(
        "mangaId", "slug", "title", "coverUrl", "sourceId", "lastChapterNumber",
        "lastChapterUrl", "lastReadAt", "readChapters", "totalChapters", "durationMs"
    )

    private val ANNOTATION_SYNC_KEYS = setOf(
        "mangaId", "chapterUrl", "pageIndex", "note", "isBookmarked", "updatedAt"
    )

    /**
     * True when the doc has fields but NONE of the stable sync keys — the
     * fingerprint of R8-obfuscated release writes (a..g). Empty/missing data
     * is NOT junk (keeps the legacy lenient path and relaxed-mock tests).
     */
    private fun isObfuscatedDoc(doc: DocumentSnapshot, knownKeys: Set<String>): Boolean {
        val keys = doc.data?.keys ?: return false
        return keys.isNotEmpty() && keys.none { it in knownKeys }
    }

    /** Field names mirror [favorite] exactly — readers and writers share them. */
    fun favoriteToMap(entity: FavoriteEntity): Map<String, Any?> = mapOf(
        "mangaId" to entity.mangaId,
        "slug" to entity.slug,
        "title" to entity.title,
        "coverUrl" to entity.coverUrl,
        "sourceId" to entity.sourceId,
        "addedAt" to entity.addedAt,
        "readChapters" to entity.readChapters,
        "totalChapters" to entity.totalChapters,
        "readingStatus" to entity.readingStatus,
        "isFavorite" to entity.isFavorite
    )

    /** Field names mirror [history] exactly. Floats ride as doubles. */
    fun historyToMap(entity: ReadingHistoryEntity): Map<String, Any?> = mapOf(
        "mangaId" to entity.mangaId,
        "slug" to entity.slug,
        "title" to entity.title,
        "coverUrl" to entity.coverUrl,
        "sourceId" to entity.sourceId,
        "lastChapterNumber" to ChapterNumberMilli.toDouble(entity.lastChapterNumberMilli),
        "lastChapterUrl" to entity.lastChapterUrl,
        "lastReadAt" to entity.lastReadAt,
        "readChapters" to entity.readChapters,
        "totalChapters" to entity.totalChapters,
        "durationMs" to entity.durationMs
    )

    /** Field names mirror [annotation] exactly. */
    fun annotationToMap(entity: ReaderAnnotationEntity): Map<String, Any?> = mapOf(
        "mangaId" to entity.mangaId,
        "chapterUrl" to entity.chapterUrl,
        "pageIndex" to entity.pageIndex,
        "note" to entity.note,
        "isBookmarked" to entity.isBookmarked,
        "updatedAt" to entity.updatedAt
    )
}
