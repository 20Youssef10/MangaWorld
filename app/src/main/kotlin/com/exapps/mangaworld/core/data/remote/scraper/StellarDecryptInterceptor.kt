package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.core.source.plugins.CappedBytes
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Transparent decryption for StellarSaber's encrypted CDN (audit 2026-09-24).
 *
 * `.bin` objects on `cdn-stellarsaber.com` are AES-128-GCM (12-byte IV + ciphertext +
 * 16-byte tag) under a per-chapter key. This interceptor swaps the encrypted body for
 * plain image bytes *before* Coil sees the response, so the entire Coil pipeline
 * (sampling, transforms, memory/disk cache) works unchanged — no custom Fetcher, no
 * Coil-internal APIs.
 *
 * Scope discipline: matches `.bin` on the Stellar CDN host ONLY; every other request
 * passes through untouched (same cost as any other interceptor). Missing keys,
 * failed auth tags, or non-2xx responses pass the original bytes through — Coil then
 * shows its normal error placeholder. Oversized bodies (MW-NET-03) are the one
 * exception: refused with a synthetic 502 after a bounded read, never buffered
 * whole. Nothing here can crash image loading.
 *
 * Must be registered on every OkHttp client Coil may use (shared + image clients).
 */
@Singleton
class StellarDecryptInterceptor @Inject constructor(
    private val keys: StellarKeyStore
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (url.host != CDN_HOST || !url.encodedPath.endsWith(".bin")) {
            return chain.proceed(request)
        }
        val response = chain.proceed(request)
        // ChapterPage headers always carry Referer: <chapterUrl> for this source.
        val key = request.header("Referer")?.let { keys.get(it) } ?: return response
        if (!response.isSuccessful) return response
        // MW-NET-03: bounded read. A declared-oversized body is refused
        // before a single byte is consumed; a chunked (undeclared) body
        // is read through CappedBytes, which throws the moment the cap
        // passes. Overflow returns a synthetic 502 — never the untouched
        // response (that would push an unbounded body into Coil's
        // decoder) and never the fail-open branch below (its premise is
        // intact cipher bytes; a partially-read body has none).
        val body = response.body ?: return response
        if (body.contentLength() > MAX_BIN_BYTES) {
            return syntheticTooLarge(response)
        }
        // Consumed exactly once: both branches below rebuild a fresh body, because a
        // re-read of the drained original throws (this bit the fail-open path once).
        val contentType = response.header("Content-Type")?.let {
            runCatching { it.toMediaTypeOrNull() }.getOrNull()
        }
        val bin = try {
            CappedBytes.read(body.byteStream(), MAX_BIN_BYTES)
        } catch (_: CappedBytes.TooLarge) {
            return syntheticTooLarge(response)
        } catch (_: Exception) {
            null
        } ?: return response
        val plain = try {
            StellarCrypto.decrypt(bin, key)
        } catch (_: Exception) {
            null
        }
        return if (plain != null) {
            response.newBuilder()
                .removeHeader("Content-Length")
                .removeHeader("Content-Encoding")
                .removeHeader("Transfer-Encoding")
                .body(plain.toResponseBody(sniffImageMime(plain)?.toMediaTypeOrNull()))
                .build()
        } else {
            // Wrong/stale key or corrupt payload: GCM fails closed. Hand the ORIGINAL
            // bytes on in a fresh body so Coil renders its error state instead of
            // crashing the load on a drained stream.
            response.newBuilder()
                .body(bin.toResponseBody(contentType))
                .build()
        }
    }

    /** Synthetic oversized response: close the original body, return an empty 502. */
    private fun syntheticTooLarge(response: Response): Response {
        val synthetic = response.newBuilder()
            .code(502)
            .message("Bad Gateway")
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .removeHeader("Transfer-Encoding")
            .body(ByteArray(0).toResponseBody(null))
            .build()
        runCatching { response.body?.close() }
        return synthetic
    }

    companion object {
        const val CDN_HOST = "cdn-stellarsaber.com"

        /**
         * MW-NET-03 cap, aligned with the download engine's per-page cap
         * (`MAX_PAGE_BYTES`, 50 MB) so legitimate hi-res pages are never
         * rejected. IMG-05: peak memory at the cap is ~2x transiently —
         * the ciphertext (`bin`, retained for the fail-open branch) plus
         * the plaintext. The decrypt uses the `Cipher.doFinal` offset
         * overload, so no second ciphertext copy is allocated (the old
         * copy peaked at ~3x).
         */
        const val MAX_BIN_BYTES = 50L * 1024L * 1024L
    }
}

/**
 * Content sniffing: never trust the `.bin` suffix (or any extension).
 * Internal for unit tests.
 */
internal fun sniffImageMime(bytes: ByteArray): String? = when {
    bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "image/webp"
    bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
    bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
    bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() -> "image/gif"
    else -> null
}
