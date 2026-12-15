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
import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptCompileException
import com.exapps.mangaworld.core.source.scriptshared.ScriptQuotaExceededException
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import java.util.stream.Collectors
import kotlinx.coroutines.CancellationException

/**
 * JVM test engine (Train A slice 7): the pre-swap Chicory execution path,
 * moved verbatim out of the production `WasmRunner` so the slice-1/2 JVM
 * suites keep exercising the identical bridge/session semantics on CI.
 *
 * Chicory is TEST-ONLY since slice 7: it cannot initialise on API 26
 * (`java.lang.invoke.VarHandle` fails to resolve in ByteBufferMemory,
 * ByteArrayMemory and OpcodeImpl — see
 * `tmp/plan/phase0-decision-record.md`). Production executes WAMR via
 * [WamrGuestEngine]; this engine proves the contract logic, not the
 * production backend (the device gate proves that, on API 26/30/34).
 *
 * Known divergence from production: no fuel/instruction metering (Chicory
 * has no counter in the used API surface; timeout here is interrupt-only,
 * exactly as the slice-1 spike measured).
 */
internal class ChicoryGuestEngine(
    private val module: WasmModule,
    private val initialPages: Int,
    private val maxGuestMemoryPages: Int = WasmContract.WASM_MAX_GUEST_MEMORY_PAGES
) : GuestEngine {

    // FE-04: executing threads keyed by the runner-allocated token, so
    // onTimeout(token) interrupts ONLY that call's thread (the former
    // set-wide interrupt was the test twin of production terminate-all).
    private val executingThreads = java.util.concurrent.ConcurrentHashMap<Long, Thread>()
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onTimeout(token: Long) {
        executingThreads[token]?.interrupt()
    }

    override fun terminateAll() {
        executingThreads.values.toList().forEach { it.interrupt() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) terminateAll()
    }

    override fun invokeGuest(entryId: Int, ctxBytes: ByteArray, session: WasmBridgeSession, token: Long): ByteArray {
        if (closed.get()) throw CancellationException("wasm engine closed")
        val self = Thread.currentThread()
        executingThreads[token] = self
        try {
            return invokeGuestInternal(entryId, ctxBytes, session)
        } catch (e: ChicoryInterruptedException) {
            throw CancellationException("wasm interrupted")
        } finally {
            executingThreads.remove(token)
            Thread.interrupted()
        }
    }

    private fun invokeGuestInternal(entryId: Int, ctxBytes: ByteArray, session: WasmBridgeSession): ByteArray {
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
            return trapResultOrThrow(
                session, entryId,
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
        return try {
            instance.memory().readBytes(outPtr, outLen)
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: Exception) {
            throw ScriptResultException("wasm result read failed (${e.javaClass.simpleName})")
        }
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
        decodeGuestUtf8(guestBytes(instance, ptrRaw, lenRaw))
            ?: throw ScriptBridgeException("guest string is not valid UTF-8")

    /** Len-0 guest strings arrive as the empty string (never an error). */
    private fun guestStringOrEmpty(instance: Instance, ptrRaw: Long, lenRaw: Long): String =
        if (lenRaw.toInt() == 0) "" else guestString(instance, ptrRaw, lenRaw)



}

/** Chicory-backed [GuestEngineFactory] for JVM tests (see class KDoc). */
internal class ChicoryGuestEngineFactory : GuestEngineFactory {

    override fun load(manifest: PluginManifest, wasmBytes: ByteArray): GuestEngine {
        val module = try {
            Parser.parse(wasmBytes)
        } catch (e: Exception) {
            throw ScriptCompileException(
                "wasm module failed to parse (${e.javaClass.simpleName}: ${e.message?.take(160)})"
            )
        }
        validateModule(module)?.let { problem ->
            throw ScriptCompileException(problem)
        }
        val initial = module.memorySection().get().getMemory(0).limits().initialPages()
        return ChicoryGuestEngine(module, initial)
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

}
