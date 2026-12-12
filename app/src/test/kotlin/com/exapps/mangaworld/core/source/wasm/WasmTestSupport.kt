package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * Shared scaffolding for the Train A slice-1 Wasm tests. Everything runs on
 * plain JVM CI: Chicory is pure Java, Jsoup is host-side, the fetcher is a
 * fake — the same discipline as `ScriptTestSupport`.
 *
 * The guest fixture is the v2 contract guest (`wasm-contract-guest-lib.rs`
 * in test resources, rustc 1.100.0, `wasm32-unknown-unknown`; sha256 of the
 * shipped bytes is computed at runtime, never hardcoded). It supersedes the
 * Phase 0 spike guest on packing order (freeze §1.2 governs). The raw-API
 * `ChicorySpikeTest` was deleted in slice 7: its gate assertions (contract
 * echo, interrupt behaviour) are covered through `ChicoryGuestEngine` by
 * `WasmRunnerTest`, and Chicory is now test-engine-only.
 * The fixture's `engine` field below is SCRIPT only because the manifest
 * schema has no WASM engine yet (slice 2) — the slice-1 runner never reads
 * it; manifest here supplies baseUrl / effectiveHosts / quotas to the
 * bridge session exactly as slice 2 will.
 */
object WasmTestSupport {

    val logs = mutableListOf<Triple<String, String, String>>()
    val logger = ScriptLogger { level, tag, msg -> logs += Triple(level, tag, msg) }

    fun clearLogs() = logs.clear()

    fun manifest(
        id: String = "wasmpilot",
        baseUrl: String = "https://wasm.example",
        allowedHosts: Set<String> = setOf("wasm.example", "cdn.wasm.example"),
        timeoutMs: Int = 15_000,
        maxResponseMb: Int = 10
    ) = PluginManifest(
        id = SourceId(id),
        version = 1,
        minAppVersion = "9.0.0",
        issuedAt = "2026-09-25T00:00:00Z",
        // Slice-1 fixture only: the runner ignores the engine field (the
        // WASM schema field arrives in slice 2). SCRIPT keeps every
        // currently-validating constructor honest.
        bridgeApi = 1,
        names = mapOf("ar" to "واسم", "en" to "WasmPilot"),
        logo = null,
        engine = SourceEngine.SCRIPT,
        engineApi = 1,
        baseUrl = baseUrl,
        requiresVerification = false,
        enabledByDefault = false,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = allowedHosts,
        timeoutMs = timeoutMs,
        maxResponseMb = maxResponseMb,
        scriptSha256 = "0".repeat(64),
        signatureKeyId = "test"
    )

    class FakeWasmFetcher(
        val bodies: MutableMap<String, ByteArray> = mutableMapOf(),
        var defaultStatus: Int = 200,
        var defaultHeaders: Map<String, String> = emptyMap()
    ) : WasmFetcher {

        data class Seen(
            val method: String,
            val url: String,
            val body: ByteArray?,
            val headers: Map<String, String>,
            val allowedHosts: Set<String>
        )

        val seen = mutableListOf<Seen>()

        override suspend fun fetch(
            method: String,
            url: String,
            body: ByteArray?,
            headers: Map<String, String>,
            maxBytes: Long,
            timeoutMs: Int,
            allowedHosts: Set<String>
        ): WasmFetcher.Response {
            seen += Seen(method, url, body, headers, allowedHosts)
            val bytes = bodies[url] ?: ByteArray(0)
            if (bytes.size > maxBytes) throw AssertionError("test double: budget bypassed")
            return WasmFetcher.Response(defaultStatus, defaultHeaders, bytes)
        }
    }

    fun session(
        manifest: PluginManifest = manifest(),
        fetcher: WasmFetcher = FakeWasmFetcher(),
        logger: ScriptLogger = this.logger
    ) = WasmBridgeSession(manifest, fetcher, logger)

    fun guestBytes(): ByteArray {
        val stream = javaClass.getResourceAsStream("/wasmspike/wasm-contract-guest.wasm")
            ?: error("contract guest wasm missing from test resources")
        return stream.readBytes()
    }

    fun guestSha256(): String = WasmRunnerFactory.sha256Hex(guestBytes())

    /** Real 2-thread daemon dispatcher, mirroring the production pool shape. */
    fun newDispatcher(): CoroutineDispatcher =
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "wasm-test").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    fun newRunner(
        manifest: PluginManifest = manifest(),
        fetcher: WasmFetcher,
        dispatcher: CoroutineDispatcher
    ): WasmRunner {
        // JVM tests run the Chicory test engine (slice 7): identical bridge
        // semantics, production backend is WAMR (device-proven only).
        val factory = WasmRunnerFactory(dispatcher, fetcher, logger, ChicoryGuestEngineFactory())
        return factory.create(manifest, guestBytes(), guestSha256()).getOrThrow()
    }
}
