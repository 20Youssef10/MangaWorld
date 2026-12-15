package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.data.resolveCookieForUrl
import com.exapps.mangaworld.core.source.plugins.CappedBytes
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Shared app-side Stellar flavour-reader key fetch, extracted from
 * the deleted `MangaReaderBaseScraper.fetchCdnKey` plus the nonce
 * regexes that lived in its `flavourChapterPages` — behaviour-identical (same multipart
 * `flavor_cdn_get_key` POST, same solver-cookie attach via
 * [resolveCookieForUrl] — the store `fetchDocument` uses — same
 * [StellarCrypto.KEY_BYTES] length check; failures throw for the caller
 * to swallow, [CancellationException] always propagates).
 *
 * The one live flavour route funnels through here:
 * - WASM guest: `WasmScraper.getChapterPages` fetches the chapter
 *   document app-side first ([fetchChapterDocument], over its
 *   host-gated client) because the guest must never see key material —
 *   then calls [fetchKeyIntoStore], then invokes the guest.
 *
 * Keys stay app-side by construction: the fetched per-chapter key goes
 * only into [StellarKeyStore] (read by the Coil decrypt interceptor via
 * the image Referer) — never into DTOs, config, or any guest/WASM
 * payload. Instances are cheap and stateless beyond their (immutable)
 * base URL + settings repo, so callers may construct one per use.
 */
open class StellarFlavourKeyFetcher(
    private val baseUrl: String,
    private val settingsRepo: SettingsRepository
) {

    /** Nonce inputs extracted from a flavour chapter document. */
    internal data class NonceInputs(
        val chapterId: String?,
        val cdnNonce: String?,
        val ajaxNonce: String?
    )

    /**
     * The nonce regexes formerly inline in `flavourChapterPages`:
     * `chapterId` (script literal, `[data-chapter-id]` fallback),
     * `cdnNonce`, and the ajax `nonce`. Pure document inspection — no
     * network, no store access.
     */
    internal fun extractNonceInputs(doc: Document): NonceInputs {
        val scripts = doc.select("script").map { it.html() }
        val chapterId = scripts.firstNotNullOfOrNull { html ->
            Regex("""chapterId\s*[:=]\s*["']?(\d+)""").find(html)?.groupValues?.get(1)
        } ?: doc.selectFirst("[data-chapter-id]")?.attr("data-chapter-id")?.ifBlank { null }
        val cdnNonce = scripts.firstNotNullOfOrNull { html ->
            Regex("""cdnNonce\s*[:=]\s*["']([^"']+)""").find(html)?.groupValues?.get(1)
        }
        val ajaxNonce = scripts.firstNotNullOfOrNull { html ->
            Regex("""["']nonce["']\s*:\s*["']([^"']+)""").find(html)?.groupValues?.get(1)
        }
        return NonceInputs(chapterId, cdnNonce, ajaxNonce)
    }

    /**
     * Extracts the nonce inputs from [doc] and, when both required
     * inputs are present, fetches the per-chapter key and stores it in
     * [store] under [chapterUrl]. Returns true when a key was stored,
     * false when the document carries no usable nonce inputs (no POST
     * is made — the caller's slot-return / guest-invoke proceeds
     * keyless, exactly as the descriptor base path did). Throws on any
     * key-endpoint deviation (non-JSON, refused, bad key bytes) for the
     * caller to swallow; cancellation propagates.
     *
     * Store-before-return is the contract: callers must not surface the
     * chapter pages until this has completed, because the Coil decrypt
     * interceptor reads [store] when the `.bin` images load.
     */
    open suspend fun fetchKeyIntoStore(
        client: OkHttpClient,
        store: StellarKeyStore,
        chapterUrl: String,
        doc: Document
    ): Boolean {
        val inputs = extractNonceInputs(doc)
        val chapterId = inputs.chapterId
        val cdnNonce = inputs.cdnNonce
        if (chapterId.isNullOrBlank() || cdnNonce.isNullOrBlank()) return false
        store.put(chapterUrl, fetchCdnKey(client, chapterId, cdnNonce, inputs.ajaxNonce, chapterUrl))
        return true
    }

    /**
     * App-side chapter-document fetch for the WASM flavour trigger —
     * the minimal `fetchDocument` essentials (solver cookies via
     * [resolveCookieForUrl], chapter-path Referer, Jsoup parse, U-18
     * cancellation-aborts-the-call wiring) this route needs to extract
     * nonce inputs. It deliberately does NOT replicate `fetchDocument`'s
     * Cloudflare/status throwing: the document is consumed only for
     * nonce extraction, so an interstitial or error body simply yields
     * no nonce inputs ([fetchKeyIntoStore] returns false) and the guest
     * — which re-fetches the same URL authoritatively over the bridge —
     * surfaces any real failure itself.
     */
    open suspend fun fetchChapterDocument(client: OkHttpClient, chapterUrl: String): Document =
        withContext(Dispatchers.IO) {
            // Defensive trim, mirroring fetchDocument's stored-URL guard.
            val effectiveUrl = chapterUrl.trim()
            val cookies = resolveCookieForUrl(settingsRepo, effectiveUrl)
            val request = Request.Builder()
                .url(effectiveUrl)
                .header("User-Agent", SCRAPER_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ar,en;q=0.9")
                .header("Referer", "$baseUrl/")
                .apply { if (!cookies.isNullOrBlank()) header("Cookie", cookies) }
                .build()
            val call = client.newCall(request)
            // U-18 (fetchDocument parity): coroutine cancellation must
            // abort the blocking call, not merely discard its result.
            currentCoroutineContext()[kotlinx.coroutines.Job]
                ?.invokeOnCompletion { cause -> if (cause is CancellationException) runCatching { call.cancel() } }
            // MW-NET-04: bounded read — an unbounded .string() here let a
            // broken/looping origin drive heap growth (OOM is an Error the
            // caller cannot swallow). Over-cap throws CappedBytes.TooLarge,
            // which lands in the caller's swallow-and-invoke-keyless path.
            val bodyBytes = call.execute().use { resp ->
                resp.body?.let { CappedBytes.read(it.byteStream(), MAX_HTML_BYTES) } ?: ByteArray(0)
            }
            Jsoup.parse(bodyBytes.toString(Charsets.UTF_8), effectiveUrl)
        }

    /**
     * `POST admin-ajax.php action=flavor_cdn_get_key` → base64 16-byte
     * key. Throws on any deviation (caught by the caller's
     * suspendRunCatching → base-path fallback): volatile nonces and keys
     * must never hard-fail the chapter. The key is returned to the
     * caller for app-side storage only; it never enters a DTO or config.
     */
    internal suspend fun fetchCdnKey(
        client: OkHttpClient,
        chapterId: String,
        cdnNonce: String,
        ajaxNonce: String?,
        chapterUrl: String
    ): ByteArray = withContext(Dispatchers.IO) {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("action", "flavor_cdn_get_key")
            .addFormDataPart("chapter_id", chapterId)
            .addFormDataPart("nonce", cdnNonce)
        if (!ajaxNonce.isNullOrBlank()) form.addFormDataPart("_ajax_nonce", ajaxNonce)
        // Solver cookies MUST ride along: the endpoint sits behind the same
        // Cloudflare gate as the chapter page, and fetchDocument (the path
        // that cleared the challenge) attaches them via
        // resolveCookieForUrl — this raw call previously sent none, so on
        // CF-gated flavour sources the key POST drew a 403 interstitial
        // (non-JSON → refused → slots returned keyless → .bin undecryptable:
        // "CF cleared but fully broken", stellarsaber user report).
        val keyCookies = resolveCookieForUrl(settingsRepo, "$baseUrl/wp-admin/admin-ajax.php")
        val request = Request.Builder()
            .url("$baseUrl/wp-admin/admin-ajax.php")
            .header("User-Agent", SCRAPER_USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", chapterUrl.encodeForHeader())
            .header("X-Requested-With", "XMLHttpRequest")
            .apply { if (!keyCookies.isNullOrBlank()) header("Cookie", keyCookies) }
            .post(form.build())
            .build()
        val call = client.newCall(request)
        // U-18 (fetchDocument parity): cancellation aborts the blocking
        // call; the CancellationException itself still propagates.
        currentCoroutineContext()[kotlinx.coroutines.Job]
            ?.invokeOnCompletion { cause -> if (cause is CancellationException) runCatching { call.cancel() } }
        // MW-NET-04: the key JSON carries a 16-byte base64 key; 64 KB is
        // generous headroom. Bounded read as above.
        val bodyBytes = call.execute().use { resp ->
            resp.body?.let { CappedBytes.read(it.byteStream(), MAX_KEY_BYTES) } ?: ByteArray(0)
        }
        val body = bodyBytes.toString(Charsets.UTF_8)
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: error("stellar: key endpoint returned non-JSON")
        if (!json.optBoolean("success", false)) error("stellar: key endpoint refused")
        val keyB64 = json.optJSONObject("data")?.optString("key").orEmpty()
        val key = runCatching { java.util.Base64.getDecoder().decode(keyB64) }.getOrNull()
        require(key != null && key.size == StellarCrypto.KEY_BYTES) { "stellar: bad key bytes" }
        key
    }

    /**
     * Identical to the deleted `BaseScraperImpl.encodeForHeader`:
     * percent-encodes non-ASCII so the chapter URL is safe as a
     * Referer header.
     */
    private fun String.encodeForHeader(): String = runCatching {
        val u = java.net.URL(this)
        java.net.URI(u.protocol, u.userInfo, u.host, u.port, u.path, u.query, u.ref)
            .toASCIIString()
    }.getOrDefault(this)

    companion object {
        /** MW-NET-04: chapter-document HTML cap (nonce extraction only). */
        const val MAX_HTML_BYTES = 5L * 1024L * 1024L

        /** MW-NET-04: key-JSON cap (a 16-byte base64 key needs almost nothing). */
        const val MAX_KEY_BYTES = 64L * 1024L
    }
}
