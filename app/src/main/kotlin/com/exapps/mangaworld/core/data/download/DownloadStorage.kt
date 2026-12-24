package com.exapps.mangaworld.core.data.download

import java.io.File

internal object DownloadStorage {
    // Control chars and Unicode bidi overrides are filesystem-legal but
    // produce spoofed/confusing display names — strip them at the chokepoint.
    private val UNSAFE_CHARS = Regex("""[\p{C}\u200E\u200F\u202A-\u202E\u2066-\u2069]""")

    private fun sanitised(name: String): String =
        name.replace(Regex("""[/\\:*?"<>|]"""), "_")
            .replace(UNSAFE_CHARS, "")
            .trim()

    /** Pre-M-4 naming, kept byte-identical for legacy on-disk directories. */
    private fun legacySafeName(name: String, fallback: String): String =
        sanitised(name)
            .take(80)
            .takeUnless { it == "." || it == ".." }
            .orEmpty()
            .ifBlank { fallback }

    /**
     * M-4: canonical naming within the old 80-char budget — sanitised
     * stem truncated to 60 chars plus a 16-hex-digit (64-bit) SHA-256
     * suffix of the FULL ORIGINAL input (Round-3 F-M4-2: 8 hex digits /
     * 32 bits was collision-resistant, not injective; 60 + 1 + 16 = 77
     * chars still fits the budget, worst-case UTF-8 well under 255
     * bytes). Hashing the original (not the sanitised stem) keeps
     * `a:b` and `a_b` apart; the 60-char stem keeps names differing
     * only past char 80 apart via the hash. Identical inputs still map
     * identically, so resume/adoption are stable. Safe to widen now:
     * the 8-digit form shipped in no release (Round-1 train uncommitted).
     */
    private fun canonicalSafeName(name: String, fallback: String, hashInput: String = name): String {
        val base = sanitised(name)
            .take(60)
            .takeUnless { it == "." || it == ".." }
            .orEmpty()
            .ifBlank { fallback }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(hashInput.toByteArray(Charsets.UTF_8))
        val suffix = digest.joinToString("") { "%02x".format(it) }.take(16)
        return "${base}_$suffix"
    }

    private fun chapterSegment(chapterUrl: String): String =
        chapterUrl.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast("/")

    /**
     * NET-05 normalised identity for the canonical chapter key: the FULL
     * URL (scheme + host + path) with query/fragment stripped and trailing
     * slashes trimmed. Query stripping intentionally preserves the pinned
     * equivalence `/12/` ≡ `/12?utm=x` (tracking parameters must not fork
     * a chapter's directory); the residual — chapter identity carried only
     * in the query (`…/read?chapter=12`) — still collides, as it did
     * before. The segment remains the human-readable stem only.
     */
    private fun normalisedChapterUrl(chapterUrl: String): String =
        chapterUrl.substringBefore("#").substringBefore("?").trim().trimEnd('/')

    /** Canonical (injective) chapter directory key — hashes the full normalised URL. */
    fun chapterKey(chapterUrl: String): String =
        canonicalSafeName(chapterSegment(chapterUrl), "chapter", hashInput = normalisedChapterUrl(chapterUrl))

    /**
     * Previous canonical chapter key (segment-only hash) — PERMANENT legacy
     * dual-read tier. Directories minted by older builds under this key
     * keep resolving, adopting (rename-on-enqueue) and deleting through
     * every lane below; this tier is never dropped (see the deletion
     * warning on [existingChapterDirectories]).
     */
    fun segmentHashedChapterKey(chapterUrl: String): String =
        canonicalSafeName(chapterSegment(chapterUrl), "chapter")

    /** Pre-M-4 chapter key — legacy directories and display fallbacks only. */
    fun legacyChapterKey(chapterUrl: String): String =
        legacySafeName(chapterSegment(chapterUrl), "chapter")

    fun canonicalMangaDir(downloadsRoot: File, mangaId: String): File {
        val root = downloadsRoot.canonicalFile
        return File(root, canonicalSafeName(mangaId, "manga")).canonicalFile.also {
            require(isDescendant(root, it)) { "Invalid manga directory" }
        }
    }

    /** Pre-M-4 canonical manga dir (plain sanitised mangaId) — adoption reads only. */
    private fun legacyCanonicalMangaDir(downloadsRoot: File, mangaId: String): File {
        val root = downloadsRoot.canonicalFile
        return File(root, legacySafeName(mangaId, "manga")).canonicalFile.also {
            require(isDescendant(root, it)) { "Invalid legacy manga directory" }
        }
    }

    fun legacyMangaDir(downloadsRoot: File, mangaTitle: String?): File? =
        mangaTitle?.takeIf { it.isNotBlank() }?.let { title ->
            val root = downloadsRoot.canonicalFile
            File(root, legacySafeName(title, "manga")).canonicalFile.also {
                require(isDescendant(root, it)) { "Invalid legacy manga directory" }
            }
        }

    fun resolveExistingMangaDir(downloadsRoot: File, mangaId: String, mangaTitle: String? = null): File {
        val canonical = canonicalMangaDir(downloadsRoot, mangaId)
        val legacyCanonical = legacyCanonicalMangaDir(downloadsRoot, mangaId)
        val legacy = legacyMangaDir(downloadsRoot, mangaTitle)
        return when {
            canonical.exists() -> canonical
            legacyCanonical.exists() -> legacyCanonical
            legacy?.exists() == true -> legacy
            else -> canonical
        }
    }

    fun canonicalChapterDir(downloadsRoot: File, mangaId: String, chapterUrl: String): File {
        val mangaDir = canonicalMangaDir(downloadsRoot, mangaId)
        return File(mangaDir, chapterKey(chapterUrl)).canonicalFile.also {
            require(isDescendant(mangaDir, it)) { "Invalid chapter directory" }
        }
    }

    fun resolveExistingChapterDir(downloadsRoot: File, mangaId: String, chapterUrl: String, mangaTitle: String? = null): File {
        val canonical = canonicalChapterDir(downloadsRoot, mangaId, chapterUrl)
        if (canonical.exists()) return canonical
        val legacyKey = legacyChapterKey(chapterUrl)
        // NET-05: the previous segment-hashed tier sits under the canonical
        // manga root (its only historical construction site) and outranks
        // the pre-M-4 plain key; both stay readable permanently.
        val segmentKey = segmentHashedChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            File(canonicalMangaDir(downloadsRoot, mangaId), segmentKey).canonicalFile,
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        return candidates.firstOrNull { it.exists() } ?: canonical
    }

    /**
     * DB-09 union enumeration: EVERY existing manga root for one manga —
     * canonical hashed, plain mangaId (pre-M-4), and title-based legacy —
     * de-duplicated by canonical path. Single-root readers
     * (`resolveExistingMangaDir` consumers listing chapters) hide chapters
     * when the canonical dir exists beside legacy chapters (rename failure
     * or title change); enumerating listings over this union (as the
     * chapter counter already does) keeps both generations visible.
     */
    fun existingMangaDirectories(
        downloadsRoot: File,
        mangaId: String,
        mangaTitle: String? = null
    ): List<File> {
        val candidates = listOfNotNull(
            canonicalMangaDir(downloadsRoot, mangaId),
            legacyCanonicalMangaDir(downloadsRoot, mangaId),
            legacyMangaDir(downloadsRoot, mangaTitle)
        )
        return candidates
            .filter { it.exists() }
            .distinctBy { it.canonicalPath }
    }

    /**
     * Round-3 F-M4-1: every existing on-disk copy of one chapter across
     * ALL naming roots — canonical hashed dir, plain-keyed dir under the
     * canonical manga root, plain-keyed dir under the legacy plain
     * mangaId root, and plain-keyed dir under the title-based legacy
     * root (needs [mangaTitle]). Chapter deletion must remove every
     * candidate: deleting only the resolved one lets dual-read resurrect
     * a surviving legacy copy on the next read. Candidates are built
     * only under known manga roots (each canonicalised + descent-checked
     * by construction), de-duplicated by canonical path.
     *
     * NET-05: the previous segment-hashed tier (under the canonical manga
     * root) is enumerated here too — PERMANENTLY. Deleting only the new
     * canonical dir would resurrect the chapter through this tier's
     * dual-read on the very next resolve.
     */
    fun existingChapterDirectories(
        downloadsRoot: File,
        mangaId: String,
        chapterUrl: String,
        mangaTitle: String? = null
    ): List<File> {
        val legacyKey = legacyChapterKey(chapterUrl)
        val segmentKey = segmentHashedChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            canonicalChapterDir(downloadsRoot, mangaId, chapterUrl),
            File(canonicalMangaDir(downloadsRoot, mangaId), segmentKey).canonicalFile,
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        return candidates
            .filter { it.exists() }
            .distinctBy { it.canonicalPath }
    }

    /**
     * M-4 adoption: rename a pre-hashing manga directory (title-based or
     * plain mangaId-based) to the canonical hashed name, once, only when
     * the canonical dir does not exist yet. Never overwrites an existing
     * canonical directory and never deletes the legacy copy on failure —
     * dual-read resolution keeps serving it either way.
     */
    fun migrateLegacyDirectoryIfNeeded(downloadsRoot: File, mangaId: String, mangaTitle: String?) {
        val canonical = canonicalMangaDir(downloadsRoot, mangaId)
        if (canonical.exists()) return
        val legacyTitle = legacyMangaDir(downloadsRoot, mangaTitle)
        val legacyPlain = legacyCanonicalMangaDir(downloadsRoot, mangaId)
        val source = when {
            legacyTitle?.exists() == true -> legacyTitle
            legacyPlain.exists() -> legacyPlain
            else -> return
        }
        canonical.parentFile?.mkdirs()
        if (!source.renameTo(canonical)) {
            // C L-4: count/outcome only — slug-derived paths stay out of logcat.
            android.util.Log.w("DownloadStorage", "Legacy dir migration failed (source name hash ${source.name.hashCode()})")
        }
    }

    /**
     * M-4 chapter-level adoption, called on enqueue/worker start (IO
     * threads): after the manga-level adoption above, rename a legacy
     * plain-keyed chapter dir under whichever manga root holds it to the
     * canonical hashed chapter dir, so resume keeps the user's pages
     * instead of restarting beside them.
     */
    fun migrateLegacyChapterDirectoryIfNeeded(
        downloadsRoot: File,
        mangaId: String,
        chapterUrl: String,
        mangaTitle: String? = null
    ) {
        migrateLegacyDirectoryIfNeeded(downloadsRoot, mangaId, mangaTitle)
        val canonical = canonicalChapterDir(downloadsRoot, mangaId, chapterUrl)
        if (canonical.exists()) return
        val legacyKey = legacyChapterKey(chapterUrl)
        // NET-05: adopt the previous segment-hashed tier first — it is the
        // most recent legacy layout and the one live installs actually hold.
        val segmentKey = segmentHashedChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            File(canonicalMangaDir(downloadsRoot, mangaId), segmentKey).canonicalFile,
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        val source = candidates.firstOrNull { it.exists() } ?: return
        canonical.parentFile?.mkdirs()
        if (!source.renameTo(canonical)) {
            android.util.Log.w("DownloadStorage", "Legacy chapter dir migration failed (source name hash ${source.name.hashCode()})")
        }
    }

    /**
     * DB-10 (wired, not dead): true when [directory] is a strict descendant
     * of any manga root for [mangaId] — canonical hashed, plain mangaId,
     * or the title-based legacy root (needs [mangaTitle]; omitting it
     * false-negatives title-root chapters, the pre-fix behaviour).
     */
    fun isChapterDirectory(
        downloadsRoot: File,
        mangaId: String,
        directory: File,
        mangaTitle: String? = null
    ): Boolean =
        runCatching {
            val dir = directory.canonicalFile
            val titleRoot = legacyMangaDir(downloadsRoot, mangaTitle)
            isDescendant(canonicalMangaDir(downloadsRoot, mangaId), dir) ||
                isDescendant(legacyCanonicalMangaDir(downloadsRoot, mangaId), dir) ||
                (titleRoot != null && isDescendant(titleRoot, dir))
        }.getOrDefault(false)

    fun isMangaDirectory(downloadsRoot: File, directory: File): Boolean =
        runCatching { isDescendant(downloadsRoot.canonicalFile, directory.canonicalFile) }.getOrDefault(false)

    /**
     * M-1 account-switch enumeration: every manga directory directly under
     * [downloadsRoot] (canonical hashed names and legacy plain/title names
     * alike — the root's children ARE the per-manga directories; nothing
     * else is stored there). Privacy rationale: downloaded pages are the
     * previous account's library content, keyed by mangaId-derived names.
     * Wiping the Room rows alone would leave the files discoverable by
     * [resolveExistingMangaDir] dual-read, so the next account downloading
     * the same manga would inherit the previous account's pages. Callers
     * capture this list BEFORE their DB wipe and delete only after it
     * commits (see FirebaseStartupCoordinator). A missing root enumerates
     * as empty (nothing was ever downloaded there). An existing but
     * unreadable root (`listFiles()` returns null — Round-3 B-F3) returns
     * null, distinguishable from empty: the coordinator must abort the
     * wipe BEFORE its DB transaction rather than wipe rows and strand
     * the previous account's directories.
     */
    fun mangaDirectories(downloadsRoot: File): List<File>? {
        if (!downloadsRoot.isDirectory) return emptyList()
        val root = downloadsRoot.canonicalFile
        val children = root.listFiles() ?: return null
        return children
            .filter { it.isDirectory }
            .map { it.canonicalFile }
            .filter { isDescendant(root, it) }
    }

    /**
     * M-1 account-switch deletion companion to [mangaDirectories]: deletes
     * only captured directories that are still strict descendants of
     * [downloadsRoot] (re-validated here, so a stale or tampered list can
     * never delete outside the downloads root). Best-effort per directory:
     * failures are logged and swallowed — a file-delete failure must never
     * roll back an already-committed DB wipe. A leftover directory is
     * NOT unreachable —
     * `DownloadQueueManager.syncFileSystemWithDatabase()` rebuilds
     * `downloaded_manga` rows from any orphan carrying `metadata.json`
     * when the user opens Local Storage, so a stranded previous-account
     * directory can resurface under the new account. Three lanes close
     * that remainder (see the pending-delete store below): the
     * coordinator records every captured directory BEFORE its delete
     * attempts and clears each entry only on confirmed deletion; the
     * boot-time `DownloadOrphanSweeper` (`DownloadOrphanSweep.kt`)
     * consumes the pending list on the next process start — including
     * while `downloaded_manga` is empty, because coordinator capture
     * is positive identification — guarded by a DB-reference recheck
     * so a directory the new account has since re-downloaded is kept
     * and merely de-listed; and the filesystem sync skips pending
     * directories outright, so no rows resurrect this session. The
     * sweeper's general metadata-inference lane still sweeps nothing
     * while `downloaded_manga` is empty (an empty table cannot tell
     * wipe leftovers from crash/import recovery dirs).
     */
    fun deleteMangaDirectories(downloadsRoot: File, directories: List<File>) {
        val root = runCatching { downloadsRoot.canonicalFile }.getOrNull() ?: return
        directories.forEach { dir ->
            val target = runCatching { dir.canonicalFile }.getOrNull() ?: return@forEach
            if (!isDescendant(root, target)) return@forEach
            val deleted = runCatching { target.deleteRecursively() }.getOrDefault(false)
            if (!deleted && target.exists()) {
                runCatching { android.util.Log.w("DownloadStorage", "Account-switch directory delete failed (name hash ${target.name.hashCode()})") }
            }
        }
    }

    private fun isDescendant(parent: File, child: File): Boolean =
        child.toPath().startsWith(parent.toPath()) && child != parent

    // ─── DB-07 ownerUid sidecar stamp (additive) ──────────────────────────
    //
    // Downloaded manga directories are keyed by mangaId-derived names only,
    // so dual-read resolution cannot tell WHICH account downloaded the
    // pages in a directory. The additive `ownerUid` field in the existing
    // `metadata.json` sidecar stamps the downloading account: readers
    // (the pending-delete lane in particular) skip a directory whose stamp
    // does not match the account the deletion was captured for — a
    // re-download under the new account restamps it, and deleting it
    // would destroy the new account's pages.
    //
    // Reach within this file: [stampOwnerUid] only ENRICHES an existing,
    // parseable sidecar (temp+rename, every other field preserved); it
    // never creates one, so an unstamped legacy directory reads as unknown
    // (null) and existing guards apply unchanged. Slice A2 wired the
    // persist-path call sites: `DownloadQueueManager.writeMetadataJson`
    // (download path) and the import metadata writer both stamp via
    // `DownloadQueueManager.stampCurrentOwnerUid` after writing the sidecar,
    // so newly written directories carry the downloading account.

    const val METADATA_FILE_NAME = "metadata.json"
    const val OWNER_UID_KEY = "ownerUid"

    /** Bounded sidecar parse (length pre-check, mirror of the sweep cap). */
    private fun readMetadataJson(mangaDir: File): org.json.JSONObject? {
        val metadataFile = File(mangaDir, METADATA_FILE_NAME)
        if (!metadataFile.isFile || metadataFile.length() > MAX_METADATA_BYTES) return null
        return runCatching {
            org.json.JSONObject(metadataFile.readText())
        }.getOrNull()
    }

    /** The stamped downloading account, or null (absent/malformed/oversized sidecar). */
    fun readOwnerUid(mangaDir: File): String? =
        readMetadataJson(mangaDir)?.optString(OWNER_UID_KEY, "")?.takeIf { it.isNotBlank() }

    /**
     * True only on POSITIVE mismatch: a stamp exists, [expectedOwnerUid]
     * is known, and the two differ. Unknown on either side is never a
     * mismatch — callers fall back to their existing guards.
     */
    fun ownerUidMismatch(mangaDir: File, expectedOwnerUid: String?): Boolean {
        if (expectedOwnerUid.isNullOrBlank()) return false
        val stamped = readOwnerUid(mangaDir) ?: return false
        return stamped != expectedOwnerUid
    }

    /**
     * Stamp [ownerUid] into an existing sidecar, preserving every other
     * field (temp sibling + rename, like the pending-delete store).
     * Returns false — writing nothing — when the sidecar is absent,
     * malformed, oversized, or the stamp cannot land.
     */
    fun stampOwnerUid(mangaDir: File, ownerUid: String): Boolean {
        if (ownerUid.isBlank()) return false
        val metadataFile = File(mangaDir, METADATA_FILE_NAME)
        val json = readMetadataJson(mangaDir) ?: return false
        json.put(OWNER_UID_KEY, ownerUid)
        val tmp = File(metadataFile.parentFile, "$METADATA_FILE_NAME.tmp")
        return runCatching {
            tmp.writeText(json.toString(2))
            if (tmp.renameTo(metadataFile)) {
                true
            } else {
                // IMG-09: fail closed. The old direct writeText fallback could
                // truncate the only copy of the sidecar on a crash mid-write;
                // an unstamped sidecar reads as unknown, which the documented
                // contract already handles ("writing nothing").
                tmp.delete()
                false
            }
        }.getOrElse {
            runCatching { tmp.delete() }
            runCatching {
                android.util.Log.w("DownloadStorage", "ownerUid stamp failed (name hash ${mangaDir.name.hashCode()})")
            }
            false
        }
    }

    // ─── Pending-delete store (account-switch file cleanup) ───────────────
    //
    // The account-switch wipe commits its DB transaction BEFORE deleting
    // the captured download directories (fail-safe: a file failure must
    // never roll the DB back). A process death or delete failure in that
    // window strands previous-account directories that the Local Storage
    // filesystem sync would resurrect under the new account. This store
    // is the durable hand-off: the coordinator records every captured
    // directory BEFORE attempting any delete and clears each entry only
    // after that directory is confirmed gone, so a crash anywhere in the
    // window loses at worst an entry for an already-deleted directory
    // (self-healing: the boot lane sees it missing and clears it) rather
    // than a stranded directory with no surviving record. The boot sweep
    // consumes the list on the next process start (even while
    // `downloaded_manga` is empty — coordinator capture IS positive
    // identification, unlike metadata inference), and the filesystem
    // sync skips listed directories so they cannot resurrect rows this
    // session. See DownloadOrphanSweep.kt for the consumption guard.

    /**
     * One directory awaiting deletion, with its coordinator capture time.
     * [ownerUid] (DB-07, additive, nullable) is the account the directory
     * was captured FOR — its sidecar stamp when present, else the outgoing
     * uid the coordinator captured under; null on legacy two-column lines.
     */
    data class PendingDeleteEntry(
        val capturedAtMillis: Long,
        val directoryName: String,
        val ownerUid: String? = null
    )

    const val PENDING_DELETE_FILE_NAME = "download-pending-deletes.txt"

    /** The pending-delete store lives in internal storage (`filesDir`). */
    fun pendingDeleteStoreFile(filesDir: File): File = File(filesDir, PENDING_DELETE_FILE_NAME)

    /**
     * Merge [entries] into the store (deduplicated by directory name,
     * earliest capture wins). Entries that are not a single path segment
     * canonically under [downloadsRoot] are dropped. Never throws.
     *
     * DB-07 (Slice A2 contract): returns true only when the merged store was
     * durably persisted (temp+rename landed); false when persistence failed
     * (failure is still logged count-only, temp cleaned, previous store kept
     * intact — never a direct-write fallback). An empty valid entry set is
     * vacuously durable and returns true (nothing outstanding to persist).
     * The account-switch coordinator (Slice A1) aborts its wipe when this
     * returns false, so a lost first-ever write can no longer strand
     * previous-account directories untracked.
     *
     * File format: one `<epochMillis>\t<directoryName>` line per entry,
     * plus an additive third `<ownerUid>` column (DB-07) when known —
     * two-column legacy lines still read with a null owner. Directory
     * names here are single segments minted by this object (control
     * characters stripped at sanitisation), so the tab separator cannot
     * appear inside a name minted by the coordinator.
     */
    fun recordPendingDeletes(storeFile: File, downloadsRoot: File, entries: List<PendingDeleteEntry>): Boolean {
        return try {
            if (storeFile.path.isBlank()) return false
            val validNew = entries.filter { isValidPendingName(downloadsRoot, it.directoryName) }
            if (validNew.isEmpty()) return true
            val merged = (readPendingDeletes(storeFile, downloadsRoot) + validNew)
                .groupBy { it.directoryName }
                .values
                .mapNotNull { group -> group.minByOrNull { it.capturedAtMillis } }
                .sortedBy { it.directoryName }
            writePendingDeletes(storeFile, merged)
        } catch (t: Throwable) {
            logPendingStoreFailure("record", entries.size, t)
            false
        }
    }

    /**
     * Read the store, validating EVERY line: the timestamp must parse
     * and the directory name must be a single segment whose canonical
     * path is a strict descendant of [downloadsRoot] (dropping
     * `../`-escapes, absolute paths and symlink escapes). Invalid lines
     * are dropped, never followed. An oversized store (> 256 KiB) reads
     * as empty rather than being parsed unboundedly. Never throws.
     */
    fun readPendingDeletes(storeFile: File, downloadsRoot: File): List<PendingDeleteEntry> {
        try {
            if (storeFile.path.isBlank() || !storeFile.isFile) return emptyList()
            if (storeFile.length() > MAX_PENDING_DELETE_BYTES) {
                logPendingStoreFailure("read-oversized", 0, null)
                return emptyList()
            }
            val root = downloadsRoot.canonicalFile
            val byName = LinkedHashMap<String, PendingDeleteEntry>()
            storeFile.readLines().forEach { rawLine ->
                val line = rawLine.trimEnd('\r')
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val separator = line.indexOf('\t')
                if (separator <= 0) return@forEach
                val capturedAt = line.substring(0, separator).toLongOrNull() ?: return@forEach
                val rest = line.substring(separator + 1)
                val nameEnd = rest.indexOf('\t')
                val directoryName = (if (nameEnd >= 0) rest.substring(0, nameEnd) else rest).trim()
                // DB-07 additive third column; absent on legacy lines.
                val ownerUid = if (nameEnd >= 0) {
                    rest.substring(nameEnd + 1).trim().takeIf { it.isNotBlank() }
                } else {
                    null
                }
                if (!isValidPendingName(root, directoryName)) return@forEach
                byName.putIfAbsent(directoryName, PendingDeleteEntry(capturedAt, directoryName, ownerUid))
            }
            return byName.values.toList()
        } catch (t: Throwable) {
            logPendingStoreFailure("read", 0, t)
            return emptyList()
        }
    }

    /**
     * Remove [directoryNames] from the store (rewriting the remainder,
     * or deleting the store file when nothing remains). Names are
     * matched literally against the validated read, so clearing an
     * absent name is a no-op rewrite of the same remainder. Never
     * throws — a failed clear leaves entries the boot lane resolves
     * idempotently (missing directory clears; referenced keeps files).
     */
    fun clearPendingDeletes(storeFile: File, downloadsRoot: File, directoryNames: Collection<String>) {
        try {
            if (directoryNames.isEmpty()) return
            val names = directoryNames.toSet()
            val remaining = readPendingDeletes(storeFile, downloadsRoot)
                .filter { it.directoryName !in names }
            writePendingDeletes(storeFile, remaining)
        } catch (t: Throwable) {
            logPendingStoreFailure("clear", directoryNames.size, t)
        }
    }

    /** Pure pending-membership predicate (the filesystem-sync seam). */
    fun isPendingDelete(directoryName: String, entries: List<PendingDeleteEntry>): Boolean =
        entries.any { it.directoryName == directoryName }

    private fun isValidPendingName(downloadsRoot: File, directoryName: String): Boolean {
        if (directoryName.isBlank() || directoryName == "." || directoryName == "..") return false
        if (directoryName.contains('/') || directoryName.contains('\\')) return false
        return runCatching {
            val root = downloadsRoot.canonicalFile
            // Canonical resolution defeats symlink escapes as well as
            // `..` segments (already excluded above, belt and braces).
            isDescendant(root, File(root, directoryName).canonicalFile)
        }.getOrDefault(false)
    }

    /**
     * DB-07: true only when the store durably landed (temp+rename success,
     * or an emptied store whose file is gone). Failure leaves the previous
     * store intact, cleans the temp sibling, logs count-only, returns false.
     */
    private fun writePendingDeletes(storeFile: File, entries: List<PendingDeleteEntry>): Boolean {
        if (entries.isEmpty()) {
            return runCatching { storeFile.delete() }.getOrDefault(false) || !storeFile.exists()
        }
        // Temp sibling + rename: a crash mid-write keeps the previous
        // store intact instead of truncating the only copy.
        val text = entries.joinToString("\n") { entry ->
            if (entry.ownerUid.isNullOrBlank()) {
                "${entry.capturedAtMillis}\t${entry.directoryName}"
            } else {
                "${entry.capturedAtMillis}\t${entry.directoryName}\t${entry.ownerUid}"
            }
        } + "\n"
        var written = false
        runCatching {
            storeFile.parentFile?.mkdirs()
            val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
            tmp.writeText(text)
            // IMG-09: fail closed — no direct writeText fallback. A crash
            // mid-fallback would truncate the only copy of the pending-delete
            // store; a failed write keeps the previous store intact and is
            // logged count-only below (metadata-inference lane remains cover).
            written = tmp.renameTo(storeFile)
            if (!written) runCatching { tmp.delete() }
        }
        if (!written) logPendingStoreFailure("write", entries.size, null)
        return written
    }

    private fun logPendingStoreFailure(operation: String, count: Int, throwable: Throwable?) {
        // Guarded (sweeper/coordinator precedent): android.util.Log is a
        // stub under JVM tests, and a logging failure must never mask
        // the caller's control flow. Count-only — names are slug-derived.
        runCatching {
            if (throwable != null) {
                android.util.Log.w("DownloadStorage", "Pending-delete store $operation failed (count=$count)", throwable)
            } else {
                android.util.Log.w("DownloadStorage", "Pending-delete store $operation failed (count=$count)")
            }
        }
    }

    private const val MAX_PENDING_DELETE_BYTES = 256L * 1024L

    /** DB-07 sidecar cap — mirrors DownloadOrphanSweeper.MAX_METADATA_BYTES. */
    private const val MAX_METADATA_BYTES = 1L * 1024L * 1024L
}

/**
 * IMG-09: ISO-BMFF major brands that are actually images (HEIF/AVIF).
 * A generic `ftyp` check also accepted MP4/MOV video containers.
 */
private val HEIF_AVIF_MAJOR_BRANDS = setOf(
    "heic", "heix", "mif1", "msf1", "heim", "heis", "avif", "avis"
)

/** NET-06 image formats distinguished by [File.hasCompleteImageStructure]. */
internal enum class SniffedImageFormat { JPEG, PNG, GIF, WEBP, BMP, HEIF_AVIF, UNKNOWN }

/**
 * NET-06 (Slice A2) structural completeness check, pure Kotlin/JVM (no
 * android.graphics): a header-valid but mid-scan-truncated body (the
 * chunked/no-Content-Length case the bounds decode + declared-length
 * checks cannot see) must not count as a complete page. Reads only the
 * 12-byte head and the last 64 bytes (HEIF box headers via seeks) — the
 * scan/mdat payload is never loaded.
 *
 * Format rules:
 * - JPEG: ends with the EOI marker `FF D9` (last two bytes).
 * - PNG: ends with the 12-byte IEND chunk (length 0 + `IEND` + CRC AE426082).
 * - GIF: last byte is the `0x3B` trailer.
 * - WebP: RIFF size field (uint32 LE at offset 4) equals fileSize − 8.
 * - HEIF/AVIF: top-level ISO-BMFF box walk (8-byte headers, 64-bit
 *   largesize honoured, size-0 = to-EOF) must consume the file EXACTLY and
 *   include an `mdat` or `meta` box — a truncated final box or trailing
 *   partial header fails. Boxes are skipped by seek, never read into memory.
 * - BMP: magic-only (returns true) — BMP pages are not served by manga
 *   sources in practice and some writers leave `bfSize` unset; the magic +
 *   size-floor + bounds checks still apply upstream.
 * - UNKNOWN (no recognised magic): false.
 *
 * Deliberately separate from [hasImageMagic] (semantics unchanged for its
 * many read-path callers): this is the write-path gate only. A structurally
 * complete trailer over corrupt scan data can still pass — full decode per
 * page remains disproportionate; truncation (the realistic failure shape)
 * is what this closes.
 */
internal fun File.hasCompleteImageStructure(): Boolean = runCatching {
    if (!isFile) return false
    val size = length()
    if (size < 12L) return false
    java.io.RandomAccessFile(this, "r").use { raf ->
        val header = ByteArray(12)
        raf.readFully(header)
        fun asciiAt(i: Int, s: String): Boolean =
            s.indices.all { k -> header[i + k] == s[k].code.toByte() }
        val format = when {
            header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() -> SniffedImageFormat.JPEG
            header[0] == 0x89.toByte() && asciiAt(1, "PNG") -> SniffedImageFormat.PNG
            asciiAt(0, "GIF8") -> SniffedImageFormat.GIF
            asciiAt(0, "RIFF") && asciiAt(8, "WEBP") -> SniffedImageFormat.WEBP
            asciiAt(0, "BM") -> SniffedImageFormat.BMP
            asciiAt(4, "ftyp") && HEIF_AVIF_MAJOR_BRANDS.any { s ->
                s.indices.all { k -> header[8 + k] == s[k].code.toByte() }
            } -> SniffedImageFormat.HEIF_AVIF
            else -> SniffedImageFormat.UNKNOWN
        }
        when (format) {
            SniffedImageFormat.UNKNOWN -> false
            SniffedImageFormat.BMP -> true // magic-only, documented above
            SniffedImageFormat.HEIF_AVIF -> hasCompleteHeifBoxes(raf, size)
            SniffedImageFormat.WEBP -> {
                val riffSize = (header[4].toLong() and 0xFF) or
                    ((header[5].toLong() and 0xFF) shl 8) or
                    ((header[6].toLong() and 0xFF) shl 16) or
                    ((header[7].toLong() and 0xFF) shl 24)
                riffSize == size - 8L
            }
            else -> {
                // JPEG / PNG / GIF: trailer lives in the last 64 bytes.
                val tailLen = minOf(64L, size).toInt()
                val tail = ByteArray(tailLen)
                raf.seek(size - tailLen)
                raf.readFully(tail)
                when (format) {
                    SniffedImageFormat.JPEG ->
                        tailLen >= 2 &&
                            tail[tailLen - 2] == 0xFF.toByte() && tail[tailLen - 1] == 0xD9.toByte()
                    SniffedImageFormat.GIF -> tail[tailLen - 1] == 0x3B.toByte()
                    SniffedImageFormat.PNG -> tailLen >= PNG_IEND_TAIL.size && PNG_IEND_TAIL.indices.all { i ->
                        tail[tailLen - PNG_IEND_TAIL.size + i] == PNG_IEND_TAIL[i]
                    }
                    else -> false
                }
            }
        }
    }
}.getOrDefault(false)

/** NET-06: canonical PNG IEND chunk (length 0 + type + CRC), the file's last 12 bytes. */
private val PNG_IEND_TAIL = byteArrayOf(
    0, 0, 0, 0,
    'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(),
    0xAE.toByte(), 0x42.toByte(), 0x60.toByte(), 0x82.toByte()
)

/**
 * NET-06 HEIF/AVIF box walk: iterate top-level boxes by header+seek only.
 * Complete iff boxes consume the file exactly (no overrun, no partial
 * trailing header, sane sizes, bounded box count) and an `mdat` or `meta`
 * box was seen. Size-0 boxes extend to EOF (legal only as the last box,
 * which the exact-consumption check enforces).
 */
private fun hasCompleteHeifBoxes(raf: java.io.RandomAccessFile, fileSize: Long): Boolean {
    fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)
    fun u64be(b: ByteArray, off: Int): Long =
        (u32be(b, off) shl 32) or u32be(b, off + 4)

    var offset = 0L
    var boxes = 0
    var sawMdatOrMeta = false
    val header = ByteArray(16)
    while (offset < fileSize) {
        if (fileSize - offset < 8L || ++boxes > 64) return false
        raf.seek(offset)
        raf.readFully(header, 0, 8)
        val type = String(header, 4, 4, Charsets.US_ASCII)
        var boxSize = u32be(header, 0)
        var headerLen = 8L
        if (boxSize == 1L) {
            if (fileSize - offset < 16L) return false
            raf.readFully(header, 8, 8)
            boxSize = u64be(header, 8)
            headerLen = 16L
            if (boxSize < 0L) return false
        } else if (boxSize == 0L) {
            boxSize = fileSize - offset
        }
        if (boxSize < headerLen || boxSize > fileSize - offset) return false
        if (type == "mdat" || type == "meta") sawMdatOrMeta = true
        offset += boxSize
    }
    return offset == fileSize && sawMdatOrMeta
}

/**
 * Sniffs JPEG/PNG/GIF/BMP/WEBP/HEIF magic bytes. An HTML error page saved
 * as .jpg must never count as a downloaded page or a permanent cover.
 */
internal fun File.hasImageMagic(): Boolean = runCatching {
    // IMG-09: floor aligned with the 12-byte header read below (was 16).
    if (!isFile || length() < 12L) return false
    inputStream().use { inp ->
        val header = ByteArray(12)
        var read = 0
        while (read < header.size) {
            val n = inp.read(header, read, header.size - read)
            if (n < 0) break
            read += n
        }
        if (read < 4) return false
        val b = header
        fun asciiAt(i: Int, s: String): Boolean =
            read >= i + s.length && s.indices.all { k -> b[i + k] == s[k].code.toByte() }
        // JPEG FF D8 | PNG 89 50 | GIF 47 49 | BMP 42 4D
        (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) ||
            (b[0] == 0x89.toByte() && asciiAt(1, "PNG")) ||
            asciiAt(0, "GIF8") || asciiAt(0, "BM") ||
            // WEBP RIFF....WEBP | HEIF/AVIF ftyp with an image major brand
            // at offset 8 (IMG-09: bare ftyp also matches MP4/MOV).
            (asciiAt(0, "RIFF") && asciiAt(8, "WEBP")) ||
                (asciiAt(4, "ftyp") && HEIF_AVIF_MAJOR_BRANDS.any { asciiAt(8, it) })
    }
}.getOrDefault(false)
