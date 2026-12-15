package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.google.firebase.perf.FirebasePerformance
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Adds retry logic, fixed timeouts, and scraper metadata to OkHttp requests.
 *
 * NOTE: HTTP metrics (latency, payload size, status code) are automatically
 * captured by the Firebase Performance Gradle plugin's auto-instrumentation.
 * This interceptor only adds custom attributes — it does NOT create its own
 * HttpMetric to avoid double-counting.
 */
@Singleton
class FirebaseNetworkInterceptor @Inject constructor(
    private val firebaseTelemetry: FirebaseTelemetry,
    /** Provider (not direct): the registry's scrapers need the OkHttp client this interceptor belongs to. */
    private val registryProvider: javax.inject.Provider<com.exapps.mangaworld.core.source.plugins.SourceRegistry>
) : Interceptor {

    private companion object {
        // Fixed scraper timeouts/retry (formerly Remote Config scraper_* keys;
        // values identical to the old defaults).
        const val CONNECT_TIMEOUT_SECONDS = 30
        const val READ_TIMEOUT_SECONDS = 30
        const val WRITE_TIMEOUT_SECONDS = 15
        const val RETRY_COUNT = 1
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host.lowercase(Locale.US)
        val sourceId = runCatching { registryProvider.get().all() }.getOrDefault(emptyList())
            .firstOrNull { plugin -> hostMatchesDescriptor(host, plugin.descriptor) }
            ?.descriptor?.id?.value

        val tunedChain = chain
            .withConnectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withReadTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .withWriteTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

        // Use a non-HTTP custom trace for scraper metadata only.
        // HTTP latency/payload metrics are handled by Gradle auto-instrumentation.
        val trace = FirebasePerformance.getInstance().newTrace("scraper_request")
        trace.putAttribute("network_type", firebaseTelemetry.refreshNetworkTypeKey())
        sourceId?.let {
            // Per-trace attribution only: the global `active_source` Crashlytics
            // key was racy under parallel paging across 18 sources (M-review).
            trace.putAttribute("scraper_source", it)
        }
        trace.start()

        // MW-NET-02: only idempotent methods may retry. A non-idempotent
        // POST (flavour-key fetch on this client; first-party POSTs no
        // longer ride it at all) must never be re-issued blindly — e.g.
        // a Cloudinary upload retry after a timeout-after-processing
        // would duplicate the asset.
        val idempotent = isIdempotentMethod(request.method)

        try {
            var lastException: IOException? = null
            // U-18: bounded exponential backoff + Retry-After; cancellation
            // must propagate (caller cancellation kills the retry loop).
            for (attempt in 0..RETRY_COUNT) {
                try {
                    val response = tunedChain.proceed(request)
                    trace.putAttribute("response_code", response.code.toString())
                    // Honor Retry-After on 429/503 when we will retry.
                    if (idempotent && (response.code == 429 || response.code == 503) && attempt < RETRY_COUNT) {
                        val retryAfterMs = parseRetryAfter(response)
                        response.close()
                        lastException = IOException("HTTP ${response.code} (retrying)")
                        trace.incrementMetric("retry_count", 1)
                        sleepBackoff(attempt, retryAfterMs)
                        continue
                    }
                    return response
                } catch (e: InterruptedIOException) {
                    // U-18: cancellation passthrough — never retry a cancelled call.
                    throw e
                } catch (exception: IOException) {
                    // OkHttp surfaces coroutine cancellation as InterruptedIOException
                    // (handled above). Any other IOException is retryable unless the
                    // thread was interrupted — and, per MW-NET-02, only for
                    // idempotent methods.
                    if (Thread.currentThread().isInterrupted || !idempotent) throw exception
                    lastException = exception
                    trace.incrementMetric("retry_count", 1)
                    if (attempt == RETRY_COUNT) throw exception
                    sleepBackoff(attempt, null)
                }
            }

            throw lastException ?: IOException("Unknown scraper network error")
        } finally {
            trace.stop()
        }
    }

    private fun parseRetryAfter(response: Response): Long? {
        val raw = response.header("Retry-After")?.trim() ?: return null
        // Delta seconds form (preferred); HTTP-date form is ignored (coarse).
        val secs = raw.toLongOrNull() ?: return null
        // Clamp to [0, 30]s so a hostile far-future date cannot pin the queue.
        return (secs.coerceIn(0L, 30L)) * 1000L
    }

    private fun sleepBackoff(attempt: Int, retryAfterMs: Long?) {
        val backoff = when {
            retryAfterMs != null -> retryAfterMs
            else -> (200L shl attempt).coerceAtMost(2000L) // 200,400,800… capped 2s
        }
        if (backoff <= 0) return
        // Sleep respects interruption (cancellation): an interrupted sleep
        // aborts the retry loop on the next proceed() or here.
        try {
            Thread.sleep(backoff)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted during retry backoff", e)
        }
    }
}

/**
 * MW-NET-02 pure seam: only GET/HEAD may be retried by
 * [FirebaseNetworkInterceptor]. Extracted because `intercept()` touches
 * FirebasePerformance (Android-backed) and cannot run on the JVM.
 */
internal fun isIdempotentMethod(method: String): Boolean =
    method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)

/**
 * NET-10 pure seam for trace attribution: a host belongs to a descriptor when
 * it is in `effectiveHosts` (declared hosts + base host), equals the base
 * host, or is a subdomain of the base host. Non-subdomain effective hosts
 * (CDNs, apex mirrors) attribute correctly instead of going missing.
 */
internal fun hostMatchesDescriptor(
    host: String,
    descriptor: com.exapps.mangaworld.core.source.plugins.PluginManifest
): Boolean {
    val normalized = host.lowercase(Locale.US).trimEnd('.')
    if (normalized.isBlank()) return false
    val base = HostPolicy.hostOf(descriptor.baseUrl)
    if (normalized == base || normalized.endsWith(".$base")) return true
    return descriptor.effectiveHosts.any { it.lowercase(Locale.US).trimEnd('.') == normalized }
}
