package com.exapps.mangaworld.core.source.wasm

import android.util.Log
import com.exapps.mangaworld.core.di.IoDispatcher
import com.exapps.mangaworld.core.source.script.ScriptCookieJar
import com.exapps.mangaworld.core.source.script.ScriptLogger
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
 * cookie store) but no execution state, dispatcher or logger tag.
 *
 * - One daemon pool of [WasmContract.WASM_THREADS] threads: a wedged guest
 *   thread can never outlive the process, and leaked threads cannot keep
 *   the JVM alive in tests. Interruption (not shutdown) stops a guest —
 *   see `WasmRunner.invoke`.
 * - Logging routes to logcat under the session's `wasm:<id>` tag; tests
 *   inject a recorder instead.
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
    fun provideWasmLogger(): ScriptLogger = ScriptLogger { level, tag, msg ->
        when (level) {
            "warn" -> Log.w(tag, msg)
            "error" -> Log.e(tag, msg)
            "debug" -> Log.d(tag, msg)
            else -> Log.i(tag, msg)
        }
    }

    @Provides
    @Singleton
    fun provideWasmCookieJar(jar: ScriptCookieJar): WasmCookieJar =
        WasmCookieJar { url -> jar.cookiesFor(url) }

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
}
