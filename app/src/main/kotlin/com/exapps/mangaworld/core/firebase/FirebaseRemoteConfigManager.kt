package com.exapps.mangaworld.core.firebase

import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.FirebaseRemoteConfigSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import android.util.Log
import javax.inject.Inject
import com.exapps.mangaworld.core.di.IoDispatcher
import com.exapps.mangaworld.core.util.suspendRunCatching
import javax.inject.Singleton

private const val TAG = "RemoteConfig"

/**
 * Where the in-app update gate sends users who must update (v9.8.0).
 *
 * The app is NOT distributed through Google Play — releases are published as
 * GitHub Releases — so the update CTA has to point at the releases page.
 * `/releases/latest` resolves to the newest published release (the one that
 * carries the fixed images).
 */
const val DEFAULT_UPDATE_URL = "https://github.com/shinzero-code-test/MangaWorldApp/releases/latest"

/**
 * The published in-app update policy (Remote Config).
 *
 * Defaults are deliberately inert: an empty `minSupportedVersion` means "no
 * minimum" and therefore **never blocks**, and an empty `latestVersion`
 * means "nothing newer to offer". A wrong or missing Remote Config value
 * must degrade to "no prompt", never to "the app does not start" — the
 * fleet is large and a bad value would brick every device at once.
 */
data class UpdateGateConfig(
    val minSupportedVersion: String = "",
    val latestVersion: String = "",
    val updateUrl: String = DEFAULT_UPDATE_URL
)

@Singleton
class FirebaseRemoteConfigManager @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    // Injected (not getInstance()) so JVM tests can substitute a fake with
    // faithful defaults/fetch precedence semantics (F1 regression test).
    private val remoteConfig: FirebaseRemoteConfig
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /**
     * Replaceable log sink (same pattern as `BundledPluginLoader.log`): this class
     * is constructed directly by JVM tests with a fake [FirebaseRemoteConfig], and
     * `android.util.Log` throws "not mocked" there — so no log statement in
     * [refresh]/[applyState] may call it directly.
     */
    @Volatile
    // Sink-injected (the JVM suite cannot use android.util.Log: the stub
    // throws "Stub!"). The DEFAULT sink is therefore defensive: a log call
    // during construction (the init block applies the state) must never
    // break a unit test that has not injected its own sink yet.
    internal var log: (String) -> Unit = { line -> runCatching { Log.i(TAG, line) } }

    private val _remoteAlertMessage = MutableStateFlow("")
    val remoteAlertMessage: StateFlow<String> = _remoteAlertMessage.asStateFlow()

    private val _homeLayoutVariant = MutableStateFlow("default")
    val homeLayoutVariant: StateFlow<String> = _homeLayoutVariant.asStateFlow()

    private val _bannedKeywords = MutableStateFlow<Set<String>>(emptySet())
    val bannedKeywords: StateFlow<Set<String>> = _bannedKeywords.asStateFlow()

    /**
     * Phase 2A trust transport: rotation announcements (cross-signed by a
     * currently-trusted key — Remote Config alone can never introduce a key).
     * Raw JSON; merged with the APK-pinned set via [PluginTrust.resolveTrustedKeys].
     */
    private val _pluginRotationJson = MutableStateFlow("")
    val pluginRotationJson: StateFlow<String> = _pluginRotationJson.asStateFlow()

    /**
     * Phase 2B kill-switch transport (fail-closed direction only — installation
     * still requires signatures either way). Raw JSON for [PluginKillSwitch].
     */
    private val _pluginKillSwitchJson = MutableStateFlow("")
    val pluginKillSwitchJson: StateFlow<String> = _pluginKillSwitchJson.asStateFlow()

    fun pluginKillSwitchJson(): String? = _pluginKillSwitchJson.value.ifBlank { null }

    /** Effective verification keys: pinned always, RC additions only when cross-signed. */
    fun pluginTrustedKeys(): Map<String, ByteArray> =
        com.exapps.mangaworld.core.source.plugins.PluginTrust.resolveTrustedKeys(
            rcJson = _pluginRotationJson.value.ifBlank { null }
        )

    /**
     * The published in-app update policy (v9.8.0).
     *
     * Read by `MainActivity` to decide whether this build is still supported
     * (blocking) or merely out of date (a one-shot notice). Kept as a
     * [StateFlow] so the gate re-evaluates when a fetch lands, but the
     * *decision* is made once per process by the UI layer.
     */
    private val _updateGateConfig = MutableStateFlow(UpdateGateConfig())
    val updateGateConfig: StateFlow<UpdateGateConfig> = _updateGateConfig.asStateFlow()

    // Engagement tier thresholds (configurable via Remote Config)
    private val _engagementWarmingMs = MutableStateFlow(900_000L)
    val engagementWarmingMs: StateFlow<Long> = _engagementWarmingMs.asStateFlow()
    private val _engagementActiveMs = MutableStateFlow(3_600_000L)
    val engagementActiveMs: StateFlow<Long> = _engagementActiveMs.asStateFlow()
    private val _engagementAvidMs = MutableStateFlow(36_000_000L)
    val engagementAvidMs: StateFlow<Long> = _engagementAvidMs.asStateFlow()

    init {
        scope.launch {
            // Await both async operations so applyState() reads correct defaults
            remoteConfig.setConfigSettingsAsync(
                FirebaseRemoteConfigSettings.Builder()
                    .setMinimumFetchIntervalInSeconds(3600)
                    .build()
            ).await()
            remoteConfig.setDefaultsAsync(staticDefaults()).await()
            applyState()
        }
    }

    /** RC defaults (stable, non-source set). */
    private fun staticDefaults(): Map<String, Any> = mapOf(
        "home_layout_variant" to "default",
        "community_banned_keywords" to "",
        "remote_alert_message" to "",
        "engagement_tier_warming_ms" to 900000L,
        "engagement_tier_active_ms" to 3600000L,
        "engagement_tier_avid_ms" to 36000000L,
        "plugin_key_rotation" to "",
        "plugin_kill_switch" to "",
        // ── In-app update gate (v9.8.0) ──────────────────────────────────
        // Empty = "no constraint": a missing / un-fetched / typo'd value
        // must never block the app for the whole fleet. `update_url` points
        // at the GitHub Releases page because the app is NOT on Play.
        "min_supported_version" to "",
        "latest_version" to "",
        "update_url" to DEFAULT_UPDATE_URL,
        // Read by a dependency via getValue(), which logs a warning on EVERY launch
        // when the key is absent from both the template and the defaults.
        "enable_push_monitor_broadcast" to false
    )

    suspend fun refresh() {
        // U-13: cancellation-aware — a cancelled refresh must not be reported
        // as "Remote config fetch failed" (which reads as a policy problem).
        suspendRunCatching {
            // Log the FetchStatus: the SDK's minimum-fetch-interval throttle
            // (3600s, set below) is SILENT, so "throttled" and "fetched, value
            // unchanged" are indistinguishable from the outside. A kill-switch
            // that has not landed yet then looks exactly like a policy bug —
            // which is exactly how the 2026-10-18 engine-kill drill stalled.
            val status = remoteConfig.fetchAndActivate().await()
            log("Remote config fetch status: $status")
            applyState()
            // One line per fetch: "RC unreachable → default (no block)" and
            // "the fleet is being pushed off this build" must both be
            // diagnosable on-device without a debugger.
            val gate = _updateGateConfig.value
            log("update gate: min='${gate.minSupportedVersion}' latest='${gate.latestVersion}'")
        }.onFailure { e ->
            log("Remote config fetch failed: ${e.message}")
        }
    }

    private suspend fun applyState() {
        remoteConfig.setDefaultsAsync(staticDefaults()).await()
        _homeLayoutVariant.value = remoteConfig.getString("home_layout_variant").ifBlank { "default" }
        _bannedKeywords.value = remoteConfig.getString("community_banned_keywords")
            .split("\n", ",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()
        _remoteAlertMessage.value = remoteConfig.getString("remote_alert_message")
        _pluginRotationJson.value = remoteConfig.getString("plugin_key_rotation")
        _pluginKillSwitchJson.value = remoteConfig.getString("plugin_kill_switch")
        // ── In-app update gate (v9.8.0) ───────────────────────────────────
        // Blank values are preserved as blanks (not coerced to a version):
        // "no minimum" must stay distinguishable from "minimum = 0".
        _updateGateConfig.value = UpdateGateConfig(
            minSupportedVersion = remoteConfig.getString("min_supported_version").trim(),
            latestVersion = remoteConfig.getString("latest_version").trim(),
            updateUrl = remoteConfig.getString("update_url").trim()
                .ifBlank { DEFAULT_UPDATE_URL }
        )
        // A Remote Config typo must not invert tiers: enforce warming <= active <= avid.
        val tiers = listOf(
            remoteConfig.getLong("engagement_tier_warming_ms"),
            remoteConfig.getLong("engagement_tier_active_ms"),
            remoteConfig.getLong("engagement_tier_avid_ms")
        ).map { it.coerceAtLeast(0) }.sorted()
        _engagementWarmingMs.value = tiers[0]
        _engagementActiveMs.value = tiers[1]
        _engagementAvidMs.value = tiers[2]
    }
}
