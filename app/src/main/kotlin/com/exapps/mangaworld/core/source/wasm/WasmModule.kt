package com.exapps.mangaworld.core.source.wasm

import android.util.Log
import com.exapps.mangaworld.core.di.IoDispatcher
import com.exapps.mangaworld.core.source.scriptshared.ScriptCookieJar
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.scriptshared.SettingsScriptCookieJar
import com.exapps.mangaworld.core.source.sync.PluginSyncClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.Executors
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.OkHttpClient

/** Dedicated pool for Wasm guest execution — never the shared IO pool (freeze Q4). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class WasmDispatcher

/**
 * Train A slice-1 Wasm bindings — the twin of `ScriptModule`, deliberately
 * separate: the two engines share contracts (quotas, fetcher discipline,
 * cookie store) but no execution state or dispatcher. Logging deliberately
 * shares `ScriptModule`'s single `ScriptLogger` binding: the logger is a
 * stateless (level, tag, msg) router, and the `wasm:<id>` vs `script:<id>`
 * distinction is the tag supplied at call sites, not provider state — a
 * second binding for the same type would be a Dagger duplicate.
 *
 * - One daemon pool of [WasmContract.WASM_THREADS] threads: a wedged guest
 *   thread can never outlive the process, and leaked threads cannot keep
 *   the JVM alive in tests. Termination (not shutdown) stops a guest —
 *   see `WasmRunner.invoke`. FE-22: the pool stays at 2 (owner-deferred
 *   raise); `WasmRunner` now samples queue-wait vs execute time per call
 *   (`PluginTelemetry.logWasmQueueWait`, wired via `WasmRunnerFactory`'s
 *   injected telemetry) so a future raise is a measurement, not a guess.
 *   A wedged guest is abandoned after a bounded cleanup (FE-03), so one
 *   bad guest occupies at most its own pool thread.
 * - Production guest execution is [WamrGuestEngineFactory] (JNI/WAMR);
 *   Chicory is test-only since slice 7 (API 26 cannot initialise it).
 * - Logging routes via the shared `ScriptLogger` binding to logcat under
 *   the session's `wasm:<id>` tag; tests inject a recorder instead.
 * - The production fetcher reuses the distribution OkHttp client
 *   (`@PluginSyncClient`, redirect-disabled) and the existing solver
 *   cookie jar, adapted through [WasmCookieJar] so resolve-per-hop order
 *   is identical to the script engine's.
 *
 * Nothing provides a `MangaScraper` from here yet: pairing lives in slice 2.
 */
@Module
@InstallIn(SingletonComponent::class)
object WasmModule {

    @Provides
    @Singleton
    @WasmDispatcher
    fun provideWasmDispatcher(): CoroutineDispatcher =
        Executors.newFixedThreadPool(WasmContract.WASM_THREADS) { runnable ->
            Thread(runnable, "wasm-engine").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    @Provides
    @Singleton
    fun provideWasmCookieJar(jar: ScriptCookieJar): WasmCookieJar =
        WasmCookieJar { url -> jar.cookiesFor(url) }

    // Bindings relocated from the deleted ScriptModule at the 10.0.0 Rhino
    // deletion: the wasm engine is now the only consumer of both ports.
    @Provides
    @Singleton
    fun provideScriptCookieJar(impl: SettingsScriptCookieJar): ScriptCookieJar = impl

    @Provides
    @Singleton
    fun provideScriptLogger(): ScriptLogger = ScriptLogger { level, tag, msg ->
        when (level) {
            "warn" -> Log.w(tag, msg)
            "error" -> Log.e(tag, msg)
            "debug" -> Log.d(tag, msg)
            else -> Log.i(tag, msg)
        }
    }

    @Provides
    @Singleton
    fun provideOkHttpWasmFetcher(
        @PluginSyncClient client: OkHttpClient,
        cookieJar: WasmCookieJar,
        @IoDispatcher io: CoroutineDispatcher
    ): OkHttpWasmFetcher = OkHttpWasmFetcher(client, cookieJar, io)

    @Provides
    @Singleton
    fun provideWasmFetcher(impl: OkHttpWasmFetcher): WasmFetcher = impl

    /** Production guest backend: WAMR via JNI (slice 7). */
    @Provides
    @Singleton
    fun provideGuestEngineFactory(): GuestEngineFactory = WamrGuestEngineFactory()
}
