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
const val DEFAULT_UPDATE_URL = "https://github.com/20Youssef10/MangaWorld/releases/latest"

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

    /**
     * Wave-1F (FE-06): control-signed kill-switch envelope transport
     * (`plugin_kill_switch_signed`). Read-only addition — the legacy
     * `plugin_kill_switch` key above is never reshaped (old builds would
     * read an envelope as a valid empty policy). Present-valid supersedes
     * legacy in `PluginKillSwitch.resolveResult`; present-invalid fails
     * closed there.
     */
    private val _pluginKillSwitchSignedJson = MutableStateFlow("")
    val pluginKillSwitchSignedJson: StateFlow<String> = _pluginKillSwitchSignedJson.asStateFlow()

    fun pluginKillSwitchSignedJson(): String? = _pluginKillSwitchSignedJson.value.ifBlank { null }

    /**
     * Wave-1F (FE-05): control-signed key-revocation transport
     * (`plugin_key_revocation_signed`, `PluginTrust.parseKeyRevocationResult`).
     */
    private val _pluginKeyRevocationSignedJson = MutableStateFlow("")
    val pluginKeyRevocationSignedJson: StateFlow<String> = _pluginKeyRevocationSignedJson.asStateFlow()

    fun pluginKeyRevocationSignedJson(): String? = _pluginKeyRevocationSignedJson.value.ifBlank { null }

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

    /**
     * RC defaults (stable, non-source set): only the update gate and the two
     * signed-distribution transports remain app-facing Remote Config.
     * `community_banned_keywords` is deliberately NOT seeded here — the app
     * no longer reads it; server-side moderation (`lib/moderation.ts` in the
     * dashboard) reads the same live parameter with the Admin SDK.
     */
    private fun staticDefaults(): Map<String, Any> = mapOf(
        "plugin_key_rotation" to "",
        "plugin_kill_switch" to "",
        "plugin_kill_switch_signed" to "",
        "plugin_key_revocation_signed" to "",
        // ── In-app update gate (v9.8.0) ──────────────────────────────────
        // Empty = "no constraint": a missing / un-fetched / typo'd value
        // must never block the app for the whole fleet. `update_url` points
        // at the GitHub Releases page because the app is NOT on Play.
        "min_supported_version" to "",
        "latest_version" to "",
        "update_url" to DEFAULT_UPDATE_URL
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
        _pluginRotationJson.value = remoteConfig.getString("plugin_key_rotation")
        _pluginKillSwitchJson.value = remoteConfig.getString("plugin_kill_switch")
        _pluginKillSwitchSignedJson.value = remoteConfig.getString("plugin_kill_switch_signed")
        _pluginKeyRevocationSignedJson.value = remoteConfig.getString("plugin_key_revocation_signed")
        // ── In-app update gate (v9.8.0) ───────────────────────────────────
        // Blank values are preserved as blanks (not coerced to a version):
        // "no minimum" must stay distinguishable from "minimum = 0".
        _updateGateConfig.value = UpdateGateConfig(
            minSupportedVersion = remoteConfig.getString("min_supported_version").trim(),
            latestVersion = remoteConfig.getString("latest_version").trim(),
            updateUrl = remoteConfig.getString("update_url").trim()
                .ifBlank { DEFAULT_UPDATE_URL }
        )
    }
}
