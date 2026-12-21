package com.exapps.mangaworld.core.source.sync

/**
 * D8 sweep reporting extracted from PluginSyncEngine (behaviour-preserving): the
 * per-id outcome lines + Gate-0 aggregate telemetry. `log`/`telemetry` are passed per
 * call so the engine's test-replaceable log sink keeps working.
 */
internal object PluginSyncSweepReporter {

    /**
     * D8 sweep report: the per-id outcome lines + the Gate-0 aggregate
     * telemetry, emitted from a [kotlinx.coroutines.NonCancellable] block so a
     * screen-leaving cancellation can never eat the bookkeeping (the caller
     * may already be cancelled — every suspend call inside would otherwise
     * throw immediately).
     */
    suspend fun emitSweepReport(
        result: PluginSyncEngine.SyncResult,
        durationMs: Long,
        log: (String) -> Unit,
        telemetry: com.exapps.mangaworld.core.source.plugins.PluginTelemetry
    ) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            kotlinx.coroutines.withTimeout(30_000L) {
                logOutcomeLines(result, log)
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
    private fun logOutcomeLines(result: PluginSyncEngine.SyncResult, log: (String) -> Unit) {
        val counts = result.outcomes.values
            .groupingBy { it.code }
            .eachCount()
        result.outcomes.forEach { (id, outcome) ->
            if (outcome !is PluginSyncEngine.EntryOutcome.UpToDate) {
                // v9.1.7: terminal outcomes carry the gate reason in the
                // outcome itself — log it. (The 9.1.6 manonga Rejected was
                // undiagnosable from the code alone; the reason names the fix.)
                val detail = when (outcome) {
                    is PluginSyncEngine.EntryOutcome.Rejected -> " ${outcome.reason.take(160)}"
                    is PluginSyncEngine.EntryOutcome.Skipped -> " ${outcome.reason.take(160)}"
                    is PluginSyncEngine.EntryOutcome.Failed -> " ${outcome.reason.take(160)}"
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

    private fun reportOf(result: PluginSyncEngine.SyncResult, durationMs: Long) =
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
                .filterValues { it is PluginSyncEngine.EntryOutcome.Failed }
                .keys.take(10).toList(),
            rejectedIds = result.outcomes
                .filterValues { it is PluginSyncEngine.EntryOutcome.Rejected }
                .keys.take(10).toList(),
            revocations = result.revocationsApplied,
            evictedVersions = result.evictedVersions,
            durationMs = durationMs
        )
}
