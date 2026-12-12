package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.data.resolveCookieForDomain
import com.exapps.mangaworld.core.data.resolveCookieForUrl
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

interface MangaScraper {
    /** Stable source id (== stored sourceId, descriptor id, registry key). */
    val sourceId: String

    /**
     * Phase 2A migration hook: the verified manifest driving this scraper, when the
     * plugin was installed from signed JSON (pilots, then remote descriptors in 2B).
     * Null for classic builtins whose metadata still comes from code. The plugin
     * wrapper ([SourcePlugin.descriptor]) is authoritative — this is the scraper-side
     * view for engine code that only holds a [MangaScraper].
     */
    val pluginDescriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest?
        get() = null

    suspend fun getHomeData(): Result<HomeData>
    suspend fun getMangaDetail(slug: String): Result<MangaDetail>
    suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>>
    suspend fun searchManga(query: String, page: Int = 1): Result<List<MangaItem>>
    suspend fun getMangaByGenre(genre: String, page: Int = 1): Result<List<MangaItem>>
    suspend fun browseManga(
        page: Int = 1,
        genre: String? = null,
        status: MangaStatus? = null,
        type: MangaType? = null,
        sortBy: SortBy = SortBy.LATEST
    ): Result<List<MangaItem>> = when {
        genre != null -> getMangaByGenre(genre, page)
        page == 1 -> getPopularManga()
        else -> Result.success(emptyList())
    }
    suspend fun getPopularManga(): Result<List<MangaItem>>
    suspend fun getGenres(): Result<List<String>>
}

class CloudflareChallengeException(
    val domain: String,
    val targetUrl: String,
    message: String = "Cloudflare challenge required for $domain"
) : RuntimeException(message)

/**
 * Server-gated chapter (coin lock, shortlink wall, `status:"locked"` chapter payload).
 * Stable token message, translated at render time like download error codes — readers
 * must stop at the lock UI, never attempt purchase/unlock flows.
 */
class ChapterLockedException : RuntimeException("locked")

/** Non-Cloudflare HTTP failure from a source (4xx/5xx) — surfaced instead of parsed-as-content. */
class SourceHttpException(val code: Int, val url: String) :
    RuntimeException("HTTP $code from $url")

abstract class BaseScraperImpl(
    protected val client: OkHttpClient,
    override val sourceId: String,
    protected val defaultBaseUrl: String,
    protected val settingsRepo: SettingsRepository,
    override val pluginDescriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest? = null
) : MangaScraper {

    /**
     * Origin for this source: the code/signed-manifest default. Always build
     * entry-point URLs, Referers and Jsoup base URIs from this. A domain move
     * ships with the app (or a new signed plugin version), never via Remote
     * Config.
     */
    protected val resolvedBaseUrl: String
        get() = defaultBaseUrl

    /**
     * Cleartext upgrade for DECLARED hosts (fleet 9.9.x azora trace:
     * `UnknownServiceException: CLEARTEXT communication to azorafly.com`).
     * Base URLs are https by construction, but scraped absolute hrefs can
     * carry `http://` for the same host — and `usesCleartextTraffic=false`
     * makes every such fetch fail on device. For a host this source declares
     * (its resolved
     * base host + signed manifest effectiveHosts), rewrite the scheme to
     * https; foreign http URLs are left untouched (they fail per-resource
     * downstream exactly as before, never silently rewritten to a host
     * that may not serve TLS).
     */
    private fun declaredHosts(): Set<String> {
        val hosts = mutableSetOf<String>()
        runCatching { java.net.URI(resolvedBaseUrl).host }
            .getOrNull()?.let { hosts += it.lowercase() }
        pluginDescriptor?.effectiveHosts?.forEach { hosts += it.lowercase() }
        return hosts
    }

    private fun upgradeHttpForDeclaredHost(url: String): String {
        if (!url.startsWith("http://")) return url
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return url
        return if (host in declaredHosts()) "https://" + url.removePrefix("http://") else url
    }

    protected suspend fun fetchDocument(url: String, extraHeaders: Map<String, String> = emptyMap()): Document =
        withContext(Dispatchers.IO) {
            // Defensive trim: stored chapter URLs written before the
            // extraction-side trims (or by other paths) can carry padding;
            // trim centrally here without touching redirect/host-gate
            // semantics downstream (the gate sees the same canonical URL).
            val effectiveUrl = upgradeHttpForDeclaredHost(url.trim())
            // Strict URI parsing throws on non-ASCII/space characters that are
            // perfectly legal for OkHttp — guard it so scraped Arabic hrefs don't
            // become hard failures (M-review; root amplifier of genre bugs).
            val domain = runCatching { java.net.URI(effectiveUrl).host }
                .getOrNull()
                ?: resolvedBaseUrl.removePrefix("https://").removePrefix("http://")
            val cookies = resolveCookieForUrl(settingsRepo, effectiveUrl)

            val requestBuilder = Request.Builder()
                .url(effectiveUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ar,en;q=0.9")
                .header("Referer", resolvedBaseUrl + "/")
                .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }

            if (!cookies.isNullOrBlank()) {
                requestBuilder.header("Cookie", cookies)
            }

            val request = requestBuilder.build()

            val call = client.newCall(request)
            // U-18: coroutine cancellation must abort the blocking call — use
            // the Job's invokeOnCancellation via a launched handler instead of
            // the internal CancellableContinuation overload (kotlinx 1.8+ marks
            // the latter internal: currentCoroutineContext().invokeOnCancellation
            // does not compile from app code).
            currentCoroutineContext()[kotlinx.coroutines.Job]
                ?.invokeOnCompletion { cause -> if (cause is CancellationException) runCatching { call.cancel() } }
            val response = call.execute()
            val body: String
            val code: Int
            try {
                body = response.body?.string() ?: ""
                code = response.code
                val headers = response.headers
                val doc = Jsoup.parse(body, effectiveUrl)
                val title = doc.title().lowercase()
                // Narrowed (v9.5.9, review 2026-11-07): the previous matcher fired on
                // passive embeds that ship on normal pages (RUM jsd/main.js via
                // /cdn-cgi/, Turnstile comment widgets via challenges.cloudflare.com
                // / cf-turnstile, bot cookie __cf_bm, ordinary JS word "orchestrate").
                // A challenge gates content: the cf-mitigated header (strongest), an
                // interstitial title, or the live challenge marker __cf_chl_ that
                // only appears in the interstitial body. The challenges-host
                // substring is scanned only after passive embed constructs
                // (script/link/comments) are stripped — see isCloudflareChallenge.
                // U-22: 403/503 is a WEAK signal alone — a non-CF 403 (IP ban,
                // rate-limit) must not route to the solver. It counts only with
                // a CF marker (header/title/body).
                val isCf = isCloudflareChallenge(code, title, body, headers["cf-mitigated"])
                if (isCf) {
                    throw CloudflareChallengeException(resolvedBaseUrl.removePrefix("https://").removePrefix("http://"), url)
                }
                // Server error bodies used to be parsed as content → silent empty results.
                // Fail loudly so repositories can fall back to cache instead.
                if (code >= 400) {
                    throw SourceHttpException(code, url.takeWhile { it != '?' })
                }
                return@withContext doc
            } finally {
                response.close()
            }
        }

    protected fun String.absoluteUrl(base: String = resolvedBaseUrl): String {
        val t = trim()
        return when {
            // http:// for a declared host is upgraded (cleartext can never
            // load on device); foreign http passes through untouched.
            t.startsWith("http://") -> upgradeHttpForDeclaredHost(t)
            t.startsWith("https://") -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> "$base$t"
            // Explicit: callers must filter data: URIs before persisting;
            // never absolutize them into a bogus https://host/data:... URL.
            t.startsWith("data:") -> t
            t.isBlank() -> t
            else -> "$base/$t"
        }
    }

    /**
     * Canonical lazy-image preference: data-src/data-lazy-src first, then
     * abs:src, then src — skipping any base64 `data:` placeholder at each
     * step. Returns null when no usable URL exists. Use this from every
     * chapter-page path instead of hand-rolling the order per file.
     */
    protected fun org.jsoup.nodes.Element.preferredImageUrl(): String? {
        val dataSrc = attr("data-src").ifEmpty { attr("data-lazy-src") }.trim()
        if (dataSrc.isNotBlank() && !dataSrc.startsWith("data:")) return dataSrc
        val absSrc = attr("abs:src").trim()
        if (absSrc.isNotBlank() && !absSrc.startsWith("data:")) return absSrc
        val src = attr("src").trim()
        if (src.isNotBlank() && !src.startsWith("data:")) return src
        return null
    }

    /**
     * First candidate of `data-srcset`/`srcset` (trimmed, non-`data:`), for
     * lazy themes that expose the cover only as a srcset. A leading `data:`
     * candidate poisons the comma split, so such values yield null outright.
     */
    protected fun org.jsoup.nodes.Element.srcsetImageUrl(): String? {
        val raw = attr("data-srcset").ifEmpty { attr("srcset") }.trim()
        if (raw.isBlank() || raw.startsWith("data:")) return null
        return raw.split(",").firstNotNullOfOrNull { part ->
            part.trim().split(Regex("\\s+")).firstOrNull()
                ?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        }
    }

    /**
     * Cover-grade image URL for an `<img>`: [preferredImageUrl], falling back
     * to the first srcset candidate, with the Madara lazy placeholder file
     * (`dflazy.jpg`) and reader placeholders rejected as unusable — a
     * placeholder `src` must never win over the real asset in `data-srcset`.
     */
    protected fun org.jsoup.nodes.Element.usableCoverUrl(): String? {
        fun usable(u: String?): String? = u?.takeIf {
            it.isNotBlank() && !it.startsWith("data:") &&
                !it.contains("dflazy", ignoreCase = true) &&
                !it.contains("readerarea", ignoreCase = true)
        }
        return usable(preferredImageUrl()) ?: usable(srcsetImageUrl())
    }

    /**
     * `og:image`, then `twitter:image` (trimmed, non-`data:`) — the detail
     * cover fallback when no `<img>` selector yields a usable URL. Returns
     * the raw attribute value; callers absolutize it.
     */
    protected fun org.jsoup.nodes.Document.metaImageUrl(): String? {
        val selectors = listOf(
            "meta[property=og:image]",
            "meta[name=twitter:image]"
        )
        for (sel in selectors) {
            val raw = selectFirst(sel)?.attr("content")?.trim()
            if (!raw.isNullOrBlank() && !raw.startsWith("data:")) return raw
        }
        return null
    }

    protected fun String.cleanText() = trim().replace("\\s+".toRegex(), " ")

    /**
     * Encodes a URL so it only contains ASCII characters, making it safe to use
     * as an HTTP header value (e.g. Referer). Non-ASCII path/query chars (Arabic,
     * CJK, etc.) are percent-encoded; already-ASCII URLs are returned unchanged.
     */
    protected fun String.encodeForHeader(): String = runCatching {
        val u = java.net.URL(this)
        java.net.URI(u.protocol, u.userInfo, u.host, u.port, u.path, u.query, u.ref)
            .toASCIIString()
    }.getOrDefault(this)

    protected fun String.encodeForUrl(): String = replace(" ", "%20")

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"

        private const val challengesHost = "challenges.cloudflare.com"
    }

    protected suspend fun getCookiesForDomain(url: String): String? = resolveCookieForUrl(settingsRepo, url)

    // open (Train A slice 3): DescriptorScraper overrides to apply the
    // manifest imageRefererPolicy axis; every builtin keeps this body.
    protected open suspend fun buildImageHeaders(imageUrl: String, referer: String): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        val safeReferer = referer.encodeForHeader()
        if (safeReferer.isNotBlank()) headers["Referer"] = safeReferer

        val imageDomain = runCatching { java.net.URI(imageUrl).host }.getOrNull().orEmpty()
        if (imageDomain.isNotBlank()) {
            resolveCookieForDomain(settingsRepo, imageDomain)
                ?.takeIf { it.isNotBlank() }
                ?.let { headers["Cookie"] = it }
        }
        return headers
    }

    protected open fun remoteSelector(key: String, default: String): String = default

    /**
     * U-24: shared scraper envelope — cancellation-aware (via [suspendRunCatching])
     * + telemetry on failure. All scraper Result paths should build on this.
     * CF challenges are rethrown (callers route to the solver), never logged
     * as generic failures.
     */
    protected suspend fun <T> guarded(stage: String, block: suspend () -> T): Result<T> =
        suspendRunCatching(block).onFailure { e ->
            if (e !is CloudflareChallengeException) ScraperTelemetry.logFailure(sourceId, stage, e)
        }

    /**
     * U-24: probe-loop unification — `runCatching { fetchDocument }.getOrNull()`
     * appeared at 3+ sites with slightly different CF handling. Returns the
     * first document that loads, or null when every probe failed (CF returns
     * null here; callers that must surface CF should use [guarded] instead).
     */
    protected suspend fun probeDocument(url: String): Document? =
        suspendRunCatching { fetchDocument(url) }.getOrNull()

    /** First-success probe across [urls] in order; null when all fail. */
    protected suspend fun probeFirst(urls: List<String>): Document? {
        for (u in urls) {
            val d = probeDocument(u)
            if (d != null) return d
        }
        return null
    }

    // Passive-embed constructs stripped before the challenges.cloudflare.com
    // scan: ordinary pages ship Turnstile via a script src / dns-prefetch
    // link / comment, none of which gates content (CI 48831334385: live
    // 3asq.online pages routed to the solver by embed alone).
    private val htmlCommentRegex = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val scriptBlockRegex =
        Regex("<script\\b[^>]*>.*?</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val linkTagRegex = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)

    private fun stripPassiveEmbeds(body: String): String = body
        .replace(htmlCommentRegex, "")
        .replace(scriptBlockRegex, "")
        .replace(linkTagRegex, "")

    /**
     * U-22 helper — single CF heuristic site. `code` alone never triggers;
     * status 403/503 counts only together with a CF marker.
     *
     * Signal discipline (each pre-existing true-positive path preserved):
     * - `cf-mitigated: challenge` header (strongest);
     * - interstitial TITLE phrases (title-scoped, as before);
     * - `__cf_chl_` anywhere in the RAW body — the live challenge runtime
     *   token. It appears in the interstitial's inline scripts and never
     *   in passive embeds, so it is scanned before any stripping (stripping
     *   scripts first would delete exactly this signal);
     * - `challenges.cloudflare.com` in the body AFTER passive embed
     *   constructs (script blocks, link tags, HTML comments) are stripped.
     *   A bare host substring must not fire: normal pages embed Turnstile
     *   passively. A genuine interstitial still references the host
     *   outside those constructs (iframe/form), on top of the signals
     *   above — and the stripped scan keeps the historical
     *   body-marker-only true positive for host references in content.
     */
    internal fun isCloudflareChallenge(
        code: Int,
        title: String,
        body: String,
        cfMitigatedHeader: String? = null
    ): Boolean {
        val cfMitigated = cfMitigatedHeader?.lowercase() == "challenge"
        val t = title.lowercase()
        if (cfMitigated ||
            t.contains("just a moment") ||
            t.contains("attention required") ||
            t.contains("access denied")
        ) {
            return true
        }
        if (body.contains("__cf_chl_", ignoreCase = true)) return true
        if (!body.contains(challengesHost, ignoreCase = true)) return false
        return stripPassiveEmbeds(body).contains(challengesHost, ignoreCase = true)
    }
}
