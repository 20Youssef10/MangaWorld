package com.exapps.mangaworld.core.source.plugins

import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import com.exapps.mangaworld.domain.repository.SettingsRepository
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 3 runner pairing: turns a VERIFIED manifest into a serving [MangaScraper].
 *
 * - MADARA / MANGAREADER → [DescriptorScraper] (signed baseUrl + listPath +
 *   selector deviations over the shared theme engines).
 * - SCRIPT → [ScriptPluginLoader]-built sandbox runner (needs the verified
 *   `source.js` bytes; hash re-checked at load).
 * - WASM → [WasmPluginLoader]-built Chicory runner (needs the verified
 *   `source.wasm` bytes; hash re-checked at load — Train A slice 2).
 * - ASTRO / API / CUSTOM → null. No generic runners exist for those engines
 *   (builtins there are bespoke Kotlin); remote payloads naming them stay
 *   retained-but-unregistered until runners land. Returning null (instead of
 *   throwing) keeps the sync outcome typed as deferral, not failure.
 *
 * Only ever called with manifests that passed signature + schema + compat.
 * This moves no trust — it builds runners.
 */
@Singleton
class PluginRunnerFactory @Inject constructor(
    private val client: OkHttpClient,
    private val settingsRepo: SettingsRepository,
    private val scriptLoader: ScriptPluginLoader,
    /**
     * Nullable-with-default so existing manual (test) constructions keep
     * compiling unchanged; Hilt always supplies the real loader (its own
     * `@Inject` constructor). When null, [createWasm] fails closed with a
     * typed failure instead of pairing a runner it cannot build safely.
     */
    private val wasmLoader: WasmPluginLoader? = null,
    /**
     * App-side Stellar key store for flavour-reader descriptors (Wave 3).
     * Nullable-with-default so existing manual (test) constructions keep
     * compiling unchanged; Hilt always supplies the real singleton (its own
     * `@Singleton` + `@Inject` constructor) — the SAME instance
     * `StellarDecryptInterceptor` reads keys from. Passed to every
     * descriptor unconditionally: only a manifest carrying
     * `stellarFlavourReader=true` ever touches it (the base class's flavour
     * gate controls use), so non-stellar descriptors are unaffected.
     */
    private val stellarKeyStore: StellarKeyStore? = null
) {

    /** Descriptor runner, or null when the engine has no generic runner. */
    fun createDescriptor(manifest: PluginManifest): MangaScraper? = try {
        when (manifest.engine) {
            SourceEngine.MADARA, SourceEngine.MANGAREADER ->
                DescriptorScraper(manifest, client, settingsRepo, stellarKeyStore = stellarKeyStore)
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Script runner. Null = wrong engine (defer); failure = bytes rejected
     * (hash/cap/compile — the sync layer records a rejection, not a deferral).
     */
    fun createScript(manifest: PluginManifest, scriptBytes: ByteArray?): Result<MangaScraper>? {
        if (manifest.engine != SourceEngine.SCRIPT) return null
        if (scriptBytes == null) {
            return Result.failure(IllegalStateException("script payload missing"))
        }
        return scriptLoader.load(manifest, scriptBytes)
    }

    /**
     * Wasm runner (Train A slice 2, freeze §4.1). Same contract as
     * [createScript]: null = wrong engine (deferral — consent holds and
     * deferral paths upstream depend on this null, never an exception);
     * failure = bytes rejected by the load gate (cap/pin/shape).
     */
    fun createWasm(manifest: PluginManifest, wasmBytes: ByteArray?): Result<MangaScraper>? {
        if (manifest.engine != SourceEngine.WASM) return null
        if (wasmBytes == null) {
            return Result.failure(IllegalStateException("wasm payload missing"))
        }
        val loader = wasmLoader
            ?: return Result.failure(IllegalStateException("wasm loader not configured"))
        return loader.load(manifest, wasmBytes)
    }

    /**
     * Last-resort display for registry-served remote ids (no APK resources).
     * Names resolve from the manifest (`SourceDisplayResolver` prefers the
     * manifest map, falling back here only when it lacks the locale);
     * `logoRes = 0` renders the letter-avatar fallback.
     */
    fun remoteDisplay(): SourceDisplay = SourceDisplay(
        nameRes = R.string.source_unknown,
        logoRes = 0
    )
}
