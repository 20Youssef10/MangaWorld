package com.exapps.mangaworld.core.source.wasm

import com.dylibso.chicory.runtime.ChicoryInterruptedException
import com.dylibso.chicory.runtime.ImportFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.WasmFunctionHandle
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.ExternalType
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.ValType
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.script.ScriptBridgeException
import com.exapps.mangaworld.core.source.script.ScriptCompileException
import com.exapps.mangaworld.core.source.script.ScriptException
import com.exapps.mangaworld.core.source.script.ScriptLogger
import com.exapps.mangaworld.core.source.script.ScriptQuotaExceededException
import com.exapps.mangaworld.core.source.script.ScriptResultException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Collectors
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * `WasmRunner` — Chicory-backed execution of one signed `source.wasm` guest
 * under the frozen ABI (`tmp/plan/wasm-contract-freeze.md` §1; runtime choice
 * per `tmp/plan/phase0-decision-record.md`).
 *
 * Slice-1 scope (Train A foundation): this runner is **not** a
 * `MangaScraper` and is not wired into `PluginRunnerFactory`, the manifest
 * schema, sync or the loader — slice 2 owns pairing and the DTO validators.
 * What it does own, completely:
 *
 * - module parsed/validated ONCE at [WasmRunnerFactory.create] (byte cap +
 *   sha256 pin + export/import shape gate), instantiated FRESH per call —
 *   no guest globals, document handles or bridge counters can leak between
 *   calls (freeze §1.1; pinned by test);
 * - explicit guest-memory limits on every instance (freeze Q15 provisional
 *   128 MiB) — Chicory's module-default ceiling is never used;
 * - the seven `mw_*` host imports over a per-call [WasmBridgeSession],
 *   speaking the freeze's packed `(ptr, len)` form (bits 0–31 ptr,
 *   32–63 len) and error sentinels;
 * - wall-clock timeout by thread interruption (below), result copy-out
 *   bounded by [WasmContract.WASM_MAX_RESULT_BYTES], strict UTF-8 + strict
 *   JSON (duplicate keys rejected) result check. DTO mapping/validators
 *   are slice 2 and deliberately absent here.
 *
 * Termination (spike gate B, `tmp/plan/chicory-spike-report.md`): Chicory's
 * interpreter checks `Thread.currentThread().isInterrupted()` at calls and
 * backward branches and throws [ChicoryInterruptedException]. The runner
 * therefore interrupts the executing guest thread itself on timeout or
 * caller cancellation (structured cancellation cannot preempt blocking
 * guest code, and a job-completion handler would deadlock waiting for the
 * spinning guest). `ExecutorService.shutdown()` alone would NOT do this
 * (it never interrupts a running task) — `shutdownNow()` works only
 * because it interrupts. The interrupt flag is cleared before the pooled
 * thread is released, or the next call on that thread would be born
 * interrupted.
 */
/**
 * The runner seam `WasmScraper` invokes through (Train A slice 2): the
 * production implementation is [WasmRunner]; tests fake it with canned
 * result JSON so DTO mapping is exercised through the real shared
 * validators without a guest binary. This is a test seam, not a second
 * runtime — the runtime swap point remains `WasmRunner` itself.
 */
interface WasmEntryInvoker {
    suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String
}

class WasmRunner internal constructor(
    val manifest: PluginManifest,
    private val module: WasmModule,
    private val dispatcher: CoroutineDispatcher,
    private val fetcher: WasmFetcher,
    private val logger: ScriptLogger,
    /** Guest-memory ceiling in pages; production default is the freeze Q15 cap. */
    private val maxGuestMemoryPages: Int = WasmContract.WASM_MAX_GUEST_MEMORY_PAGES
) : WasmEntryInvoker {
    private val initialPages: Int =
        module.memorySection().get().getMemory(0).limits().initialPages()

    /**
     * Runs one entry: fresh instance, `ctxJson` laid out via the guest's own
     * `mw_alloc`, `mw_invoke` result copied out and JSON-checked.
     *
     * @param entryId freeze §1.2 id (0–5); anything else is a bridge error
     *   (the host never legitimately passes an out-of-range id).
     * @param timeoutMs wall-clock budget (freeze Q7; slice 2 passes
     *   `manifest.timeoutMs`, schema-validated 1,000–120,000 there).
     * @return the guest's result JSON text, unvalidated beyond strict
     *   UTF-8/JSON (DTO validation is slice 2). The optional `genres`
     *   entry trapping with no recorded import error returns `"[]"`
     *   (freeze §1.4 empty-list degradation).
     * @throws CancellationException on caller cancellation or timeout —
     *   propagated, never wrapped (freeze §1.4; TimeoutCancellationException
     *   is a CancellationException).
     */
    override suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String = coroutineScope {
        if (!WasmContract.isKnownEntry(entryId)) {
            throw ScriptBridgeException("unknown wasm entry id $entryId")
        }
        if (timeoutMs <= 0) {
            throw ScriptBridgeException("wasm timeoutMs must be positive")
        }
        val ctxBytes = ctxJson.toByteArray(Charsets.UTF_8)
        val guestThread = AtomicReference<Thread?>(null)
        // The guest runs as a sibling async child: withTimeout below cancels
        // only the await, never the guest thread (structured cancellation
        // cannot preempt blocking code). On timeout OR caller cancellation
        // we therefore interrupt the executing thread ourselves and wait —
        // in NonCancellable — for it to unwind before propagating. A bare
        // job.invokeOnCompletion handler would deadlock here: completion
        // handlers fire only after children finish, which a spinning guest
        // never does. ExecutorService.shutdown() is equally useless (it
        // never interrupts a running task); interruption is the mechanism
        // (spike gate B), shutdownNow() works only because it interrupts.
        val deferred = async(dispatcher) {
            guestThread.set(Thread.currentThread())
            try {
                executeGuest(entryId, ctxBytes)
            } catch (e: ChicoryInterruptedException) {
                throw CancellationException("wasm interrupted")
            } finally {
                guestThread.set(null)
                // Clear a delivered interrupt so the pooled thread is
                // reusable: Chicory leaves the flag set when it throws.
                Thread.interrupted()
            }
        }
        try {
            withTimeout(timeoutMs.toLong()) { deferred.await() }
        } catch (e: CancellationException) {
            guestThread.get()?.interrupt()
            try {
                withContext(NonCancellable) { deferred.await() }
            } catch (cleanup: Exception) {
                // The interrupted guest unwinding (its CancellationException)
                // or a simultaneous script failure: either way the original
                // cancellation below is the outcome that propagates.
            }
            throw e
        } finally {
            if (deferred.isActive) {
                guestThread.get()?.interrupt()
                deferred.cancel()
            }
        }
    }

    private fun executeGuest(entryId: Int, ctxBytes: ByteArray): String {
        val session = WasmBridgeSession(manifest, fetcher, logger)
        val instance = try {
            Instance.builder(module)
                .withImportValues(importValues(session))
                // Explicit cap on EVERY instance (freeze Q15). Never the
                // Chicory default: an unconfigured module ceiling of
                // 32,767 pages (2 GiB logical) must not reach a guest.
                .withMemoryLimits(MemoryLimits(initialPages, maxGuestMemoryPages))
                .build()
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            throw ScriptCompileException(
                "wasm instantiate failed (${e.javaClass.simpleName}: ${e.message?.take(120)})"
            )
        }

        val ctxPtr = try {
            instance.export("mw_alloc").apply(ctxBytes.size.toLong())[0].toInt()
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            throw ScriptResultException("wasm trap allocating ctx (${e.javaClass.simpleName})")
        }
        if (ctxPtr == 0) {
            // Freeze §1.4: mw_alloc refusal under the memory cap is a quota failure.
            throw ScriptQuotaExceededException(
                "wasm guest memory cap reached allocating ctx (${ctxBytes.size} bytes)"
            )
        }
        try {
            instance.memory().write(ctxPtr, ctxBytes, 0, ctxBytes.size)
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            throw ScriptResultException("wasm ctx write failed (${e.javaClass.simpleName})")
        }

        val packed = try {
            instance.export("mw_invoke").apply(
                entryId.toLong(),
                ctxPtr.toLong(),
                ctxBytes.size.toLong()
            )[0]
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            val code = session.lastImportErrorCode
            if (code != 0) {
                throw WasmContract.exceptionForCode(
                    code,
                    "wasm guest trapped after import error $code"
                )
            }
            if (entryId == WasmContract.ENTRY_GENRES) {
                // Freeze §1.4: the optional genres entry trapping/absent
                // degrades to an empty list. Caller cancellation has
                // already escaped above as ChicoryInterruptedException.
                return "[]"
            }
            throw ScriptResultException(
                "wasm guest trapped (${e.javaClass.simpleName}: ${e.message?.take(160)})"
            )
        }

        // Freeze §1.2 packing: bits 0..31 = ptr, bits 32..63 = len.
        val outPtr = packed.toInt()
        val outLen = (packed ushr 32).toInt()
        if (outPtr == 0) {
            val code = session.lastImportErrorCode
            if (code != 0) {
                throw WasmContract.exceptionForCode(code, "wasm guest failed in import $code")
            }
            throw ScriptResultException("wasm returned a null result")
        }
        if (outLen < 0 || outLen > WasmContract.WASM_MAX_RESULT_BYTES) {
            throw ScriptResultException("wasm result too large ($outLen bytes)")
        }
        val limit = instance.memory().pages() * 65536
        if (outPtr < 0 || outPtr.toLong() + outLen > limit) {
            throw ScriptResultException("wasm result out of bounds")
        }
        val bytes = try {
            instance.memory().readBytes(outPtr, outLen)
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            throw ScriptResultException("wasm result read failed (${e.javaClass.simpleName})")
        }
        val text = decodeUtf8Strict(bytes)
            ?: throw ScriptResultException("wasm result is not valid UTF-8")
        validateJson(text)
        return text
    }

    // ─── Host imports (freeze §1.3) ──────────────────────────────────────────

    private fun importValues(session: WasmBridgeSession): ImportValues {
        val stringPair = listOf(ValType.I32, ValType.I32)
        fun fnType(params: List<ValType>, returns: List<ValType>) = FunctionType.of(params, returns)
        val packedType = fnType(stringPair + stringPair + stringPair + stringPair, listOf(ValType.I64))

        return ImportValues.builder()
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_FETCH,
                    packedType,
                    WasmFunctionHandle { instance, args ->
                        hostPacked(session) {
                            val method = guestString(instance, args[0], args[1])
                            val url = guestStringOrEmpty(instance, args[2], args[3])
                            val bodyLen = args[5].toInt()
                            val body = if (bodyLen == 0) {
                                ByteArray(0)
                            } else {
                                guestBytes(instance, args[4], args[5])
                            }
                            val headersJson = guestStringOrEmpty(instance, args[6], args[7])
                            val headers = session.parseHeadersJson(headersJson)
                            val bytes = session.fetch(method, url, body, headers)
                            allocPacked(instance, bytes)
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_PARSE,
                    fnType(stringPair + stringPair, listOf(ValType.I32)),
                    WasmFunctionHandle { instance, args ->
                        hostInt(session) {
                            val html = guestStringOrEmpty(instance, args[0], args[1])
                            // Length 0 = guest omitted the base (freeze §1.3):
                            // the session defaults to the manifest baseUrl.
                            val base = if (args[3].toInt() == 0) {
                                null
                            } else {
                                guestString(instance, args[2], args[3])
                            }
                            session.parse(html, base).toLong()
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_SELECT_TEXT,
                    fnType(listOf(ValType.I32) + stringPair, listOf(ValType.I64)),
                    WasmFunctionHandle { instance, args ->
                        hostPacked(session) {
                            val handle = handleArg(args[0])
                            val selector = guestStringOrEmpty(instance, args[1], args[2])
                            val encoded = session.encodeStringArray(session.selectText(handle, selector))
                            allocPacked(instance, encoded.toByteArray(Charsets.UTF_8))
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_SELECT_ATTR,
                    fnType(listOf(ValType.I32) + stringPair + stringPair, listOf(ValType.I64)),
                    WasmFunctionHandle { instance, args ->
                        hostPacked(session) {
                            val handle = handleArg(args[0])
                            val selector = guestStringOrEmpty(instance, args[1], args[2])
                            val attr = guestStringOrEmpty(instance, args[3], args[4])
                            val encoded = session.encodeStringArray(session.selectAttr(handle, selector, attr))
                            allocPacked(instance, encoded.toByteArray(Charsets.UTF_8))
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_SELECT_HTML,
                    fnType(listOf(ValType.I32) + stringPair, listOf(ValType.I64)),
                    WasmFunctionHandle { instance, args ->
                        hostPacked(session) {
                            val handle = handleArg(args[0])
                            val selector = guestStringOrEmpty(instance, args[1], args[2])
                            val encoded = session.encodeStringArray(session.selectHtml(handle, selector))
                            allocPacked(instance, encoded.toByteArray(Charsets.UTF_8))
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_RESOLVE_URL,
                    fnType(listOf(ValType.I32) + stringPair, listOf(ValType.I64)),
                    WasmFunctionHandle { instance, args ->
                        hostPacked(session) {
                            val resolved = session.resolveUrl(
                                handleArg(args[0]),
                                guestStringOrEmpty(instance, args[1], args[2])
                            )
                            allocPacked(instance, resolved.toByteArray(Charsets.UTF_8))
                        }
                    }
                )
            )
            .addFunction(
                ImportFunction(
                    WasmContract.IMPORT_MODULE,
                    WasmContract.IMPORT_LOG,
                    fnType(stringPair + stringPair, listOf(ValType.I32)),
                    WasmFunctionHandle { instance, args ->
                        hostInt(session) {
                            val level = if (args[1].toInt() == 0) null else guestString(instance, args[0], args[1])
                            val msg = guestStringOrEmpty(instance, args[2], args[3])
                            session.log(level, msg)
                            0L
                        }
                    }
                )
            )
            .build()
    }

    // ─── Host-call plumbing ──────────────────────────────────────────────────

    /**
     * Runs a packed-returning import body; translates refusals into the
     * freeze error sentinel `(ptr = 0, len = code)` and records the code.
     * Cancellation and guest interruption always propagate.
     */
    private fun hostPacked(session: WasmBridgeSession, block: () -> LongArray): LongArray =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: ScriptException) {
            val code = WasmContract.codeForException(e)
            session.recordImportError(code)
            longArrayOf(code.toLong() shl 32)
        } catch (e: Exception) {
            session.recordImportError(WasmContract.MW_ERR_BRIDGE)
            longArrayOf(WasmContract.MW_ERR_BRIDGE.toLong() shl 32)
        }

    /** Runs an i32-returning import body; failures return `-code`. */
    private fun hostInt(session: WasmBridgeSession, block: () -> Long): LongArray =
        try {
            longArrayOf(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: ScriptException) {
            val code = WasmContract.codeForException(e)
            session.recordImportError(code)
            longArrayOf(-code.toLong())
        } catch (e: Exception) {
            session.recordImportError(WasmContract.MW_ERR_BRIDGE)
            longArrayOf(-WasmContract.MW_ERR_BRIDGE.toLong())
        }

    private fun handleArg(raw: Long): Int = raw.toInt()

    /** Copies [bytes] into guest memory via the guest's own `mw_alloc` (freeze §1.2/§1.3). */
    private fun allocPacked(instance: Instance, bytes: ByteArray): LongArray {
        val ptr = instance.export("mw_alloc").apply(bytes.size.toLong())[0].toInt()
        if (ptr == 0) {
            // Allocation refusal under the guest cap is a quota error (freeze §1.4).
            throw ScriptQuotaExceededException("wasm guest allocation failed (${bytes.size} bytes)")
        }
        instance.memory().write(ptr, bytes, 0, bytes.size)
        // Freeze packing: bits 0..31 = ptr, bits 32..63 = len.
        return longArrayOf((bytes.size.toLong() shl 32) or (ptr.toLong() and 0xFFFF_FFFFL))
    }

    private fun guestBytes(instance: Instance, ptrRaw: Long, lenRaw: Long): ByteArray {
        val ptr = ptrRaw.toInt()
        val len = lenRaw.toInt()
        val limit = instance.memory().pages() * 65536
        if (len < 0 || ptr < 0 || ptr.toLong() + len > limit) {
            throw ScriptBridgeException("guest string out of bounds")
        }
        return try {
            instance.memory().readBytes(ptr, len)
        } catch (e: Exception) {
            throw ScriptBridgeException("guest string unreadable")
        }
    }

    private fun guestString(instance: Instance, ptrRaw: Long, lenRaw: Long): String =
        decodeUtf8Strict(guestBytes(instance, ptrRaw, lenRaw))
            ?: throw ScriptBridgeException("guest string is not valid UTF-8")

    /** Len-0 guest strings arrive as the empty string (never an error). */
    private fun guestStringOrEmpty(instance: Instance, ptrRaw: Long, lenRaw: Long): String =
        if (lenRaw.toInt() == 0) "" else guestString(instance, ptrRaw, lenRaw)

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }

    /**
     * Slice-1 result check: strict JSON parse with duplicate keys rejected
     * (freeze §1.6 decoder rules). DTO mapping/validators are slice 2.
     */
    private fun validateJson(text: String) {
        try {
            val factory = JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            ObjectMapper(factory).readTree(text)
        } catch (e: Exception) {
            throw ScriptResultException("wasm result is not valid JSON")
        }
    }
}

/**
 * Builds [WasmRunner]s: byte cap + sha256 pin + module shape validation,
 * failing fast at create (the install/load gate, freeze §1.4) — the mirror
 * of `ScriptRunnerFactory.create`'s compile-once-fail-fast shape. Hash
 * pinning here is defence in depth beside the slice-2 loader (which owns
 * the manifest's `wasmSha256` field); the runner accepts the expected hash
 * as a parameter because that field does not exist yet.
 *
 * Shape gate (freeze §1.1/§1.2): exports `memory`, `mw_alloc (i32)->i32`,
 * `mw_invoke (i32,i32,i32)->i64`; imports a subset of the seven `mw_*`
 * functions and nothing else; declared initial memory within the Q15 cap.
 */
@Singleton
class WasmRunnerFactory @Inject constructor(
    @WasmDispatcher private val dispatcher: CoroutineDispatcher,
    private val fetcher: WasmFetcher,
    private val logger: ScriptLogger
) {

    fun create(
        manifest: PluginManifest,
        wasmBytes: ByteArray,
        expectedSha256: String
    ): Result<WasmRunner> {
        if (wasmBytes.isEmpty()) {
            return Result.failure(ScriptException("source.wasm is empty"))
        }
        if (wasmBytes.size > WasmContract.WASM_MAX_BYTES) {
            return Result.failure(
                ScriptException("source.wasm exceeds ${WasmContract.WASM_MAX_BYTES} bytes")
            )
        }
        val actual = sha256Hex(wasmBytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            return Result.failure(ScriptException("wasm hash mismatch"))
        }
        val module = try {
            Parser.parse(wasmBytes)
        } catch (e: Exception) {
            return Result.failure(
                ScriptCompileException(
                    "wasm module failed to parse (${e.javaClass.simpleName}: ${e.message?.take(160)})"
                )
            )
        }
        validateModule(module)?.let { problem ->
            return Result.failure(ScriptCompileException(problem))
        }
        return Result.success(WasmRunner(manifest, module, dispatcher, fetcher, logger))
    }

    /** Returns a human-readable load-gate problem, or null when the shape is right. */
    private fun validateModule(module: WasmModule): String? {
        val exports = module.exportSection()
        var hasMemory = false
        var allocOk = false
        var invokeOk = false
        val importFunctionCount = module.importSection().count(ExternalType.FUNCTION)
        for (i in 0 until exports.exportCount()) {
            val e = exports.getExport(i)
            when (e.name()) {
                "memory" -> if (e.exportType() == ExternalType.MEMORY) hasMemory = true
                "mw_alloc" -> allocOk = e.exportType() == ExternalType.FUNCTION &&
                    functionTypeOf(module, e.index(), importFunctionCount) ==
                    FunctionType.of(listOf(ValType.I32), listOf(ValType.I32))
                "mw_invoke" -> invokeOk = e.exportType() == ExternalType.FUNCTION &&
                    functionTypeOf(module, e.index(), importFunctionCount) ==
                    FunctionType.of(listOf(ValType.I32, ValType.I32, ValType.I32), listOf(ValType.I64))
            }
        }
        if (!hasMemory) return "wasm module does not export memory"
        if (!allocOk) return "wasm module does not export mw_alloc (i32)->i32"
        if (!invokeOk) return "wasm module does not export mw_invoke (i32,i32,i32)->i64"

        val imports = module.importSection().stream().collect(Collectors.toList())
        for (imp in imports) {
            if (imp.importType() != ExternalType.FUNCTION ||
                imp.module() != WasmContract.IMPORT_MODULE ||
                imp.name() !in WasmContract.ALLOWED_IMPORTS
            ) {
                return "wasm import not in contract: ${imp.module()}.${imp.name()}"
            }
        }

        val memorySection = module.memorySection().orElse(null)
            ?: return "wasm module declares no memory"
        val initial = memorySection.getMemory(0).limits().initialPages()
        if (initial > WasmContract.WASM_MAX_GUEST_MEMORY_PAGES) {
            return "wasm module initial memory ($initial pages) exceeds cap " +
                WasmContract.WASM_MAX_GUEST_MEMORY_PAGES
        }
        return null
    }

    private fun functionTypeOf(module: WasmModule, exportIndex: Int, importFunctionCount: Int): FunctionType? {
        val definedIndex = exportIndex - importFunctionCount
        if (definedIndex < 0) return null
        val typeIndex = module.functionSection().getFunctionType(definedIndex)
        return module.typeSection().getType(typeIndex)
    }

    companion object {
        /**
         * Local mirror of `ScriptPluginLoader.sha256Hex` (plugins) — the same
         * duplication `ScriptScraper` already carries (ScriptRunner.kt:532):
         * the loader's pin helper is the canonical one; this copy keeps the
         * runner free of a loader dependency in slice 1. Slice 2 should
         * unify on one helper when the loader gains its Wasm twin.
         */
        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
