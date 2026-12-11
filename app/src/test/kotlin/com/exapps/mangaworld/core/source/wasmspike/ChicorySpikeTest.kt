package com.exapps.mangaworld.core.source.wasmspike

import com.dylibso.chicory.runtime.ChicoryInterruptedException
import com.dylibso.chicory.runtime.ImportFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.WasmFunctionHandle
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.ValType
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 0 (Chicory spike) — JVM evidence only, NOT production code.
 *
 * Full measurements and the go/no-go per gate live in
 * `tmp/plan/chicory-spike-report.md`. Summary of what this suite pins so a
 * future Chicory bump cannot silently regress it:
 *
 * - Gate A (guest contract): Chicory 1.7.5 loads and runs the spike guest
 *   (`mw_alloc` + `mw_invoke(entry, ptr, len)` -> packed `(ptr << 32) | len`
 *   UTF-8 JSON, host imports `mw.mw_log/mw_fetch/mw_select` as counters).
 *   Guest provenance: `guest-lib.rs` in test resources, built with
 *   `rustc 1.100.0`, target `wasm32-unknown-unknown`, sha256 of the shipped
 *   `.wasm` is recorded in the spike report.
 * - Gate B (interruption): an infinite-loop guest (`entry 90`) terminates
 *   promptly on `Thread.interrupt()` — Chicory's interpreter checks
 *   `Thread.currentThread().isInterrupted()` at calls and backward branches
 *   and throws [ChicoryInterruptedException]. Measured on a desktop JVM:
 *   1.4–4.9 ms from interrupt to thread death across three harness runs.
 *   `ExecutorService.shutdown()` alone does NOT stop it (expected Java
 *   semantics); `shutdownNow()` does, via the same interrupt path.
 *   The spin tests below run on daemon threads with bounded joins, so a
 *   regression FAILS this suite instead of hanging CI; a still-spinning
 *   daemon may consume CPU in the worker until the fork ends, which is
 *   the accepted failure mode (never a hung build).
 * - Gate D (memory cap): `Instance.Builder.withMemoryLimits` bounds growth;
 *   `Memory.grow` past the cap returns -1 and leaves pages unchanged.
 *
 * Chicory is wired `testImplementation` ONLY (see `app/build.gradle.kts`):
 * nothing here ships in the APK. API 26 / ART behaviour is explicitly NOT
 * proven by this JVM suite — that is a pending Firebase Test Lab device
 * gate, named in the spike report.
 */
class ChicorySpikeTest {

    private val logCalls = AtomicLong()
    private val fetchCalls = AtomicLong()
    private val selectCalls = AtomicLong()

    private fun guestModule(): WasmModule {
        val stream = javaClass.getResourceAsStream("/wasmspike/spike-guest.wasm")
            ?: error("spike guest wasm missing from test resources")
        return Parser.parse(stream.readBytes())
    }

    private fun hostImports(): ImportValues {
        val logType = FunctionType.of(listOf(ValType.I32, ValType.I32), listOf<ValType>())
        val queryType = FunctionType.of(listOf(ValType.I32, ValType.I32), listOf(ValType.I32))
        return ImportValues.builder()
            .addFunction(
                ImportFunction(
                    "mw",
                    "mw_log",
                    logType,
                    WasmFunctionHandle { _, _ ->
                        logCalls.incrementAndGet()
                        longArrayOf()
                    },
                ),
            )
            .addFunction(
                ImportFunction(
                    "mw",
                    "mw_fetch",
                    queryType,
                    WasmFunctionHandle { _, _ ->
                        fetchCalls.incrementAndGet()
                        longArrayOf(0L)
                    },
                ),
            )
            .addFunction(
                ImportFunction(
                    "mw",
                    "mw_select",
                    queryType,
                    WasmFunctionHandle { _, _ ->
                        selectCalls.incrementAndGet()
                        longArrayOf(0L)
                    },
                ),
            )
            .build()
    }

    private fun newInstance(module: WasmModule, limits: MemoryLimits? = null): Instance {
        val builder = Instance.builder(module).withImportValues(hostImports())
        if (limits != null) {
            builder.withMemoryLimits(limits)
        }
        return builder.build()
    }

    /** Calls mw_invoke(entry, ptr, len) and decodes the packed (ptr<<32)|len result. */
    private fun invoke(instance: Instance, entry: Int, input: ByteArray): String {
        val ptr = instance.export("mw_alloc").apply(input.size.toLong())[0].toInt()
        assertTrue("mw_alloc returned 0 for ${input.size} bytes", ptr != 0)
        instance.memory().write(ptr, input, 0, input.size)
        val packed = instance.export("mw_invoke").apply(entry.toLong(), ptr.toLong(), input.size.toLong())[0]
        val outPtr = (packed ushr 32).toInt()
        val outLen = packed.toInt()
        return instance.memory().readBytes(outPtr, outLen).toString(Charsets.UTF_8)
    }

    @Test
    fun guestContractEntry1EchoesUtf8JsonAndCallsHostStubs() {
        val module = guestModule()
        val instance = newInstance(module)
        val input = "{\"q\":\"Naruto\",\"title\":\"المانجا العربي\"}".toByteArray(Charsets.UTF_8)

        val out = invoke(instance, 1, input)

        assertTrue(out, out.contains("\"entry\":1"))
        assertTrue(out, out.contains("\"input_len\":${input.size}"))
        assertEquals(1, logCalls.get())
        assertEquals(1, fetchCalls.get())
        assertEquals(1, selectCalls.get())
    }

    @Test
    fun guestContractEntry3ExtractsSearchSuggestions() {
        val module = guestModule()
        val instance = newInstance(module)
        val input = ("{\"suggestions\":[{\"value\":\"Naruto Gaiden\",\"data\":\"naruto_gaiden\"}," +
            "{\"value\":\"Naruto\",\"data\":\"naruto_\"}," +
            "{\"value\":\"Naruto: The Whorl within the Spiral\",\"data\":\"naruto-the-whorl-within-the-spiral\"}]}")
            .toByteArray(Charsets.UTF_8)

        val out = invoke(instance, 3, input)

        assertEquals(
            "{\"entry\":3,\"suggestions\":[\"Naruto Gaiden\",\"Naruto\"," +
                "\"Naruto: The Whorl within the Spiral\"],\"count\":3}",
            out,
        )
    }

    /**
     * Gate B encoded. The spin runs on a DAEMON thread and every wait is
     * bounded: if a future Chicory version stops honouring interruption,
     * the assertions below fail (thread alive / wrong outcome) and the
     * suite still completes — CI must never hang on this test.
     */
    @Test
    fun infiniteLoopTerminatesPromptlyOnThreadInterrupt() {
        val module = guestModule()
        val instance = newInstance(module)
        val outcome = AtomicReference("not-run")

        val spinner = Thread {
            try {
                instance.export("mw_invoke").apply(90L, 0L, 0L)
                outcome.set("completed-normally")
            } catch (e: ChicoryInterruptedException) {
                outcome.set("interrupted")
            } catch (t: Throwable) {
                outcome.set("threw-" + t.javaClass.simpleName)
            }
        }
        spinner.isDaemon = true
        spinner.start()
        Thread.sleep(300)
        spinner.interrupt()
        spinner.join(15_000)

        assertFalse("spin thread still alive 15s after interrupt (gate B regression)", spinner.isAlive)
        assertEquals("interrupted", outcome.get())
    }

    /** Gate B, executor form: shutdown() alone must not stop the guest; shutdownNow() must. */
    @Test
    fun infiniteLoopTerminatesOnShutdownNowButNotShutdown() {
        val module = guestModule()
        val instance = newInstance(module)
        val outcome = AtomicReference("not-run")
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "chicory-spike-executor").apply { isDaemon = true }
        }
        try {
            val future = executor.submit<Unit> {
                try {
                    instance.export("mw_invoke").apply(90L, 0L, 0L)
                    outcome.set("completed-normally")
                } catch (e: ChicoryInterruptedException) {
                    outcome.set("interrupted")
                }
            }
            Thread.sleep(300)

            executor.shutdown()
            assertFalse(
                "shutdown() alone stopped the spin (unexpected; it must not interrupt)",
                executor.awaitTermination(700, TimeUnit.MILLISECONDS),
            )

            executor.shutdownNow()
            assertTrue(
                "spin still running 10s after shutdownNow (gate B regression)",
                executor.awaitTermination(10, TimeUnit.SECONDS),
            )
            assertEquals("interrupted", outcome.get())
            future.cancel(false)
        } finally {
            executor.shutdownNow()
        }
    }

    /** Gate D encoded: an explicit MemoryLimits cap refuses growth past the cap. */
    @Test
    fun memoryLimitsCapRefusesGrowthPastMaximum() {
        val module = guestModule()
        val initial = module.memorySection().get().getMemory(0).limits().initialPages()
        val instance = newInstance(module, MemoryLimits(initial, initial + 2))

        assertEquals(initial, instance.memory().pages())
        assertEquals(initial, instance.memory().grow(1))
        assertEquals(initial + 1, instance.memory().pages())
        assertEquals(-1, instance.memory().grow(5))
        assertEquals("refused grow must not change page count", initial + 1, instance.memory().pages())
    }
}
