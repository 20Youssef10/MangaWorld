package com.exapps.mangaworld.core.util

/**
 * OVER-07: the ONE header-value encoder for Referer URLs. Percent-encodes
 * non-ASCII (via a [java.net.URI] round-trip) so the value is safe as an
 * HTTP header; on parse failure the raw value is returned with CR/LF
 * stripped (header-injection guard) — the `ChapterDownloadEngine`
 * variant, now canonical for every caller.
 *
 * Previously two copies existed (`ChapterDownloadEngine` stripped CR/LF
 * on fallback; `StellarFlavourKeyFetcher` returned the raw string), so
 * the Stellar key fetch could emit a CR/LF-bearing Referer the download
 * path would have refused to send. Both now delegate here.
 *
 * Pure Kotlin/JDK only: no Android dependencies (JVM-CI-safe).
 */
fun String.encodeForHeader(): String = runCatching {
    val u = java.net.URL(this)
    java.net.URI(u.protocol, u.userInfo, u.host, u.port, u.path, u.query, u.ref)
        .toASCIIString()
}.getOrDefault(this.filter { it != '\r' && it != '\n' })
