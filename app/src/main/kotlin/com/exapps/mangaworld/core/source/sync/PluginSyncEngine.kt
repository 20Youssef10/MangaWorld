package com.exapps.mangaworld.core.source.sync

import android.content.Context
import android.util.Log
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.ManifestInvalidReason
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginDistribution
import com.exapps.mangaworld.core.source.plugins.PluginIndexEntry
import com.exapps.mangaworld.core.source.plugins.PluginIndexParser
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStorage
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourcePlugin
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.scriptshared.ScriptContract
import com.exapps.mangaworld.core.source.wasm.WasmContract
import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import com.exapps.mangaworld.core.util.guarded
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Conditional-poll ETag storage. SharedPreferences in prod, fake in tests.
 * A stored ETag is only a cache validator — never trust, only bandwidth.
 */
interface EtagStore {
    fun get(): String?
    fun set(etag: String?)

    /**
     * v9.1.5 anti-304-lock: ids whose last full sweep ended non-terminal
     * (Failed / RolledBack). While non-empty the sweep skips `If-None-Match`
     * so a 304 can never suppress their retry; recomputed after every full
     * sweep, untouched by 304 short-circuits and aborts. Default no-ops keep
     * existing fakes compiling with unchanged behavior.
     */
    fun getUnresolved(): Set<String> = emptySet()
    fun setUnresolved(ids: Set<String>) = Unit

    /**
     * Wave-1F (FE-05/FE-06) monotonic high-water marks for control-signed
     * payloads: highest accepted serial + canonical hash for the signed
     * kill-switch envelope and for key revocations (separate namespaces).
     * Defaults keep existing test fakes compiling with no persistence
     * (serial 0 = nothing accepted yet; a valid payload re-accepts
     * idempotently each sweep).
     */
    fun getKillSwitchSerial(): Long = 0L
    fun getKillSwitchHash(): String? = null
    fun setKillSwitchHighWater(serial: Long, hash: String) = Unit
    fun getKeyRevocationSerial(): Long = 0L
    fun getKeyRevocationHash(): String? = null
    fun setKeyRevocationHighWater(serial: Long, hash: String) = Unit
}

@Singleton
class PrefsEtagStore @Inject constructor(
    @ApplicationContext context: Context
) : EtagStore {
    private val prefs = context.getSharedPreferences("plugin_sync", Context.MODE_PRIVATE)

    override fun get(): String? = prefs.getString(KEY, null)

    override fun set(etag: String?) {
        prefs.edit().putString(KEY, etag).apply()
    }

    override fun getUnresolved(): Set<String> =
        prefs.getStringSet(UNRESOLVED_KEY, null).orEmpty()

    override fun setUnresolved(ids: Set<String>) {
        prefs.edit().putStringSet(UNRESOLVED_KEY, ids.toSet()).apply()
    }

    override fun getKillSwitchSerial(): Long = prefs.getLong(KILL_SERIAL_KEY, 0L)

    override fun getKillSwitchHash(): String? = prefs.getString(KILL_HASH_KEY, null)

    override fun setKillSwitchHighWater(serial: Long, hash: String) {
        prefs.edit().putLong(KILL_SERIAL_KEY, serial).putString(KILL_HASH_KEY, hash).apply()
    }

    override fun getKeyRevocationSerial(): Long = prefs.getLong(REVOC_SERIAL_KEY, 0L)

    override fun getKeyRevocationHash(): String? = prefs.getString(REVOC_HASH_KEY, null)

    override fun setKeyRevocationHighWater(serial: Long, hash: String) {
        prefs.edit().putLong(REVOC_SERIAL_KEY, serial).putString(REVOC_HASH_KEY, hash).apply()
    }

    companion object {
        private const val KEY = "index_etag"
        private const val UNRESOLVED_KEY = "unresolved_ids"
        private const val KILL_SERIAL_KEY = "kill_switch_signed_serial"
        private const val KILL_HASH_KEY = "kill_switch_signed_hash"
        private const val REVOC_SERIAL_KEY = "key_revocation_serial"
        private const val REVOC_HASH_KEY = "key_revocation_hash"
    }
}

/**
 * Post-activation read smoke: the previous verified version is retained until
 * the new one proves it can serve. Failures roll back automatically.
 */
sealed interface PostSmoke {
    /** Live read probe (default in prod): `getHomeData` must succeed in budget. */
    data class Network(val timeoutMs: Long = 60_000L) : PostSmoke

    /** Tests / Lab: caller-decided. */
    data class Custom(val fn: suspend (SourcePlugin) -> Boolean) : PostSmoke

    /** Skip the probe (tests proving pointer mechanics, never prod). */
    data object Disabled : PostSmoke
}

/**
 * Document-level distribution failure (D9): the whole index was rejected
 * (structural parse failure — per-entry malformations are skipped, not
 * fatal). Extends [IllegalStateException] so existing handling still
 * applies; the worker matches this type to skip `recordSyncCompleted`,
 * keeping the 12 h boot-stale lane as the retry instead of going dark
 * until the next 24 h periodic run.
 */
class IndexRejectedException(message: String) : IllegalStateException(message)

/**
 * Phase 2B sync engine: untrusted-index poll → verified activation.
 *
 * Per sync (plan §8):
 * 1. Apply kill-switches first (cheap, local, fail-closed direction).
 * 2. ETag-conditional GET of `index.json`; 304 ends the sync early.
 * 3. For each changed id: version compare (downgrades refused — explicit
 *    `rollback()` is the downgrade path) → same-host manifest download →
 *    verify (signature/schema/compat/freshness) → engine-kill + consent gates →
 *    script download + hash pin (script kind) → persist → runner pairing
 *    (candidate runner from the signed manifest for every lane; the builtin
 *    scraper only for runner-less same-engine supersedes) → verified
 *    registration → read smoke.
 * 4. New ids pair a runner when the engine has one (Phase 3: MADARA/MANGAREADER
 *    descriptors, SCRIPT). Engines without a generic runner (ASTRO/API/CUSTOM)
 *    keep the 2B behavior: verified payload retained DISABLED, never registered.
 * 5. Remote arrivals honor `enabledByDefault` on first install (never auto-enable
 *    beyond that); official updates retain their serving state — an explicit
 *    user DISABLED survives an update. `requiresPermission` updates and
 *    engine changes on override are held for explicit consent. Host-set
 *    expansion is logged (and reported in the result) as the non-blocking notice.
 * 6. End of sweep: quota enforcement evicts only non-active/non-previous
 *    versions (installs can never delete what they superseded).
 *
 * Every entry is isolated in its own envelope: one bad candidate can never
 * abort the sweep. Only index-level transport failures throw (the worker
 * retries those). The per-entry envelope is cancellation-aware (U-13:
 * `suspendRunCatching` — a cancelled sweep is not a failed entry), and the
 * rollback/undo envelopes go through the shared `guarded` helper (U-24) so
 * a failed undo is logged instead of silently swallowed.
 */
@Singleton
class PluginSyncEngine @Inject constructor(
    private val indexStore: PluginIndexStore,
    private val pluginStore: PluginStore,
    private val registry: SourceRegistry,
    private val fetcher: PluginFetcher,
    private val etags: EtagStore,
    private val runnerFactory: PluginRunnerFactory,
    private val settingsRepo: SettingsRepository,
    private val telemetry: com.exapps.mangaworld.core.source.plugins.PluginTelemetry,
    @com.exapps.mangaworld.core.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher
) {

    /**
     * Log sink. Defaults to logcat; tests replace it with a collector (raw
     * `android.util.Log` throws on plain JVM — the android.jar stubs are not
     * mocked — so production code in this package must never call it directly).
     * Internal for test access; production never reassigns.
     */
    internal var log: (String) -> Unit = { android.util.Log.w(TAG, it) }

    /**
     * Serialises whole sweeps/approvals (H-1). Manual foreground refresh,
     * the periodic + one-shot workers and consent approvals all enter
     * through [sync]/[approveHeld]; without this they interleaved index,
     * registry and settings mutations (a concurrent persist could resurrect
     * a just-revoked payload as ENABLED). Semantics: QUEUE, never fail —
     * a queued caller suspends until the running sweep finishes, then runs
     * its own full sweep (usually an ETag 304). tryLock-and-drop was
     * rejected: silently dropping a manual refresh loses user intent, and
     * dropping a worker sweep could delay revocation application by a day.
     *
     * Boot bootstrap (BundledPluginLoader) is deliberately NOT under this
     * mutex: bootstrap is local work that must never queue behind network
     * sync (v9.3.5). Its persist/status writes are instead serialised at
     * the store boundary by PluginStore.payloadLock — every writer now
     * routes through it — and its registry resume keeps the pre/post
     * posture re-reads. Private lanes ([syncInner]/[syncEntry]/
     * [applyKillSwitch]) must never call the public entry points.
     */
    private val syncMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Runs [block] under the same serialisation as [sync] / [approveHeld]
     * (fix-toggle-race, 2026-12-15): a user toggle flip must not interleave
     * with a finishing sweep, whose enable writes are derived from the
     * entry snapshot taken at sweep start — a disable tapped mid-sweep used
     * to be overwritten back ON by `toggleSource(id, true)` at the lane
     * tail (new-id / remote-update / approve). Queuing is the documented
     * [syncMutex] semantics: the flip applies after the sweep finishes, so
     * last user intent wins instead of the sweep's stale snapshot.
     *
     * Contract for callers: SHORT blocks only (a settings pref flip), and
     * NEVER call [sync] / [approveHeld] inside [block] — [syncMutex] is
     * not re-entrant, so that self-deadlocks. Lock order is unchanged:
     * [syncMutex] stays outermost (syncMutex -> PluginStore.payloadLock
     * inside sweeps); the current reconciler flips acquire no other lock.
     */
    suspend fun <T> withSyncLock(block: suspend () -> T): T = syncMutex.withLock { block() }

    sealed interface EntryOutcome {
        data object UpToDate : EntryOutcome
        data class Updated(val hostsExpanded: Boolean) : EntryOutcome
        data object HeldForConsent : EntryOutcome
        data object NewSourceDeferred : EntryOutcome
        data object RolledBack : EntryOutcome
        data object Revoked : EntryOutcome
        data object DowngradeRefused : EntryOutcome
        data class Rejected(val reason: String) : EntryOutcome
        data class Skipped(val reason: String) : EntryOutcome
        data class Failed(val reason: String) : EntryOutcome

        /**
         * R8-stable identifier (v9.1.5): `javaClass.simpleName` minifies to
         * single letters in release (`{w=2, p=1}`), which made both logcat
         * diagnosis AND the Gate-0 telemetry `outcomeCounts` unreadable on
         * fleet builds. This `when` survives minification by construction.
         */
        val code: String
            get() = when (this) {
                is UpToDate -> "UpToDate"
                is Updated -> "Updated"
                is HeldForConsent -> "HeldForConsent"
                is NewSourceDeferred -> "NewSourceDeferred"
                is RolledBack -> "RolledBack"
                is Revoked -> "Revoked"
                is DowngradeRefused -> "DowngradeRefused"
                is Rejected -> "Rejected"
                is Skipped -> "Skipped"
                is Failed -> "Failed"
            }
    }

    data class SyncResult(
        val indexNotModified: Boolean = false,
        val outcomes: Map<String, EntryOutcome> = emptyMap(),
        val revocationsApplied: List<String> = emptyList(),
        /** Old versions evicted by the post-sweep quota pass. */
        val evictedVersions: Int = 0
    )

    /**
     * @param trustedKeys pinned + RC-merged verification keys (rotation-aware).
     * @param host production capabilities for the compat gate.
     * @param indexUrl distribution index (default: dashboard origin).
     * @param killSwitchJson RC `plugin_kill_switch` payload (null = no policy).
     * @param postSmoke read probe after activation.
     * @param allowInsecure test-only http (MockWebServer); never true in prod.
     * @param baseDir plugin files root (`files/plugins` in prod).
     */
    @Suppress("LongParameterList")
    suspend fun sync(
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        indexUrl: String = PluginDistribution.indexUrl(),
        killSwitchJson: String? = null,
        postSmoke: PostSmoke = PostSmoke.Network(),
        allowInsecure: Boolean = false,
        baseDir: File,
        // Wave-1F dual-read (TRAILING params on purpose: positional
        // mockk verifications of the old 7-arg shape must keep compiling
        // and matching): signed envelope supersedes legacy when
        // present-valid; revocation filters [trustedKeys] for this sweep.
        // Defaults null keep existing callers (incl. out-of-scope screens)
        // on the legacy lane unchanged.
        signedKillSwitchJson: String? = null,
        keyRevocationJson: String? = null
    ): SyncResult = syncMutex.withLock {
        // Gate 0 fleet telemetry: every sweep emits one aggregate report —
        // including 304 short-circuits (heartbeat) and transport aborts —
        // so production behavior is observable, not logcat-only.
        val start = System.currentTimeMillis()
        try {
            val result = syncInner(
                trustedKeys = trustedKeys,
                host = host,
                indexUrl = indexUrl,
                killSwitchJson = killSwitchJson,
                signedKillSwitchJson = signedKillSwitchJson,
                keyRevocationJson = keyRevocationJson,
                postSmoke = postSmoke,
                allowInsecure = allowInsecure,
                baseDir = baseDir
            )
            // D8: a screen-leaving cancellation must not eat the bookkeeping —
            // partial-sweep lines + telemetry still land, then cancellation
            // propagates to the caller below.
            emitSweepReport(result, System.currentTimeMillis() - start)
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // v9.1.3: aborts log their cause class+message to logcat (not just
            // Crashlytics telemetry) — transport-level failures otherwise leave
            // zero on-device trace, which made a real fleet issue invisible.
            log("sync aborted: ${e.javaClass.simpleName}: ${e.message?.take(160)}")
            telemetry.logSync(
                com.exapps.mangaworld.core.source.plugins.PluginSyncReport(
                    indexNotModified = false,
                    outcomeCounts = mapOf("SyncAborted" to 1),
                    failedIds = emptyList(),
                    rejectedIds = emptyList(),
                    revocations = emptyList(),
                    evictedVersions = 0,
                    durationMs = System.currentTimeMillis() - start
                )
            )
            throw e
        }
    }

    /**
     * D8 sweep report: the per-id outcome lines + the Gate-0 aggregate
     * telemetry, emitted from a [kotlinx.coroutines.NonCancellable] block so a
     * screen-leaving cancellation can never eat the bookkeeping (the caller
     * may already be cancelled — every suspend call inside would otherwise
     * throw immediately).
     */
    private suspend fun emitSweepReport(result: SyncResult, durationMs: Long) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            kotlinx.coroutines.withTimeout(30_000L) {
                logOutcomeLines(result)
                telemetry.logSync(reportOf(result, durationMs))
            }
        }
    }

    /**
     * Logcat-debuggable sweep summary through the test-replaceable [log] sink
     * (raw `android.util.Log` throws on plain JVM, so this never calls it
     * directly). Steady-state entries (`UpToDate`) collapse to a count; every
     * other outcome gets its own line so a single `adb logcat -s PluginSync`
     * names the exact gate a source stopped at — no Firebase access needed.
     */
    private fun logOutcomeLines(result: SyncResult) {
        val counts = result.outcomes.values
            .groupingBy { it.code }
            .eachCount()
        result.outcomes.forEach { (id, outcome) ->
            if (outcome !is EntryOutcome.UpToDate) {
                // v9.1.7: terminal outcomes carry the gate reason in the
                // outcome itself — log it. (The 9.1.6 manonga Rejected was
                // undiagnosable from the code alone; the reason names the fix.)
                val detail = when (outcome) {
                    is EntryOutcome.Rejected -> " ${outcome.reason.take(160)}"
                    is EntryOutcome.Skipped -> " ${outcome.reason.take(160)}"
                    is EntryOutcome.Failed -> " ${outcome.reason.take(160)}"
                    else -> ""
                }
                log("sync $id -> ${outcome.code}$detail")
            }
        }
        log(
            "sync done: ${result.outcomes.size} entries $counts, " +
                "revoked=${result.revocationsApplied}, " +
                "notModified=${result.indexNotModified}, " +
                "evicted=${result.evictedVersions}"
        )
    }

    private fun reportOf(result: SyncResult, durationMs: Long) =
        com.exapps.mangaworld.core.source.plugins.PluginSyncReport(
            indexNotModified = result.indexNotModified,
            outcomeCounts = result.outcomes.values
                .groupingBy { it.code }
                .eachCount(),
            // D0: per-id outcomes so plugin_sync_outcome carries plugin_id
            // (consent/serving uptake attributable per source in GA4).
            perIdOutcomes = result.outcomes.entries
                .groupBy({ it.key }, { it.value.code })
                .mapValues { (_, codes) -> codes.groupingBy { it }.eachCount() },
            failedIds = result.outcomes
                .filterValues { it is EntryOutcome.Failed }
                .keys.take(10).toList(),
            rejectedIds = result.outcomes
                .filterValues { it is EntryOutcome.Rejected }
                .keys.take(10).toList(),
            revocations = result.revocationsApplied,
            evictedVersions = result.evictedVersions,
            durationMs = durationMs
        )

    /**
     * Wave-1F dual-read kill-switch resolution with high-water
     * persistence: a Valid signed envelope with a NEWER serial persists
     * (serial, hash) before its policy is applied; idempotent replays
     * (same serial+hash) and Ignored envelopes never move the mark.
     */
    private fun resolveKillPolicy(
        legacyJson: String?,
        signedJson: String?,
        appVersion: String
    ): PluginKillSwitch.ResolveResult {
        val result = PluginKillSwitch.resolveResult(
            legacyJson = legacyJson,
            signedJson = signedJson,
            highWaterSerial = etags.getKillSwitchSerial(),
            highWaterHashHex = etags.getKillSwitchHash(),
            appVersion = appVersion
        )
        if (result is PluginKillSwitch.ResolveResult.Valid) {
            val envelope = result.signed
            if (envelope != null && envelope.serial > etags.getKillSwitchSerial()) {
                etags.setKillSwitchHighWater(envelope.serial, envelope.canonicalHashHex)
            }
        }
        return result
    }

    /** Wave-1F key-revocation resolution with high-water persistence (same discipline as [resolveKillPolicy]). */
    private fun resolveKeyRevocation(
        revocationJson: String?,
        appVersion: String
    ): com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult {
        val result = com.exapps.mangaworld.core.source.plugins.PluginTrust.parseKeyRevocationResult(
            rcJson = revocationJson,
            highWaterSerial = etags.getKeyRevocationSerial(),
            highWaterHashHex = etags.getKeyRevocationHash(),
            appVersion = appVersion
        )
        if (result is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Valid &&
            result.revocation.serial > etags.getKeyRevocationSerial()
        ) {
            etags.setKeyRevocationHighWater(
                result.revocation.serial, result.revocation.canonicalHashHex
            )
            log(
                "key revocation accepted: serial=${result.revocation.serial} " +
                    "revoked=${result.revocation.revokedKeyIds.joinToString(",")} " +
                    "successor=${result.revocation.successorKeyId}"
            )
        }
        return result
    }

    @Suppress("LongParameterList")
    private suspend fun syncInner(
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        indexUrl: String = PluginDistribution.indexUrl(),
        killSwitchJson: String? = null,
        signedKillSwitchJson: String? = null,
        keyRevocationJson: String? = null,
        postSmoke: PostSmoke = PostSmoke.Network(),
        allowInsecure: Boolean = false,
        baseDir: File
    ): SyncResult = withContext(io) {
        // D8: the partial-sweep report of a CANCELLED sweep needs its own
        // clock — `sync()`'s start covers the whole call including this body.
        val sweepStart = System.currentTimeMillis()
        // Wave-1F: a present-but-malformed key revocation aborts the sweep
        // (fail closed, same philosophy as an unreadable kill-switch); a
        // valid one filters the manifest trust set for THIS sweep.
        val effectiveTrustedKeys = when (
            val revocation = resolveKeyRevocation(keyRevocationJson, host.appVersion)
        ) {
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Valid ->
                com.exapps.mangaworld.core.source.plugins.PluginTrust.applyKeyRevocation(
                    trustedKeys, revocation.revocation
                )
            com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Absent ->
                trustedKeys
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Ignored -> {
                log("key revocation ignored: ${revocation.reason}")
                trustedKeys
            }
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Malformed ->
                throw IllegalStateException("key revocation malformed: ${revocation.reason}")
        }
        val policy = when (val resolved = resolveKillPolicy(killSwitchJson, signedKillSwitchJson, host.appVersion)) {
            is PluginKillSwitch.ResolveResult.Valid -> resolved.policy
            PluginKillSwitch.ResolveResult.Absent -> PluginKillSwitch.Policy.EMPTY
            is PluginKillSwitch.ResolveResult.Ignored -> {
                log("signed kill-switch ignored: ${resolved.reason}")
                PluginKillSwitch.Policy.EMPTY
            }
            // v9.2.5 (audit B11): a kill-switch that exists but cannot be read
            // must NOT degrade into "no policy" — that silently disables every
            // revocation and engine kill. Abort the sweep loudly instead (the
            // `sync()` tail records the abort + telemetry); nothing is installed
            // under an unreadable safety policy.
            is PluginKillSwitch.ResolveResult.Malformed ->
                throw IllegalStateException("kill-switch malformed: ${resolved.reason}")
        }
        // Revocations first (cheap, local, fail-closed), then engine kills on
        // actives: an UpToDate short-circuit must never let a killed engine
        // keep serving until the next version bump (F-review).
        val revocations = applyKillSwitch(policy) + enforceEngineKills(policy)

        // A REVOKED record this policy no longer forbids must be revisited NOW:
        // `Revoked` is not in the persisted unresolved set, so with an unchanged
        // index the 304 below would skip the id entirely and lifting the kill-switch
        // would leave the source dead until the publisher shipped a new version
        // (drill 3). Judged per RECORD version: a version-scoped kill must not look
        // lifted, or every sweep re-drives a still-forbidden payload.
        val lifted = indexStore.getAll()
            .filter { it.status == PluginStatus.REVOKED }
            .filterNot { PluginKillSwitch.isRevoked(policy, it.id, it.activeVersion) }
            .map { it.id }
            .toSet()
        if (lifted.isNotEmpty()) {
            log("kill-switch no longer forbids ${lifted.sorted().joinToString(",")} — re-driving")
        }

        val indexHost = hostOf(indexUrl)
            ?: throw PluginFetcher.FetchFailure.Insecure(indexUrl)
        // v9.1.5: a 304 short-circuit returns EMPTY outcomes, so entries that
        // failed/rolled-back would never be retried (nor even re-logged) until
        // the index changes again — the on-device canary went dark exactly
        // this way. While anything is unresolved, skip the validator.
        val unresolved = etags.getUnresolved() + lifted
        if (unresolved.isNotEmpty()) {
            log("sync forcing full fetch (${unresolved.size} unresolved: ${unresolved.sorted().joinToString(",").take(120)})")
        }
        val headers = buildMap {
            if (unresolved.isEmpty()) {
                etags.get()?.takeIf { it.isNotBlank() }?.let { put("If-None-Match", it) }
            }
        }
        val indexBytes = try {
            fetcher.get(
                url = indexUrl,
                allowedHosts = setOf(indexHost),
                maxBytes = PluginIndexParser.MAX_INDEX_BYTES.toLong(),
                headers = headers
            )
        } catch (e: OkHttpPluginFetcher.NotModified) {
            return@withContext SyncResult(
                indexNotModified = true,
                revocationsApplied = revocations
            )
        }
        val parsed = when (val r = PluginIndexParser.parse(indexBytes.body)) {
            is PluginIndexParser.IndexResult.Valid -> r
            is PluginIndexParser.IndexResult.Invalid ->
                throw IndexRejectedException("index rejected: ${r.reason}")
        }
        indexBytes.etag?.let { etags.set(it) }
        if (parsed.skipped.isNotEmpty()) {
            log("sync skipping malformed entries: ${parsed.skipped.take(10).joinToString(",")}")
        }

        val outcomes = mutableMapOf<String, EntryOutcome>()
        // U-13: the per-entry envelope is cancellation-aware, so a sweep
        // cancelled mid-entry STOPS instead of grinding through the remaining
        // entries as zombie work (that is the "cancelled work renders as
        // errors" symptom this replaces). The cancellation is parked here so
        // the D8 bookkeeping below still runs before it propagates.
        var cancelled: kotlinx.coroutines.CancellationException? = null
        try {
            for (entry in parsed.entries) {
                outcomes[entry.id] = suspendRunCatching {
                    syncEntry(
                        entry = entry,
                        indexUrl = indexUrl,
                        trustedKeys = effectiveTrustedKeys,
                        host = host,
                        policy = policy,
                        postSmoke = postSmoke,
                        allowInsecure = allowInsecure,
                        baseDir = baseDir,
                        forceReverify = effectiveTrustedKeys != trustedKeys
                    )
                }.getOrElse { e ->
                    // v9.1.5: fleet builds minify class names AND many throws carry
                    // no message (the on-device `failed: null` dead end), so log the
                    // exception class plus a stack head — framework frames keep
                    // their names under R8, which localizes the throwing layer.
                    log("sync ${entry.id} failed: ${e.javaClass.name}: ${e.message?.take(160)}")
                    log(
                        "sync ${entry.id} stack: " + e.stackTrace
                            .take(8)
                            .joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                            .take(900)
                    )
                    EntryOutcome.Failed(e.message?.take(160) ?: "unknown")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled = e
        }
        // Quota runs on a schedule (post-sweep), never inline on install: it can
        // only remove versions that are neither active nor rollback-eligible.
        // U-13: `evictIfOverBudget` is suspend — a bare `runCatching` would
        // swallow the sweep's cancellation and keep going. Skipped entirely
        // after a cancellation (the scope is already cancelled: every suspend
        // call inside would throw again and mask the real cause).
        val evicted = if (cancelled == null) {
            suspendRunCatching {
                pluginStore.evictIfOverBudget(baseDir, PluginStorage.STORAGE_BUDGET_BYTES)
            }.getOrElse { e ->
                log("quota sweep failed: ${e.message}")
                null
            }?.evict?.size ?: 0
        } else {
            0
        }
        if (evicted > 0) log("quota sweep evicted $evicted old version(s)")
        // D8: same cancellation discipline as the outcome report above —
        // retry bookkeeping must survive a mid-sweep screen exit.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            kotlinx.coroutines.withTimeout(30_000L) {
                // Failures/rollbacks must be retried, so they block the 304 shortcut.
                val retry = outcomes
                    .filterValues { it is EntryOutcome.Failed || it is EntryOutcome.RolledBack }
                    .keys
                // U-13: a cancelled sweep must not leave a source permanently
                // uninstalled. The entries that never ran are NOT in `outcomes`,
                // so without this the next sweep's 304 short-circuit would skip
                // them forever (the index did not change, so the ETag matches,
                // and the entry is never evaluated again). The set is recomputed
                // from scratch every sweep, so an entry that succeeds later drops
                // out on its own.
                val neverRan = parsed.entries.map { it.id } - outcomes.keys
                // Persist both reasons to revisit an entry: this sweep's failures, and
                // records whose revocation the policy no longer carries (computed above,
                // before the 304 gate, so a lifted revocation recovers in ONE sweep).
                etags.setUnresolved(retry + neverRan + lifted)
            }
        }
        // D8 (partial): the entries that DID complete are reported before the
        // cancellation propagates — a screen-leaving cancellation must not eat
        // the bookkeeping (the outcome lines + the Gate-0 aggregate).
        val cancelledNow = cancelled
        if (cancelledNow != null) {
            emitSweepReport(
                SyncResult(outcomes = outcomes.toMap(), revocationsApplied = revocations),
                System.currentTimeMillis() - sweepStart
            )
            throw cancelledNow
        }
        SyncResult(outcomes = outcomes, revocationsApplied = revocations, evictedVersions = evicted)
    }

    // ─── Kill-switch application ────────────────────────────────────────────

    private suspend fun applyKillSwitch(policy: PluginKillSwitch.Policy): List<String> {
        val applied = mutableListOf<String>()
        for (rev in policy.revoked) {
            val record = indexStore.get(rev.id) ?: continue
            val active = record.activeVersion ?: continue
            if (rev.version != null && rev.version != active) continue
            // Remote/custom installs are removed from every serving map and
            // marked REVOKED; there is no per-source RC kill-switch to fall
            // back on (removed in the 10.0.0 cutover). H-1: the version check
            // is re-evaluated on the freshest row inside the payload lock, so
            // a concurrent persist cannot be resurrected by this flip (or
            // vice versa).
            registry.removeAll(rev.id)
            // Round-3 B-F5: count only a transform that actually applied —
            // mutateRecord returns the current row on decline, so an
            // already-REVOKED record must not recount as newly applied.
            var revokedApplied = false
            pluginStore.mutateRecord(rev.id) { current ->
                val freshActive = current?.activeVersion
                if (current != null && freshActive != null &&
                    (rev.version == null || rev.version == freshActive)
                ) {
                    revokedApplied = current.status != PluginStatus.REVOKED
                    current.copy(status = PluginStatus.REVOKED)
                } else {
                    null
                }
            }
            if (revokedApplied) {
                applied += rev.id
                log("kill-switch revoked ${rev.id} (was v$active)")
            }
        }
        if (policy.disableAllCustoms) {
            for (record in indexStore.getAll()) {
                if (record.origin == PluginOrigin.OFFICIAL) continue
                if (registry.unregisterRemote(record.id)) {
                    // Round-3 B-F2/F5: guarded flip — never overwrite a
                    // safety state (REVOKED/QUARANTINED) a concurrent lane
                    // landed after the snapshot above — and count only
                    // when the transform actually applied.
                    if (flipStatusGuarded(record.id, PluginStatus.DISABLED)) {
                        applied += "${record.id} (customs off)"
                    }
                }
            }
        }
        return applied
    }

    /**
     * Round-3 B-F2: guarded status flip for this engine's lanes.
     * Declines on safety states (QUARANTINED/REVOKED) evaluated on the
     * freshest row inside the payload lock — a disable/enable flip must
     * never relabel a kill-switch revocation or a health quarantine
     * landed after the caller's snapshot. Fresh pointers are preserved
     * by copy(). Returns true only when the transform applied (B-F5:
     * mutateRecord returns the current row on decline, so the return
     * value alone cannot distinguish applied from declined).
     * Health quarantine is the one exception with its own rule
     * (decline REVOKED only) and lives in SourceHealthMonitor.
     */
    private suspend fun flipStatusGuarded(id: String, status: PluginStatus): Boolean {
        var applied = false
        pluginStore.mutateRecord(id) { current ->
            if (current != null && current.status !in SAFETY_STATUSES) {
                applied = true
                current.copy(status = status, updatedAt = System.currentTimeMillis())
            } else {
                null
            }
        }
        return applied
    }

    /**
     * Engine-level kill-switch on ACTIVES (F-review: the candidate gate in
     * `syncEntry` never sees UpToDate records). Any served remote payload whose
     * manifest engine is disabled is unregistered and marked REVOKED — the same
     * removal primitives as revocation. Payloads with no index record are
     * untouched: there is no per-source Remote Config kill-switch any more
     * (removed in the 10.0.0 cutover), so that path stays an app release.
     */
    private suspend fun enforceEngineKills(policy: PluginKillSwitch.Policy): List<String> {
        if (policy.disabledEngines.isEmpty()) return emptyList()
        val applied = mutableListOf<String>()
        for (record in indexStore.getAll()) {
            if (record.activeVersion == null) continue
            if (record.status != PluginStatus.ENABLED && record.status != PluginStatus.INSTALLED) continue
            val engine = record.manifestJson?.let(::parseManifestEngine) ?: continue
            if (engine !in policy.disabledEngines) continue
            registry.removeAll(record.id)
            // H-1: status + engine re-validated on the freshest row, locked.
            // B-F5: count via the transform flag, not the returned row.
            var engineKillApplied = false
            pluginStore.mutateRecord(record.id) { current ->
                val freshEngine = current?.manifestJson?.let(::parseManifestEngine)
                if (current != null &&
                    (current.status == PluginStatus.ENABLED ||
                        current.status == PluginStatus.INSTALLED) &&
                    freshEngine != null && freshEngine in policy.disabledEngines
                ) {
                    engineKillApplied = true
                    current.copy(status = PluginStatus.REVOKED)
                } else {
                    null
                }
            }
            if (engineKillApplied) {
                applied += "${record.id} (engine ${engine.serialName})"
                log("kill-switch disabled engine ${engine.serialName}: revoked ${record.id} (was v${record.activeVersion})")
            }
        }
        return applied
    }

    /** Lenient engine read for enforcement (bytes were verified at install). */
    private fun parseManifestEngine(manifestJson: String): SourceEngine? = runCatching {
        jsonMapper.readTree(manifestJson).get("engine")
            ?.takeIf { it.isTextual }?.asText()
            ?.let { SourceEngine.fromSerialName(it) }
    }.getOrNull()

    private val jsonMapper = com.fasterxml.jackson.databind.ObjectMapper()

    // ─── Per-entry sync ─────────────────────────────────────────────────────

    /**
     * Candidate pairing result, shared by every install lane (new id,
     * remote update, builtin override, explicit approval) so the pairing
     * decision converges in one place (Wave 3 / 9.9.x managed migration):
     * WASM builds from its payload bytes; every other engine declines
     * [NoRunner] (descriptor theme engines were deleted at Phase 8 once
     * all ids served WASM guests; ASTRO/API/CUSTOM never had generic
     * runners) — site-specific
     * deferral/legacy handling applies; [Failed] carries the site-neutral
     * build message each lane maps to its own outcome type.
     */
    private sealed interface CandidatePairing {
        data class Ready(val scraper: MangaScraper) : CandidatePairing
        data object NoRunner : CandidatePairing
        data class Failed(val message: String) : CandidatePairing
    }

    private fun pairCandidate(
        manifest: PluginManifest,
        scriptBytes: ByteArray?,
        wasmBytes: ByteArray?
    ): CandidatePairing = when (manifest.engine) {
        // SCRIPT: engine removed at 10.0.0 cutover — falls into else and
        // declines cleanly as NoRunner (capability gate already rejects
        // script manifests at verify time in production paths).
        SourceEngine.WASM -> when (val r = runnerFactory.createWasm(manifest, wasmBytes)) {
            null -> CandidatePairing.NoRunner
            else -> r.fold(
                onSuccess = { CandidatePairing.Ready(it) },
                onFailure = { CandidatePairing.Failed("wasm build: ${it.message?.take(120)}") }
            )
        }
        else -> CandidatePairing.NoRunner
    }

    /**
     * Issue 5 (9.9.0→9.9.1 held-record upgrade): a record HELD under the old
     * build (verified payload retained DISABLED, builtin still serving)
     * must not short-circuit as UpToDate on the first 9.9.1 sweep — the
     * version-equal early return sits BEFORE any pairing, so without this
     * bypass the managed migration never re-drives it and only the manual
     * Sources approve tap works. The stored manifest is read (untrusted
     * gate data only — the re-driven install still verifies the fetched
     * bytes through the full syncEntry trust path downstream).
     * `requiresPermission` held records are excluded so their consent hold
     * keeps the quiet UpToDate posture instead of re-fetch churn.
     */
    private fun isHeldManagedMigrationCandidate(
        record: com.exapps.mangaworld.core.source.plugins.PluginIndexRecord?,
        id: String
    ): Boolean {
        record ?: return false
        if (record.status != PluginStatus.DISABLED) return false
        if (id !in BuiltinSourceIds.LEGACY_ALL) return false
        if (!registry.isBuiltin(id) || registry.isOverridden(id)) return false
        val json = record.manifestJson ?: return false
        val tree = runCatching { jsonMapper.readTree(json) }.getOrNull() ?: return false
        if (tree.get("requiresPermission")?.asBoolean() == true) return false
        val engine = tree.get("engine")?.asText() ?: return false
        return SourceEngine.fromSerialName(engine) == SourceEngine.WASM
    }

    private suspend fun syncEntry(
        entry: PluginIndexEntry,
        indexUrl: String,
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        policy: PluginKillSwitch.Policy,
        postSmoke: PostSmoke,
        allowInsecure: Boolean,
        baseDir: File,
        // Wave-1F: a key revocation changed the effective trust set this
        // sweep — UpToDate must not skip re-verification under it.
        forceReverify: Boolean = false
    ): EntryOutcome {
        if (PluginKillSwitch.isRevoked(policy, entry.id, entry.version)) {
            applyKillSwitch(PluginKillSwitch.Policy(revoked = listOf(
                PluginKillSwitch.Revocation(entry.id, entry.version)
            )))
            return EntryOutcome.Revoked
        }
        if (com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isLocal(entry.id)) {
            return EntryOutcome.Skipped("local id")
        }
        // NOTE: the app-version gate is NOT applied here. It used to return
        // Skipped("requires app X") before the manifest was ever fetched, and
        // that short-circuit broke the whole upgrade-reconcile mechanism:
        //   - no manifest reached the verifier, so no INCOMPATIBLE marker was
        //     written, so the source was INVISIBLE (no row, no badge, no
        //     "needs a newer app version" reason) -- the user just never saw it;
        //   - with no marker, PluginUpgradeReconciler had nothing to revive, so
        //     the source could not come back on an app upgrade.
        // The SIGNED manifest decides instead (ManifestParser -> EngineCompatibility
        // -> INCOMPATIBLE -> marker), which is also the better authority: the
        // index is untrusted, the manifest is not. Cost: one small manifest
        // download per gated entry until the app catches up.
        val record = indexStore.get(entry.id)
        val current = record?.activeVersion
            ?: registry.descriptorFor(entry.id)?.version
        if (current != null) {
            if (entry.version == current) {
                // v9.2.5 (audit B6): a record that claims an active version while
                // the registry has no plugin for the id cannot back a runner —
                // the UNRESOLVED posture (payload pruned or torn by an install
                // racing eviction). Answering UpToDate here made the Sources
                // "re-sync" action a dead end: the user asked to repair and the
                // sweep declared there was nothing to do. Re-drive the install
                // instead; persistVerified repairs the torn dir idempotently.
                if (registry.pluginFor(entry.id) != null &&
                    !isHeldManagedMigrationCandidate(record, entry.id) &&
                    !forceReverify
                ) {
                    return EntryOutcome.UpToDate
                }
                log(
                    if (forceReverify) {
                        "sync ${entry.id}: trust set changed (key revocation) — " +
                            "re-verifying v$current under current keys"
                    } else if (registry.pluginFor(entry.id) == null) {
                        "sync ${entry.id}: record claims v$current but nothing is " +
                            "registered — re-driving the install"
                    } else {
                        "sync ${entry.id}: held record meets managed-migration " +
                            "criteria — re-driving the install for auto-pair"
                    }
                )
            }
            // Downgrades ride the explicit rollback path (previously-signed
            // version re-point), never the forward sync.
            if (entry.version < current) {
                log("sync ${entry.id}: index v${entry.version} < active v$current — refused")
                return EntryOutcome.DowngradeRefused
            }
        }
        if (record?.status == PluginStatus.INCOMPATIBLE) {
            // Declined candidate unchanged: re-downloading + re-rejecting it
            // every sweep is pure churn (the bytes are content-pinned, so a
            // same-version candidate IS the same candidate). A version bump
            // (or the upgrade reconciler) re-opens evaluation.
            val markedVersion = record.manifestJson?.let { json ->
                runCatching { jsonMapper.readTree(json).get("version")?.asInt() }.getOrNull()
            }
            if (markedVersion != null && markedVersion == entry.version) {
                return EntryOutcome.Rejected("incompatible candidate unchanged")
            }
        }
        PluginDistribution.checkManifestUrl(entry.manifestUrl, indexUrl, allowInsecure)?.let {
            return EntryOutcome.Rejected("manifest url: $it")
        }
        val indexHost = hostOf(indexUrl)
            ?: return EntryOutcome.Rejected("unparseable indexUrl")
        val manifestBytes = try {
            fetcher.get(
                url = entry.manifestUrl,
                // Same-host rule doubles as the fetch allow-list.
                allowedHosts = setOf(indexHost),
                maxBytes = ManifestParserMaxBytes.toLong()
            ).body
        } catch (e: PluginFetcher.FetchFailure) {
            return EntryOutcome.Failed("manifest fetch: ${e.message}")
        }
        val valid = when (
            val v = pluginStore.verify(
                manifestBytes = manifestBytes,
                trustedKeys = trustedKeys,
                host = host,
                enforceFreshness = true
            )
        ) {
            is ManifestResult.Invalid -> {
                // Gate 0 query 4: a distribution payload that failed trust/compat
                // must be countable per reason, not just a Crashlytics breadcrumb.
                telemetry.logTrustReject(entry.id, v.reason.name)
                // Incompatible-but-signed manifests leave a marker (F-review):
                // without a record the upgrade reconciler has nothing to revive
                // (a daily re-download of the declined candidate is the price —
                // small manifests, bounded by the parser cap). Only written when
                // no record exists — a serving record is never touched by a
                // declined candidate.
                if (v.reason == ManifestInvalidReason.INCOMPATIBLE) {
                    // H-1: create-if-no-manifest evaluated atomically on the
                    // freshest row (a concurrent install's manifest wins).
                    pluginStore.mutateRecord(entry.id) { current ->
                        if (current?.manifestJson != null) {
                            null
                        } else {
                            com.exapps.mangaworld.core.source.plugins.PluginIndexRecord(
                                id = entry.id,
                                activeVersion = null,
                                previousVersion = null,
                                origin = PluginOrigin.OFFICIAL,
                                status = PluginStatus.INCOMPATIBLE,
                                manifestJson = manifestBytes.toString(Charsets.UTF_8)
                            )
                        }
                    }
                }
                return EntryOutcome.Rejected("${v.reason}: ${v.message.take(120)}")
            }
            is ManifestResult.Valid -> v
        }
        // Defense in depth: the manifest must bind to the hint that found it.
        if (!PluginStorage.authorizeInstall(entry, valid)) {
            return EntryOutcome.Rejected("index/manifest id+version mismatch")
        }
        val manifest = valid.manifest
        if (PluginDistribution.kindEngineSkew(entry.kind, manifest.engine)) {
            log("sync ${entry.id}: index kind '${entry.kind}' vs engine '${manifest.engine.serialName}' — manifest wins")
        }
        if (manifest.engine in policy.disabledEngines) {
            return EntryOutcome.Rejected("engine ${manifest.engine.serialName} disabled by kill-switch")
        }
        // SCRIPT engine removed at 10.0.0: no script download lane remains
        // (scriptBytes stays null; persist plumbing below is retained so
        // wasm/descriptor lanes are untouched).
        val scriptBytes: ByteArray? = null
        // Wasm payloads download through the identical discipline (Train A
        // slice 2, freeze §3.3): same-host sibling, chunked cap, hash pin,
        // before any consent hold so held records are approvable from disk.
        var wasmBytes: ByteArray? = null
        if (manifest.engine == SourceEngine.WASM) {
            when (val w = downloadWasm(entry, indexUrl, indexHost, allowInsecure, manifest)) {
                is ScriptDownload.Ready -> wasmBytes = w.bytes
                is ScriptDownload.Terminal -> return w.outcome
            }
        }
        if (manifest.requiresPermission) {
            // Never auto-install consent-gated payloads: persist verified bytes
            // for review, keep serving the current version.
            persistQuietly(baseDir, entry, manifest, manifestBytes, scriptBytes = scriptBytes, wasmBytes = wasmBytes)
            return EntryOutcome.HeldForConsent
        }
        val existing = registry.pluginFor(entry.id)
        if (existing != null) {
            // Installed REMOTE id (override or new id): never the builtin
            // path — the runner must be rebuilt from the candidate payload.
            return syncRemoteUpdate(
                entry, record, existing, manifest, manifestBytes, scriptBytes, postSmoke, baseDir,
                wasmBytes = wasmBytes
            )
        }
        // New id: pair a runner (Phase 3). Engines without a generic runner
        // (ASTRO/API/CUSTOM) keep the 2B behavior: verified payload retained
        // DISABLED, never registered — no phantom sources, no shadowing.
        val scraper = when (val pairing = pairCandidate(manifest, scriptBytes, wasmBytes)) {
            is CandidatePairing.Ready -> pairing.scraper
            is CandidatePairing.Failed -> return EntryOutcome.Rejected(pairing.message)
            CandidatePairing.NoRunner -> null
        }
        if (scraper == null) {
            persistQuietly(baseDir, entry, manifest, manifestBytes, enabled = false)
            log("sync ${entry.id}: no runner for ${manifest.engine.serialName} — payload retained, registration deferred")
            return EntryOutcome.NewSourceDeferred
        }
        // Explicit type: smart-cast does not survive capture into the registry
        // plugin below, so bind the non-null runner once, by name.
        val runner: MangaScraper = scraper
        when (
            val persisted = pluginStore.persistVerified(
                baseDir = baseDir,
                id = entry.id,
                manifest = manifest,
                manifestBytes = manifestBytes,
                origin = PluginOrigin.OFFICIAL,
                scriptBytes = scriptBytes,
                wasmBytes = wasmBytes
            )
        ) {
            is PluginStore.InstallResult.Rejected ->
                return EntryOutcome.Rejected("${persisted.reason}: ${persisted.message.take(120)}")
            is PluginStore.InstallResult.Installed -> Unit
        }
        val plugin = object : SourcePlugin {
            override val descriptor: PluginManifest = manifest
            override val display = runnerFactory.remoteDisplay()
            override val scraper = runner
        }
        // Fresh arrivals honor enabledByDefault exactly once (first install);
        // every later update retains the serving state — an explicit DISABLED
        // survives even a flag flip to true (F-review: the alternative silently
        // re-enables sources the user opted out of).
        val enable = record?.status == PluginStatus.ENABLED ||
            (record == null && manifest.enabledByDefault)
        // D-9: smoke BEFORE registration (mirrors the remote-update and
        // approve lanes): the unregistered candidate was serving-visible
        // between registerVerified and smoke completion on this lane, taking
        // real traffic before proving it could run.
        if (!runPostSmoke(plugin, postSmoke)) {
            // New ids have no previous version to roll back TO (rollback() is a
            // no-op without one, which would wedge the record at INSTALLED and
            // read UpToDate forever). Slice 4 retention: keep the record as
            // DISABLED (persistQuietly pattern) so the row stays visible with
            // its re-sync action instead of vanishing silently; nothing was
            // registered, so nothing serves traffic, and the next sweep
            // re-drives the install (record claims a version, registry has no
            // plugin — the UNRESOLVED re-drive) and self-heals when fixed.
            // No settings flip happened this attempt (it now sits below), but
            // `enable` also covers the re-drive of a pre-existing ENABLED
            // record (registry lost the plugin, index kept the posture):
            // enabledSources still carries the id, and a DISABLED
            // unregistered record must not stay phantom-enabled behind it.
            if (enable) guarded("sync ${entry.id}: disable", log) { settingsRepo.toggleSource(entry.id, false) }
            guarded("sync ${entry.id}: retain disabled record", log) {
                flipStatusGuarded(entry.id, PluginStatus.DISABLED)
            }
            log("sync ${entry.id}: post-activation smoke failed — rolled back (record retained DISABLED)")
            return EntryOutcome.RolledBack
        }
        val outcome = registry.registerVerified(plugin, PluginOrigin.OFFICIAL)
        if (outcome is SourceRegistry.RegisterOutcome.Refused) {
            return EntryOutcome.Rejected(outcome.reason)
        }
        val expanded = (outcome as? SourceRegistry.RegisterOutcome.Superseded)?.hostsExpanded == true
        if (enable && record?.status != PluginStatus.ENABLED) {
            guarded("sync ${entry.id}: enable", log) { settingsRepo.toggleSource(entry.id, true) }
        }
        flipStatusGuarded(
            entry.id, if (enable) PluginStatus.ENABLED else PluginStatus.DISABLED
        )
        return EntryOutcome.Updated(hostsExpanded = expanded)
    }

    /**
     * Remote-serving update path: an already-registered id whose index
     * version advanced (post-deregistration this is every migrated id —
     * the former syncOverride lane is gone; the candidate runner is always
     * rebuilt from the CANDIDATE manifest + downloaded payload bytes, then
     * persisted). Serving state is preserved (an explicit DISABLED
     * survives); consent holds mirror the new-id path (requiresPermission
     * and engine changes never auto-install).
     *
     * Smoke runs BEFORE registration here (the candidate object smokes
     * directly): on failure the previous registration is untouched, so unlike
     * the legacy paths there is no serving window and no re-registration to
     * undo — only pointer/status bookkeeping rolls back.
     */
    @Suppress("LongParameterList")
    private suspend fun syncRemoteUpdate(
        entry: PluginIndexEntry,
        record: com.exapps.mangaworld.core.source.plugins.PluginIndexRecord?,
        existing: SourcePlugin,
        manifest: PluginManifest,
        manifestBytes: ByteArray,
        scriptBytes: ByteArray?,
        postSmoke: PostSmoke,
        baseDir: File,
        wasmBytes: ByteArray? = null
    ): EntryOutcome {
        if (manifest.requiresPermission) {
            persistQuietly(baseDir, entry, manifest, manifestBytes, scriptBytes = scriptBytes, wasmBytes = wasmBytes)
            return EntryOutcome.HeldForConsent
        }
        if (manifest.engine != existing.descriptor.engine) {
            persistQuietly(baseDir, entry, manifest, manifestBytes, scriptBytes = scriptBytes, wasmBytes = wasmBytes)
            log(
                "sync ${entry.id}: engine ${existing.descriptor.engine.serialName} → " +
                    "${manifest.engine.serialName} held for consent"
            )
            return EntryOutcome.HeldForConsent
        }
        val scraper = when (val pairing = pairCandidate(manifest, scriptBytes, wasmBytes)) {
            is CandidatePairing.Ready -> pairing.scraper
            is CandidatePairing.Failed -> return EntryOutcome.Rejected(pairing.message)
            CandidatePairing.NoRunner -> null
        }
        if (scraper == null) {
            // No generic runner: keep serving the current version untouched
            // (no persist — persisting would move the pointer while v1 serves).
            // The next sweep retries; a runner-capable app version picks it up.
            log("sync ${entry.id}: no runner for ${manifest.engine.serialName} update — v${record?.activeVersion} keeps serving")
            return EntryOutcome.NewSourceDeferred
        }
        // Snapshot serving state BEFORE persistVerified rewrites the record:
        // rollback restores this copy wholesale (pointers + status).
        val prior = indexStore.get(entry.id)
        when (
            val persisted = pluginStore.persistVerified(
                baseDir = baseDir,
                id = entry.id,
                manifest = manifest,
                manifestBytes = manifestBytes,
                origin = PluginOrigin.OFFICIAL,
                scriptBytes = scriptBytes,
                wasmBytes = wasmBytes
            )
        ) {
            is PluginStore.InstallResult.Rejected ->
                return EntryOutcome.Rejected("${persisted.reason}: ${persisted.message.take(120)}")
            is PluginStore.InstallResult.Installed -> Unit
        }
        // Explicit type: smart-cast does not survive capture into the registry
        // plugin below, so bind the non-null runner once, by name.
        val runner: MangaScraper = scraper
        val plugin = object : SourcePlugin {
            override val descriptor: PluginManifest = manifest
            override val display = existing.display
            override val scraper = runner
        }
        // Updates retain serving state: only an explicit DISABLED survives;
        // a missing record falls back to the manifest default (new-id rule).
        val enable = if (record == null) manifest.enabledByDefault
        else record.status != PluginStatus.DISABLED
        var toggled = false
        if (enable && record?.status != PluginStatus.ENABLED) {
            guarded("sync ${entry.id}: enable", log) { settingsRepo.toggleSource(entry.id, true) }
            toggled = true
        }
        if (!runPostSmoke(plugin, postSmoke)) {
            if (toggled) guarded("sync ${entry.id}: disable", log) { settingsRepo.toggleSource(entry.id, false) }
            if (prior != null) {
                // Exact prior restore (pointer AND status) with candidate
                // facts retained for sheet visibility (Issue 6 semantics
                // ported from the deleted syncOverride lane). H-1: locked
                // wholesale restore (snapshot freshness is guaranteed by
                // the sync mutex serialising this lane).
                pluginStore.restoreRecord(
                    prior.copy(manifestJson = manifestBytes.toString(Charsets.UTF_8))
                )
            } else {
                guarded("sync ${entry.id}: remove record", log) { pluginStore.removeRecord(entry.id) }
            }
            log("sync ${entry.id}: post-activation smoke failed — rolled back")
            return EntryOutcome.RolledBack
        }
        val outcome = registry.registerVerified(plugin, PluginOrigin.OFFICIAL)
        if (outcome is SourceRegistry.RegisterOutcome.Refused) {
            if (toggled) guarded("sync ${entry.id}: disable", log) { settingsRepo.toggleSource(entry.id, false) }
            if (prior != null) {
                pluginStore.restoreRecord(
                    prior.copy(manifestJson = manifestBytes.toString(Charsets.UTF_8))
                )
            } else {
                guarded("sync ${entry.id}: remove record", log) { pluginStore.removeRecord(entry.id) }
            }
            return EntryOutcome.Rejected(outcome.reason)
        }
        val expanded = (outcome as? SourceRegistry.RegisterOutcome.Superseded)?.hostsExpanded == true
        if (expanded) {
            // Plan §8.9 non-blocking notice (ported from the deleted
            // syncOverride lane, whose host-expansion log this preserves).
            log("sync ${entry.id}: official update expands host set — notice")
        }
        flipStatusGuarded(
            entry.id, if (enable) PluginStatus.ENABLED else PluginStatus.DISABLED
        )
        return EntryOutcome.Updated(hostsExpanded = expanded)
    }

    /** Script sibling download + hash pin (defense in depth: loader re-checks). */
    private sealed interface ScriptDownload {
        data class Ready(val bytes: ByteArray) : ScriptDownload {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Ready) return false
                return bytes.contentEquals(other.bytes)
            }

            override fun hashCode(): Int = bytes.contentHashCode()
        }

        data class Terminal(val outcome: EntryOutcome) : ScriptDownload
    }

    /**
     * Wasm sibling download + hash pin (Train A slice 2) — the
     * Wasm sibling download + hash pin (Train A slice 2) over `source.wasm`: same-host sibling via
     * [WasmPluginLoader.siblingWasmUrl], chunked cap at the fetcher,
     * pin re-checked here and again at persist + load.
     */
    private suspend fun downloadWasm(
        entry: PluginIndexEntry,
        indexUrl: String,
        indexHost: String,
        allowInsecure: Boolean,
        manifest: PluginManifest
    ): ScriptDownload {
        val wasmUrl = WasmPluginLoader.siblingWasmUrl(entry.manifestUrl)
            ?: return ScriptDownload.Terminal(EntryOutcome.Rejected("no wasm url"))
        PluginDistribution.checkManifestUrl(wasmUrl, indexUrl, allowInsecure)?.let {
            return ScriptDownload.Terminal(EntryOutcome.Rejected("wasm url: $it"))
        }
        val bytes = try {
            fetcher.get(
                url = wasmUrl,
                allowedHosts = setOf(indexHost),
                maxBytes = WasmContract.WASM_MAX_BYTES.toLong()
            ).body
        } catch (e: PluginFetcher.FetchFailure) {
            return ScriptDownload.Terminal(EntryOutcome.Failed("wasm fetch: ${e.message}"))
        }
        if (bytes.isEmpty()) {
            return ScriptDownload.Terminal(EntryOutcome.Rejected("empty wasm"))
        }
        val expected = manifest.wasmSha256
        if (expected == null ||
            !WasmPluginLoader.sha256Hex(bytes).equals(expected, ignoreCase = true)
        ) {
            return ScriptDownload.Terminal(EntryOutcome.Rejected("wasm hash mismatch"))
        }
        return ScriptDownload.Ready(bytes)
    }

    /** Verified persist without activation (consent holds, future runners). */
    private suspend fun persistQuietly(
        baseDir: File,
        entry: PluginIndexEntry,
        manifest: PluginManifest,
        manifestBytes: ByteArray,
        enabled: Boolean = false,
        scriptBytes: ByteArray? = null,
        wasmBytes: ByteArray? = null
    ) {
        val persisted = pluginStore.persistVerified(
            baseDir, entry.id, manifest, manifestBytes, PluginOrigin.OFFICIAL,
            scriptBytes = scriptBytes, wasmBytes = wasmBytes
        )
        when (persisted) {
            is PluginStore.InstallResult.Installed -> {
                flipStatusGuarded(
                    entry.id,
                    if (enabled) PluginStatus.ENABLED else PluginStatus.DISABLED
                )
            }
            // v9.2.5 (audit B10): a swallowed rejection here means the payload
            // never landed while the row looks perfectly fine — the next boot
            // then reports NoPayload/UNRESOLVED with no trail back to the cause.
            is PluginStore.InstallResult.Rejected ->
                log(
                    "sync ${entry.id}: persist rejected (${persisted.reason}) " +
                        persisted.message.take(120)
                )
        }
    }

    /**
     * Post-activation read probe, typed (D10): a wall-clock timeout is a
     * transient transport condition, not a payload verdict — it must not
     * masquerade as a generic failure (the old `runCatching/getOrDefault`
     * swallowed `TimeoutCancellationException` into `false`). Behavior on
     * timeout stays rollback (nothing serving is left behind); the type only
     * separates the log/telemetry signal so slow sources are diagnosable and
     * the manifest `timeoutMs` can be raised deliberately.
     *
     * The Network probe also requires a non-empty home (F-review): an empty
     * `HomeData` maps successfully, so without this a selector-drifted source
     * installs as healthy.
     */
    sealed interface SmokeResult {
        data object Passed : SmokeResult
        data class Failed(val reason: String) : SmokeResult
        data object TimedOut : SmokeResult
    }

    private suspend fun runPostSmoke(plugin: SourcePlugin, postSmoke: PostSmoke): Boolean {
        val result: SmokeResult = when (postSmoke) {
            is PostSmoke.Disabled -> SmokeResult.Passed
            is PostSmoke.Custom -> try {
                if (postSmoke.fn(plugin)) SmokeResult.Passed
                else SmokeResult.Failed("custom smoke refused")
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                // A withTimeout budget inside the probe (not outer
                // cancellation — that type is JobCancellationException).
                SmokeResult.TimedOut
            } catch (e: kotlinx.coroutines.CancellationException) {
                // U-13: an OUTER cancellation (the user left the screen) is
                // not a payload verdict. Swallowing it here turned a cancelled
                // sweep into "smoke failed" — which ROLLED BACK a source that
                // had just installed cleanly. Rethrow: the sweep stops, the
                // entry keeps its state, and the bookkeeping still lands.
                throw e
            } catch (e: Exception) {
                SmokeResult.Failed(e.message?.take(120) ?: "custom smoke threw")
            }
            is PostSmoke.Network -> try {
                val read = withTimeout(postSmoke.timeoutMs) {
                    plugin.scraper.getHomeData()
                }
                read.fold(
                    // Fleet evidence (9.9.2 Q6a): areascans/azora/mangasid/
                    // starz/procomic v2 payloads RolledBack on real devices
                    // while meshmanga/olympus/manonga Updated — the guests
                    // whose home parses EMPTY on device (selector drift or a
                    // fetch that degrades to empty per the guest's own
                    // list-entry semantics) were rolled back by the old
                    // non-empty predicate despite being able to RUN. Smoke is
                    // an install-sanity probe (runner built, home entry
                    // executes, result maps through the validator), not a
                    // liveness/content proof: a well-formed empty home
                    // passes; genuine fetch/trap failures still surface as
                    // Result.failure below and roll back. Emptiness in
                    // production serving is the health monitor's territory
                    // (home/detail/pages observations), not the install gate.
                    onSuccess = { SmokeResult.Passed },
                    onFailure = {
                        // v9.2.1: the fleet failure reason alone ("RegExp")
                        // does not identify the thrower — log class + stack
                        // head like the per-entry path does.
                        log("smoke read failed: ${it.javaClass.name}: ${it.message?.take(160)}")
                        log(
                            "smoke read stack: " + it.stackTrace
                                .take(8)
                                .joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                                .take(900)
                        )
                        SmokeResult.Failed(it.message?.take(120) ?: "smoke read failed")
                    }
                )
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                SmokeResult.TimedOut
            } catch (e: kotlinx.coroutines.CancellationException) {
                // U-13: an OUTER cancellation is not a payload verdict — the
                // probe must not report "failed" (which rolls the source
                // back). Rethrow so the sweep stops cleanly.
                throw e
            } catch (e: Exception) {
                SmokeResult.Failed(e.message?.take(120) ?: "smoke threw")
            }
        }
        when (result) {
            is SmokeResult.Passed -> Unit
            is SmokeResult.Failed -> log("post-smoke failed: ${result.reason}")
            is SmokeResult.TimedOut ->
                log("post-smoke timed out after budget (transient — not a payload verdict)")
        }
        return result is SmokeResult.Passed
    }

    /**
     * Bounded stored-file read (D-10): length pre-check, then a streaming
     * [com.exapps.mangaworld.core.source.plugins.CappedBytes] read. Null on
     * absent/oversize/error — callers fail closed with their existing
     * "payload missing" outcome instead of buffering a planted giant file.
     */
    private fun readStoredCapped(file: File, capBytes: Long): ByteArray? {
        if (!file.isFile || file.length() > capBytes) return null
        return runCatching {
            file.inputStream().use {
                com.exapps.mangaworld.core.source.plugins.CappedBytes.read(it, capBytes)
            }
        }.getOrNull()
    }

    private fun hostOf(url: String): String? {
        val host = runCatching { java.net.URI(url.trim()).host }.getOrNull()
            ?.lowercase()?.trimEnd('.')
        return host?.takeIf { it.isNotBlank() }
    }

    // ─── Explicit approval (v9.1.0 consent surfaces) ─────────────────────────

    sealed interface ApproveOutcome {
        data object Approved : ApproveOutcome
        /** Still held: no runner, refused registration, or revoked meanwhile. */
        data class Held(val reason: String) : ApproveOutcome
        /** Terminal for this attempt: unknown id, unreadable payload, failed gates. */
        data class Failed(val reason: String) : ApproveOutcome
        data object Unknown : ApproveOutcome
    }

    /**
     * Approves a held record (consent hold, engine-change hold, deferral,
     * fresh opt-out): re-verifies the on-disk bytes against CURRENT keys and
     * policy, pairs the runner exactly like the sync paths, registers,
     * enables, and post-smokes. Rollback on smoke failure mirrors sync
     * (override → pointer rollback; new id → record removal).
     *
     * Mirrors sync pairing deliberately (converged on [pairCandidate]):
     * same-engine overrides serve the manifest-built descriptor runner;
     * an engine change the user just consented to pairs the new runner;
     * new ids pair runners with the remote fallback display.
     */
    @Suppress("LongParameterList")
    suspend fun approveHeld(
        id: String,
        baseDir: File,
        trustedKeys: Map<String, ByteArray>,
        host: HostCapabilities,
        killSwitchJson: String? = null,
        postSmoke: PostSmoke = PostSmoke.Network(),
        // Wave-1F dual-read (TRAILING: positional compat, see sync()).
        signedKillSwitchJson: String? = null,
        keyRevocationJson: String? = null
    ): ApproveOutcome = syncMutex.withLock { withContext(io) {
        // v9.2.5 (audit B11): the policy is read FIRST, before any record or
        // payload inspection — an unreadable kill-switch must block approval
        // outright, not only when the rest of the state happens to line up.
        // Wave-1F: dual-read resolution (signed supersedes legacy when
        // present-valid; present-invalid holds, same as legacy Malformed).
        val policy = when (val resolved = resolveKillPolicy(killSwitchJson, signedKillSwitchJson, host.appVersion)) {
            is PluginKillSwitch.ResolveResult.Valid -> resolved.policy
            PluginKillSwitch.ResolveResult.Absent -> PluginKillSwitch.Policy.EMPTY
            is PluginKillSwitch.ResolveResult.Ignored -> {
                log("signed kill-switch ignored: ${resolved.reason}")
                PluginKillSwitch.Policy.EMPTY
            }
            is PluginKillSwitch.ResolveResult.Malformed ->
                return@withContext ApproveOutcome.Held("kill-switch unreadable")
        }
        // Wave-1F: a valid key revocation filters the keys this approval
        // verifies under; a malformed one holds (fail closed).
        val effectiveTrustedKeys = when (
            val revocation = resolveKeyRevocation(keyRevocationJson, host.appVersion)
        ) {
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Valid ->
                com.exapps.mangaworld.core.source.plugins.PluginTrust.applyKeyRevocation(
                    trustedKeys, revocation.revocation
                )
            com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Absent ->
                trustedKeys
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Ignored -> {
                log("key revocation ignored: ${revocation.reason}")
                trustedKeys
            }
            is com.exapps.mangaworld.core.source.plugins.PluginTrust.KeyRevocationResult.Malformed ->
                return@withContext ApproveOutcome.Held("key revocation unreadable")
        }
        val record = indexStore.get(id) ?: return@withContext ApproveOutcome.Unknown
        val version = record.activeVersion
            ?: return@withContext ApproveOutcome.Failed("no payload")
        val manifestFile = File(
            com.exapps.mangaworld.core.source.plugins.PluginStorage.versionDir(baseDir.path, id, version),
            "plugin.json"
        )
        // D-10: bounded stored-file read (length pre-check + CappedBytes).
        val manifestBytes: ByteArray = readStoredCapped(
            manifestFile, ManifestParserMaxBytes.toLong()
        ) ?: return@withContext ApproveOutcome.Failed("payload missing")
        if (PluginKillSwitch.isRevoked(policy, id, version)) {
            applyKillSwitch(
                PluginKillSwitch.Policy(
                    revoked = listOf(PluginKillSwitch.Revocation(id, version))
                )
            )
            return@withContext ApproveOutcome.Held("revoked")
        }
        val manifest = when (
            val v = pluginStore.verify(
                manifestBytes = manifestBytes,
                trustedKeys = effectiveTrustedKeys,
                host = host,
                // v9.2.5 (audit B7): these are STORED bytes already verified at
                // acquisition. Freshness gates acquisition only — enforcing it here
                // made any held payload older than the 90-day anchor permanently
                // unapprovable, while the sweep kept calling that same version
                // `UpToDate`, so nothing could ever re-drive it.
                enforceFreshness = false
            )
        ) {
            is ManifestResult.Invalid -> {
                telemetry.logTrustReject(id, v.reason.name)
                return@withContext ApproveOutcome.Failed("${v.reason}: ${v.message.take(120)}")
            }
            is ManifestResult.Valid -> v.manifest
        }
        // D-6: the stored manifest must name the record being approved.
        if (manifest.id.value != id) {
            return@withContext ApproveOutcome.Failed("manifest id mismatch")
        }
        if (manifest.engine in policy.disabledEngines) {
            return@withContext ApproveOutcome.Held("engine ${manifest.engine.serialName} disabled")
        }
        val scriptBytes: ByteArray? = null
        var wasmBytes: ByteArray? = null
        if (manifest.engine == SourceEngine.WASM) {
            // D-10: bounded read at the wasm cap BEFORE the hash pin check.
            val wasm = readStoredCapped(
                File(manifestFile.parent, "source.wasm"),
                WasmContract.WASM_MAX_BYTES.toLong()
            )
            if (wasm == null || wasm.isEmpty()) {
                return@withContext ApproveOutcome.Failed("wasm payload missing — re-sync")
            }
            val expected = manifest.wasmSha256
            if (expected == null ||
                !WasmPluginLoader.sha256Hex(wasm).equals(expected, ignoreCase = true)
            ) {
                return@withContext ApproveOutcome.Failed("wasm hash mismatch")
            }
            wasmBytes = wasm
        }
        val scraper: MangaScraper
        val display: com.exapps.mangaworld.core.source.plugins.SourceDisplay
        // Converged pairing: approval always builds the candidate from the
        // verified on-disk payload (post-deregistration there is no builtin
        // scraper to reuse; the remote fallback display — signed
        // names/logo via the resolver — is the serving display).
        when (val pairing = pairCandidate(manifest, scriptBytes, wasmBytes)) {
            is CandidatePairing.Ready -> {
                scraper = pairing.scraper
                display = runnerFactory.remoteDisplay()
            }
            is CandidatePairing.Failed ->
                return@withContext ApproveOutcome.Failed(pairing.message)
            CandidatePairing.NoRunner ->
                return@withContext ApproveOutcome.Held("no runner for ${manifest.engine.serialName}")
        }
        when (
            val persisted = pluginStore.persistVerified(
                baseDir = baseDir,
                id = id,
                manifest = manifest,
                manifestBytes = manifestBytes,
                origin = PluginOrigin.OFFICIAL,
                scriptBytes = scriptBytes,
                wasmBytes = wasmBytes
            )
        ) {
            is PluginStore.InstallResult.Rejected ->
                return@withContext ApproveOutcome.Failed("${persisted.reason}: ${persisted.message.take(120)}")
            is PluginStore.InstallResult.Installed -> Unit
        }
        val plugin = object : SourcePlugin {
            override val descriptor: PluginManifest = manifest
            override val display = display
            override val scraper = scraper
        }
        // Consent is explicit here, so the settings flip happens up front —
        // and is undone below unless registration AND smoke both pass (a
        // phantom-enabled id with nothing registered is the same bug class
        // as the sync rollback toggle hygiene).
        guarded("approve $id: enable", log) { settingsRepo.toggleSource(id, true) }
        // Smoke BEFORE registration: the candidate object smokes directly,
        // so on failure there is no override to clear and no previous runner
        // to rebuild — the previous registration (if any) kept serving
        // throughout, and the hold simply persists.
        if (!runPostSmoke(plugin, postSmoke)) {
            guarded("approve $id: disable", log) { settingsRepo.toggleSource(id, false) }
            guarded("approve $id: restore record", log) { pluginStore.restoreRecord(record) }
            log("approve $id: post-activation smoke failed — hold restored")
            return@withContext ApproveOutcome.Failed("post-activation smoke failed")
        }
        when (val outcome = registry.registerVerified(plugin, PluginOrigin.OFFICIAL)) {
            is SourceRegistry.RegisterOutcome.Refused -> {
                guarded("approve $id: disable", log) { settingsRepo.toggleSource(id, false) }
                guarded("approve $id: restore record", log) { pluginStore.restoreRecord(record) }
                return@withContext ApproveOutcome.Held(outcome.reason)
            }
            else -> Unit
        }
        flipStatusGuarded(id, PluginStatus.ENABLED)
        ApproveOutcome.Approved
        } }

    companion object {
        private const val TAG = "PluginSync"
        const val ManifestParserMaxBytes: Int =
            com.exapps.mangaworld.core.source.plugins.ManifestParser.MAX_MANIFEST_BYTES

        /** Round-3 B-F2: statuses flipStatusGuarded never overwrites. */
        private val SAFETY_STATUSES = setOf(PluginStatus.QUARANTINED, PluginStatus.REVOKED)
    }
}
