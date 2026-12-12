package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger

/**
 * Shared manifest scaffolding for plugin-contract tests. (The Rhino sandbox
 * scaffolding that lived here — ScriptContextFactory, bridge sessions, fake
 * script fetcher — was deleted with the engine at the 10.0.0 cutover; the
 * wasm suites use WasmTestSupport instead.)
 */
object ScriptTestSupport {

    val logs = mutableListOf<Triple<String, String, String>>()
    val logger = ScriptLogger { level, tag, msg -> logs += Triple(level, tag, msg) }

    fun clearLogs() = logs.clear()

    fun manifest(
        id: String = "scriptpilot",
        engine: SourceEngine = SourceEngine.SCRIPT,
        baseUrl: String = "https://script.example",
        allowedHosts: Set<String> = setOf("script.example", "cdn.script.example"),
        timeoutMs: Int = 15_000,
        maxResponseMb: Int = 10,
        bridgeApi: Int? = 1,
        scriptSha256: String? = "0".repeat(64),
        config: Map<String, String> = emptyMap()
    ) = PluginManifest(
        id = SourceId(id),
        version = 1,
        minAppVersion = "9.0.0",
        issuedAt = "2026-09-25T00:00:00Z",
        bridgeApi = bridgeApi,
        names = mapOf("ar" to "سكربت", "en" to "Script"),
        logo = null,
        engine = engine,
        engineApi = 1,
        baseUrl = baseUrl,
        requiresVerification = false,
        enabledByDefault = false,
        requiresPermission = false,
        config = config,
        apiPaths = emptyMap(),
        allowedHosts = allowedHosts,
        timeoutMs = timeoutMs,
        maxResponseMb = maxResponseMb,
        scriptSha256 = scriptSha256,
        signatureKeyId = "test"
    )

}
