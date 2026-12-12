package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTelemetry
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Train A slice-2 Wasm install gate — the mirror of `ScriptPluginLoader`:
 * byte cap + hash pin + module validation/compile, before any execution
 * or registration.
 *
 * - `source.wasm` over [WasmContract.WASM_MAX_BYTES] (freeze Q1, the
 *   `SCRIPT_MAX_BYTES` twin) is refused; the streaming cap discipline
 *   lives at download (`PluginSyncEngine.downloadWasm` + `CappedBytes`
 *   inside the fetcher), this gate re-checks the in-memory size.
 * - `sha256(source.wasm)` must equal the manifest's `wasmSha256`
 *   (lowercase hex); the check runs here AND at sync download/persist —
 *   defense in depth, exactly as for script.
 * - Module shape validation/compile happens in [WasmRunnerFactory.create]
 *   (exports `memory`/`mw_alloc`/`mw_invoke`, import allow-list, memory
 *   cap); shape failures are `ScriptCompileException` install failures,
 *   never later read-path surprises (freeze §1.4).
 *
 * Pure apart from the injected factory — JVM-testable with a fake fetcher
 * inside the runner (see `WasmScraperTest`).
 */
@Singleton
class WasmPluginLoader @Inject constructor(
    private val runnerFactory: WasmRunnerFactory,
    private val telemetry: PluginTelemetry
) {

    fun load(manifest: PluginManifest, wasmBytes: ByteArray): Result<MangaScraper> {
        if (manifest.engine != com.exapps.mangaworld.core.source.plugins.SourceEngine.WASM) {
            return Result.failure(IllegalArgumentException("not a wasm manifest"))
        }
        if (wasmBytes.size > WasmContract.WASM_MAX_BYTES) {
            return Result.failure(
                ScriptException("source.wasm exceeds ${WasmContract.WASM_MAX_BYTES} bytes")
            )
        }
        val expected = manifest.wasmSha256
            ?: return Result.failure(ScriptException("manifest pins no wasm hash"))
        val actual = sha256Hex(wasmBytes)
        if (!actual.equals(expected, ignoreCase = true)) {
            return Result.failure(ScriptException("wasm hash mismatch"))
        }
        return runnerFactory.create(manifest, wasmBytes, expected).fold(
            onSuccess = { runner ->
                Result.success(
                    WasmScraper(
                        sourceId = manifest.id.value,
                        pluginDescriptor = manifest,
                        invoker = runner,
                        telemetry = telemetry
                    )
                )
            },
            onFailure = { e -> Result.failure(e) }
        )
    }

    companion object {
        /** Local mirror of the runner factory's pin helper (see WasmRunner). */
        fun sha256Hex(bytes: ByteArray): String = WasmRunnerFactory.sha256Hex(bytes)

        /**
         * Sibling payload for a manifest URL (`…/plugin.json` →
         * `…/source.wasm`), the `SiblingScriptUrl` rule with the filename
         * swapped (freeze §3.3 site 1; `ScriptPluginLoader.siblingScriptUrl`).
         */
        fun siblingWasmUrl(manifestUrl: String): String? {
            val trimmed = manifestUrl.trim()
            val cut = trimmed.lastIndexOf('/')
            // Must contain a path segment beyond `scheme://host`.
            val schemeEnd = trimmed.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: 0
            if (cut <= schemeEnd) return null
            return trimmed.substring(0, cut + 1) + "source.wasm"
        }
    }
}
