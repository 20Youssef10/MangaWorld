package com.exapps.mangaworld.core.data

import com.exapps.mangaworld.core.util.CookieCache
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * NET-12: host → itself + every parent up to the top private domain.
 * Internal so SourcesViewModel can compute the full clear set (called
 * fully-qualified there to keep the presentation→core.data import census).
 */
internal fun domainCandidates(domain: String): List<String> {
    val normalized = domain.lowercase().trim().trim('.')
    if (normalized.isBlank()) return emptyList()

    // OkHttp 5 Android loads its public-suffix list from APK assets via
    // the AndroidX-Startup-initialised Platform (AssetPublicSuffixList);
    // without an applicationContext (local JVM unit tests) that throws
    // IllegalStateException instead of returning null. Degrade to the
    // null path (walk to the last label) rather than fail the lookup.
    val topPrivateDomain =
        runCatching { "https://$normalized".toHttpUrlOrNull()?.topPrivateDomain() }.getOrNull()

    val result = mutableListOf<String>()
    var current = normalized
    while (current.isNotBlank()) {
        result += current
        if (current == topPrivateDomain) break
        val next = current.substringAfter('.', "")
        if (next.isBlank() || next == current) break
        current = next
    }
    return result
}

suspend fun resolveCookieForDomain(settingsRepo: SettingsRepository, domain: String): String? {
    CookieCache.get(domain)?.takeIf { it.isNotBlank() }?.let { return it }

    for (candidate in domainCandidates(domain)) {
        settingsRepo.getCookies(candidate).first()?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return null
}

suspend fun resolveCookieForUrl(settingsRepo: SettingsRepository, url: String): String? {
    val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
    if (host.isBlank()) return null
    return resolveCookieForDomain(settingsRepo, host)
}
