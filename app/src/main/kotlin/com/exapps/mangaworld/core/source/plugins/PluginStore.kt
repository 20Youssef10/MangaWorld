package com.exapps.mangaworld.core.source.plugins

import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 2A local plugin store: staging → verify → immutable activation.
 *
 * Implements the [PluginStorage] pure-logic contract with real I/O:
 * - Candidates are written to `.staging`, fully verified (size → strict parse →
 *   JCS canonicalize → Ed25519 → compat gate → schema), smoke-tested, then moved
 *   to immutable `versions/<n>/`. Staging is never visible to the registry.
 * - Activation moves *pointers* ([PluginStorage.activate]) in the index; the
 *   previous verified version is retained for [rollback] (pointer restore, no copy).
 * - Same-version reinstall with different bytes is refused (immutability).
 * - [enforceFreshness] applies the trust-age gate to *downloaded* payloads only;
 *   APK-bundled pilots skip it (APK signature is their trust anchor).
 *
 * No Android APIs (java.io only) — JVM-testable with a temp dir + fake index.
 */
/** Lowercase hex SHA-256 (local mirror; the deleted ScriptPluginLoader helper). */
private fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

// @Singleton belongs on the class (it previously annotated the helper above,
// leaving PluginStore unscoped per injection site — one payloadLock per site).
@Singleton
class PluginStore @Inject constructor(
    private val index: PluginIndexStore,
    @com.exapps.mangaworld.core.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher
) {

    /**
     * Serializes every payload-directory mutation in-process (v9.3.0, audit B3).
     *
     * Quota eviction walked the version tree and deleted entries with no lock,
     * so a concurrent install could have its version dir removed between the
     * immutability check and the pointer activation — producing exactly the torn
     * directory that left a record claiming a payload that was not on disk.
     * Installs and evictions are rare and short; one mutex is the correct
     * trade-off (per-id keys would still race on the shared index rows).
     *
     * The lock lives in the companion (shared by every instance) so the
     * serialisation holds even for manually constructed stores (tests wire
     * loader/reconciler stores separately over one index); the @Singleton
     * class annotation above makes the production graph share one instance
     * as well. Never acquire it re-entrantly: no locked method calls another.
     */
    private companion object {
        val payloadLock = kotlinx.coroutines.sync.Mutex()

        /** Statuses rollback must never relabel or resurrect (D-8). */
        val SAFETY_STATUSES = setOf(PluginStatus.QUARANTINED, PluginStatus.REVOKED)
    }

    /** Outcome of an install attempt. Fail-closed: any gate refuses the candidate. */
    sealed interface InstallResult {
        data class Installed(val manifest: PluginManifest, val isUpdate: Boolean) : InstallResult
        data class Rejected(val reason: ManifestInvalidReason, val message: String) : InstallResult
    }

    /**
     * Verification only: signature → freshness → smoke, with no disk or index
     * writes. The sync engine verifies first, applies policy gates, then calls
     * [persistVerified] — a refused candidate never moves the active pointer.
     */
    fun verify(
        manifestBytes: ByteArray,
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        enforceFreshness: Boolean = true,
        smoke: (PluginManifest) -> Boolean = { true }
    ): ManifestResult {
        val parser = ManifestParser(trustedKeys = trustedKeys, host = host)
        val valid = when (val r = parser.parseAndVerify(manifestBytes)) {
            is ManifestResult.Valid -> r
            is ManifestResult.Invalid -> return r
        }
        if (enforceFreshness && !PluginTrust.isFresh(valid.manifest.issuedAt)) {
            return ManifestResult.Invalid(
                ManifestInvalidReason.SCHEMA_VIOLATION, "stale trust anchor issuedAt"
            )
        }
        if (!smoke(valid.manifest)) {
            return ManifestResult.Invalid(
                ManifestInvalidReason.SCHEMA_VIOLATION, "activation smoke failed"
            )
        }
        return valid
    }

    /**
     * Persists an already-verified payload: immutable version dir + transactional
     * pointer activation. Fails closed on version-byte conflicts.
     *
     * @param scriptBytes required for SCRIPT manifests (hash re-checked against
     *   the manifest pin — the bytes that execute are always the bytes the
     *   signature pinned); must be null for every other engine.
     * @param wasmBytes required for WASM manifests (Train A slice 2, freeze
     *   §3.3 site 2: same pin discipline over `source.wasm`); must be null for
     *   every other engine. Exactly one payload kind may be present, and it
     *   must match the manifest engine — enforced here at the store boundary.
     */
    suspend fun persistVerified(
        baseDir: File,
        id: String,
        manifest: PluginManifest,
        manifestBytes: ByteArray,
        origin: PluginOrigin,
        scriptBytes: ByteArray? = null,
        wasmBytes: ByteArray? = null
    ): InstallResult = withContext(io) {
        // v9.3.0 (audit B3): serialize against quota eviction so a version dir
        // cannot be deleted between the immutability check and pointer activation.
        payloadLock.withLock {
        var stagingForCleanup: File? = null
        try {
        // D-6: bind the path/index id to the verified manifest at the store
        // boundary. Every production lane pre-binds upstream (authorizeInstall,
        // install()-derived id), but a mislabeled asset or tampered filesDir
        // must not split index row X from a serving registration under Y.
        if (manifest.id.value != id) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION, "manifest id mismatch"
            )
        }
        if (manifest.engine == SourceEngine.SCRIPT) {
            if (scriptBytes == null) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "script payload missing"
                )
            }
            if (scriptBytes.size > com.exapps.mangaworld.core.source.scriptshared.ScriptContract.SCRIPT_MAX_BYTES) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "source.js exceeds byte cap"
                )
            }
            val expected = manifest.scriptSha256
            val actual = sha256Hex(scriptBytes)
            if (expected == null || !actual.equals(expected, ignoreCase = true)) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "script hash mismatch"
                )
            }
        } else if (scriptBytes != null) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION, "unexpected script payload"
            )
        }
        // Wasm payload-kind gate (Train A slice 2): mirror of the script block
        // above over `source.wasm` / `wasmSha256` / WASM_MAX_BYTES (freeze Q1).
        if (manifest.engine == SourceEngine.WASM) {
            if (wasmBytes == null) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "wasm payload missing"
                )
            }
            if (scriptBytes != null) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "unexpected script payload"
                )
            }
            if (wasmBytes.size > com.exapps.mangaworld.core.source.wasm.WasmContract.WASM_MAX_BYTES) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "source.wasm exceeds byte cap"
                )
            }
            val expected = manifest.wasmSha256
            val actual = sha256Hex(wasmBytes)
            if (expected == null || !actual.equals(expected, ignoreCase = true)) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "wasm hash mismatch"
                )
            }
        } else if (wasmBytes != null) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION, "unexpected wasm payload"
            )
        }
        val versionDir = File(PluginStorage.versionDir(baseDir.path, id, manifest.version))
        // Stage → move, ALWAYS. A present-but-incomplete version dir (torn
        // install, or eviction racing an install) previously fell through the
        // branch below with nothing written and then got its pointer activated —
        // leaving a record that claims a version whose payload is not on disk,
        // which is exactly the UNRESOLVED source the user could not recover
        // (audit B2/B3, and the enabler for B6's re-drive). v9.2.5: missing
        // bytes are repaired from the staged, hash-verified copy; D-2 extends
        // repair to present-but-differing payload bytes ONLY when the on-disk
        // manifest is byte-identical (or absent) — see the check below.
        val staging = File(PluginStorage.stagingDir(baseDir.path, id))
        stagingForCleanup = staging
        staging.mkdirs()
        val staged = File(staging, "plugin.json")
        staged.writeBytes(manifestBytes)
        if (scriptBytes != null) {
            File(staging, "source.js").writeBytes(scriptBytes)
        }
        if (wasmBytes != null) {
            File(staging, "source.wasm").writeBytes(wasmBytes)
        }
        if (versionDir.isDirectory) {
            // Immutable versions: same bytes = idempotent, different bytes = refuse.
            // D-10: comparisons are length-first + capped reads (sameBytesOnDisk),
            // never an unbounded readBytes() over a planted on-disk file.
            val existingManifest = File(versionDir, "plugin.json")
            val manifestPresent = existingManifest.isFile
            val manifestIdentical = manifestPresent && sameBytesOnDisk(
                existingManifest, manifestBytes, ManifestParser.MAX_MANIFEST_BYTES.toLong()
            )
            if (manifestPresent && !manifestIdentical) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "version immutable: bytes differ"
                )
            }
            // D-2 torn-dir repair: a present-but-differing payload (truncated
            // by a failed copyTo fallback or power loss) may be overwritten
            // ONLY when nothing signed contradicts the candidate on disk —
            // the existing manifest is byte-identical to the verified new
            // manifest, or absent (torn away; nothing contradicts it). The
            // candidate manifest is signature-verified and hash-pins the
            // script/wasm bytes, so the overwrite cannot smuggle unpinned
            // bytes. A present-and-differing manifest refused above.
            val payloadRepairAllowed = !manifestPresent || manifestIdentical
            if (scriptBytes != null) {
                val existingJs = File(versionDir, "source.js")
                // v9.2.5: a MISSING script is repairable (nothing contradicts
                // it); D-2 extends that to present-but-differing bytes under
                // the identical/absent-manifest condition above.
                if (existingJs.isFile &&
                    !sameBytesOnDisk(
                        existingJs, scriptBytes,
                        com.exapps.mangaworld.core.source.scriptshared.ScriptContract.SCRIPT_MAX_BYTES.toLong()
                    ) &&
                    !payloadRepairAllowed
                ) {
                    return@withLock InstallResult.Rejected(
                        ManifestInvalidReason.SCHEMA_VIOLATION, "version immutable: script bytes differ"
                    )
                }
            }
            if (wasmBytes != null) {
                val existingWasm = File(versionDir, "source.wasm")
                if (existingWasm.isFile &&
                    !sameBytesOnDisk(
                        existingWasm, wasmBytes,
                        com.exapps.mangaworld.core.source.wasm.WasmContract.WASM_MAX_BYTES.toLong()
                    ) &&
                    !payloadRepairAllowed
                ) {
                    return@withLock InstallResult.Rejected(
                        ManifestInvalidReason.SCHEMA_VIOLATION, "version immutable: wasm bytes differ"
                    )
                }
            }
        }
        // Partial/corrupt staging never becomes visible: move only complete files.
        // v9.3.0: a filesystem-level failure here (unwritable dir, full disk,
        // a path blocked by a file) used to throw out of persistVerified and
        // surface as an opaque sync abort. Fail closed with a typed rejection
        // instead, and clean up staging on every path.
        val written = runCatching {
            versionDir.mkdirs()
            moveInto(staged, File(versionDir, "plugin.json"))
            if (scriptBytes != null) {
                moveInto(File(staging, "source.js"), File(versionDir, "source.js"))
            }
            if (wasmBytes != null) {
                moveInto(File(staging, "source.wasm"), File(versionDir, "source.wasm"))
            }
        }
        runCatching { deleteRecursively(staging) }
        if (written.isFailure) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION,
                "payload write failed: ${written.exceptionOrNull()?.javaClass?.simpleName}"
            )
        }
        // D-3 durability commit point: fsync the landed payload files (and
        // the version directory, best-effort) BEFORE the index pointer moves,
        // so a power loss cannot persist the Room pointer ahead of the bytes
        // it names. Best-effort per file: a filesystem refusing sync must not
        // wedge installs (the read-back post-condition below still applies).
        syncLandedFiles(
            versionDir,
            listOfNotNull(
                "plugin.json",
                if (scriptBytes != null) "source.js" else null,
                if (wasmBytes != null) "source.wasm" else null
            )
        )
        // v9.3.0 (audit B2, hard invariant): the pointer is moved ONLY after the
        // bytes it names are verifiably on disk. A record claiming an active
        // version with no payload is the unrecoverable UNRESOLVED state, so the
        // post-condition is checked here rather than trusted to the move.
        // D-10: length-first + capped comparison, never unbounded readBytes().
        if (!sameBytesOnDisk(
                File(versionDir, "plugin.json"), manifestBytes,
                ManifestParser.MAX_MANIFEST_BYTES.toLong()
            )
        ) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION, "payload did not land"
            )
        }
        if (manifest.engine == SourceEngine.SCRIPT) {
            if (scriptBytes == null || !sameBytesOnDisk(
                    File(versionDir, "source.js"), scriptBytes,
                    com.exapps.mangaworld.core.source.scriptshared.ScriptContract.SCRIPT_MAX_BYTES.toLong()
                )
            ) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "script payload did not land"
                )
            }
        }
        if (manifest.engine == SourceEngine.WASM) {
            if (wasmBytes == null || !sameBytesOnDisk(
                    File(versionDir, "source.wasm"), wasmBytes,
                    com.exapps.mangaworld.core.source.wasm.WasmContract.WASM_MAX_BYTES.toLong()
                )
            ) {
                return@withLock InstallResult.Rejected(
                    ManifestInvalidReason.SCHEMA_VIOLATION, "wasm payload did not land"
                )
            }
        }
        val prev = index.get(id)
        // v9.5.6 (Test Lab 2026-11-06: hijala v2 -> v1): the bootstrap guard
        // reads the record OUTSIDE this lock (read-check-write race with a
        // concurrent boot sweep), so a bundled/older payload could still move
        // the pointer backwards. Enforce monotonicity atomically here: an
        // OLDER candidate never activates over a NEWER active pointer.
        // Rollback (explicit) uses rollback(), never persistVerified.
        if (prev?.activeVersion != null && manifest.version < prev.activeVersion) {
            return@withLock InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION,
                "older version ${manifest.version} than active ${prev.activeVersion}: refused"
            )
        }
        val next = PluginStorage.activate(
            PluginStorage.ActivationState(prev?.activeVersion, prev?.previousVersion),
            manifest.version
        )
        index.put(
            PluginIndexRecord(
                id = id,
                activeVersion = next.active,
                previousVersion = next.previous,
                origin = origin,
                status = PluginStatus.INSTALLED,
                manifestJson = manifestBytes.toString(Charsets.UTF_8)
            )
        )
        InstallResult.Installed(manifest, isUpdate = prev?.activeVersion != null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // D-5: the typed Rejected contract holds at this boundary — staged
            // writes, existing-file reads and the landed read-back used to
            // escape as raw IOExceptions (opaque caller failures). Every
            // persistVerified caller already switches on Rejected.
            InstallResult.Rejected(
                ManifestInvalidReason.SCHEMA_VIOLATION,
                "payload write failed: ${e.javaClass.simpleName}"
            )
        } finally {
            // D-5: staging cleanup on EVERY path (incl. immutability refusals,
            // which return before the move-path cleanup below could run).
            stagingForCleanup?.let { runCatching { deleteRecursively(it) } }
        }
        }
    }

    /**
     * Verifies and activates one manifest payload.
     *
     * @param baseDir root (`files/plugins` in prod, temp dir in tests).
     * @param manifestBytes raw `plugin.json` bytes (signature included).
     * @param origin trust tier of this payload.
     * @param trustedKeys keyId → raw public key (pinned + RC-merged by the caller).
     * @param host host capabilities for the compat gate.
     * @param enforceFreshness true for downloaded payloads (trust age vs issuedAt).
     * @param smoke post-verification activation smoke; false blocks activation.
     */
    suspend fun install(
        baseDir: File,
        manifestBytes: ByteArray,
        origin: PluginOrigin,
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        enforceFreshness: Boolean = true,
        smoke: (PluginManifest) -> Boolean = { true }
    ): InstallResult = withContext(io) {
        when (val v = verify(manifestBytes, trustedKeys, host, enforceFreshness, smoke)) {
            is ManifestResult.Invalid -> return@withContext InstallResult.Rejected(v.reason, v.message)
            is ManifestResult.Valid -> persistVerified(baseDir, v.manifest.id.value, v.manifest, manifestBytes, origin)
        }
    }

    /**
     * Pointer-only rollback to the previous verified version. No byte copying.
     *
     * D-8 guard (latent-API hardening; no production caller): refuses — returns
     * the current record unchanged — when there is no active/previous pointer
     * to roll between, or when the record is in a safety state
     * ([SAFETY_STATUSES]). The previous version's bytes are NOT re-verified
     * here (this signature carries no baseDir — adding one would break the
     * device-drill caller); callers must re-verify before serving.
     */
    suspend fun rollback(id: String): PluginIndexRecord? = withContext(io) {
        payloadLock.withLock {
            val current = index.get(id) ?: return@withLock null
            if (current.status in SAFETY_STATUSES ||
                current.activeVersion == null || current.previousVersion == null
            ) {
                return@withLock current
            }
            val next = PluginStorage.rollback(
                PluginStorage.ActivationState(current.activeVersion, current.previousVersion)
            )
            if (next == PluginStorage.ActivationState(current.activeVersion, current.previousVersion)) {
                return@withLock current
            }
            val updated = current.copy(
                activeVersion = next.active,
                previousVersion = next.previous,
                status = PluginStatus.INSTALLED,
                updatedAt = System.currentTimeMillis()
            )
            index.put(updated)
            updated
        }
    }

    /**
     * Status-only mutation under the same payload lock (v9.5.7, audit F1).
     * Callers that historically did get->put(copy(status)) outside any lock
     * can clobber a concurrent persistVerified pointer move. Route new
     * status flips here; null-safe (missing record is a no-op).
     */
    suspend fun withStatus(id: String, status: PluginStatus): PluginIndexRecord? =
        mutateRecord(id) { current ->
            current?.copy(status = status, updatedAt = System.currentTimeMillis())
        }

    /**
     * Locked read-modify-write for index rows (H-1): the ONLY sanctioned
     * status/pointer mutation path outside [persistVerified]/[rollback].
     *
     * [transform] runs under [payloadLock] against the freshest row (null
     * when absent — creation is the transform's explicit choice, e.g. the
     * INCOMPATIBLE marker). Returning null means "leave the row untouched
     * and write nothing" (guard refusals: safety states, version-scoped
     * revocation checks, condition flips). A non-null result is written
     * with its id forced to [id]. Returns the written row, or the current
     * row when the transform declined, or null when absent and declined.
     *
     * The lock makes get->mutate->put atomic against persist/evict/other
     * mutators, but it cannot make a caller-held snapshot fresh: conditional
     * checks belong INSIDE the transform (on [current]), never on a row read
     * before the call.
     */
    suspend fun mutateRecord(
        id: String,
        transform: (PluginIndexRecord?) -> PluginIndexRecord?
    ): PluginIndexRecord? = withContext(io) {
        payloadLock.withLock {
            val current = index.get(id)
            val updated = transform(current) ?: return@withLock current
            val toPut = if (updated.id == id) updated else updated.copy(id = id)
            index.put(toPut)
            toPut
        }
    }

    /**
     * Locked wholesale restore of a caller-snapshotted row (smoke-failure
     * undo in the sync/approve lanes). The snapshot is written exactly as
     * given; callers must serialise against competing sync lanes (the
     * PluginSyncEngine sync mutex) so the snapshot cannot be stale — the
     * payload lock alone cannot promise that.
     */
    suspend fun restoreRecord(record: PluginIndexRecord): PluginIndexRecord? =
        mutateRecord(record.id) { record }

    /** Locked index-row removal (counterpart of [restoreRecord] undo paths). */
    suspend fun removeRecord(id: String): Boolean = withContext(io) {
        payloadLock.withLock {
            index.remove(id)
        }
    }

    /**
     * Quota enforcement over on-disk versions. Active/previous pointers are never
     * evicted — over-budget then stays over-budget and is reported.
     */
    suspend fun evictIfOverBudget(
        baseDir: File,
        budgetBytes: Long
    ): PluginStorage.EvictionPlan = withContext(io) {
        // v9.3.0 (audit B3): same lock as persistVerified.
        payloadLock.withLock {
        val records = index.getAll()
        val active = records.mapNotNull { r -> r.activeVersion?.let { SourceId(r.id) to it } }.toMap()
        val previous = records.mapNotNull { r -> r.previousVersion?.let { SourceId(r.id) to it } }.toMap()
        val stored = baseDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            .orEmpty()
            .flatMap { idDir ->
                File(idDir, "versions").listFiles()?.filter { it.isDirectory }.orEmpty()
                    .mapNotNull { vDir ->
                        val version = vDir.name.toIntOrNull() ?: return@mapNotNull null
                        // D-7: toIntOrNull accepts negatives; a "-1" dir used to
                        // reach versionDir's require() and abort the whole
                        // eviction. Malformed names are simply not counted.
                        if (version < 1) return@mapNotNull null
                        val bytes = vDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        PluginStorage.StoredVersion(SourceId(idDir.name), version, bytes)
                    }
            }
        // D-7: crash residue under <id>/.staging is never serving and, under
        // this lock, never a live install — sweep it so leaked staging bytes
        // cannot bypass quota accounting over versions/ forever.
        baseDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.forEach { runCatching { deleteRecursively(File(it, ".staging")) } }
        val plan = PluginStorage.selectEvictable(stored, active, previous, budgetBytes)
        // D-7: a malformed planted dir (unsafe id reaching versionDir) or a
        // failed delete must neither abort the loop nor be reported evicted.
        val deleted = plan.evict.filter { v ->
            val dir = runCatching {
                File(PluginStorage.versionDir(baseDir.path, v.id.value, v.version))
            }.getOrNull() ?: return@filter false
            runCatching { deleteRecursively(dir) }
            !dir.exists()
        }
        if (deleted.size == plan.evict.size) {
            plan
        } else {
            plan.copy(evict = deleted, stillOverBudget = true)
        }
        }
    }

    private fun deleteRecursively(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach { deleteRecursively(it) }
        file.delete()
    }

    /**
     * Bounded on-disk comparison (D-10): length must match [expected] exactly
     * before any read happens, and the read streams through [CappedBytes] at
     * [capBytes] — a planted oversize file is refused without being buffered.
     * False covers missing, unreadable, grown-mid-read and differing alike;
     * every caller treats false as fail-closed (refuse / did-not-land).
     */
    private fun sameBytesOnDisk(file: File, expected: ByteArray, capBytes: Long): Boolean {
        if (!file.isFile) return false
        if (file.length() != expected.size.toLong()) return false
        val actual = runCatching {
            file.inputStream().use { CappedBytes.read(it, capBytes) }
        }.getOrNull() ?: return false
        return actual.contentEquals(expected)
    }

    /**
     * Best-effort durability sync of just-landed files plus their directory
     * (D-3 commit point, before the pointer moves). Per-file failures are
     * swallowed: the landed read-back post-condition is the correctness gate,
     * and a filesystem refusing sync (emulated/virtual storage) must not
     * wedge installs. Directory sync via FileChannel is a no-op where the
     * platform refuses to open directories.
     */
    private fun syncLandedFiles(dir: File, names: List<String>) {
        for (name in names) {
            val file = File(dir, name)
            if (!file.isFile) continue
            runCatching {
                java.io.RandomAccessFile(file, "rw").use { it.fd.sync() }
            }
        }
        runCatching {
            java.nio.channels.FileChannel
                .open(dir.toPath(), java.nio.file.StandardOpenOption.READ)
                .use { it.force(true) }
        }
    }

    /**
     * Rename-if-possible, else streamed copy + delete. The copy fallback CAN
     * leave a truncated target on disk-full/process death; the next install
     * repairs it under the identical/absent-manifest rule (D-2).
     */
    private fun moveInto(from: File, to: File) {
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }
}
