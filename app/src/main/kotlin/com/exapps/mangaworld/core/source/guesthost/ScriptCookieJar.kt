package com.exapps.mangaworld.core.source.scriptshared

import com.exapps.mangaworld.core.data.resolveCookieForUrl
import com.exapps.mangaworld.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cookie port for guest traffic (extracted from the deleted Rhino
 * ScriptFetcher at the 10.0.0 cutover; the WASM bridge consumes it via
 * WasmModule's jar adapter). Re-resolved per hop AFTER hop validation —
 * the previous hop's `Cookie` header is never forwarded to a new host.
 */
fun interface ScriptCookieJar {
    suspend fun cookiesFor(url: String): String?
}

/** Production cookies: the WebView-solver store behind the normal resolvers. */
@Singleton
class SettingsScriptCookieJar @Inject constructor(
    private val settingsRepo: SettingsRepository
) : ScriptCookieJar {
    override suspend fun cookiesFor(url: String): String? = resolveCookieForUrl(settingsRepo, url)
}
