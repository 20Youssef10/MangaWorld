package com.exapps.mangaworld.core.source

/**
 * Thrown when a source fetch is gated by a Cloudflare challenge: the
 * presentation layer routes [domain]/[targetUrl] to the WebView solver.
 * Lives in the source layer (not `core.data`) because the guest host
 * throws it and the presentation catch sites only need the typed signal.
 */
class CloudflareChallengeException(
    val domain: String,
    val targetUrl: String,
    message: String = "Cloudflare challenge required for $domain"
) : RuntimeException(message)
