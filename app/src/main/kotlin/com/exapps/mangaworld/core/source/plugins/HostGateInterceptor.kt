package com.exapps.mangaworld.core.source.plugins

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * C-5: per-hop host gate for per-plugin runner traffic.
 *
 * Distribution and script fetchers validate every hop against the manifest
 * `effectiveHosts`; the deleted theme path (`DescriptorScraper` →
 * `fetchDocument` on a shared auto-redirect client) had zero references
 * to it — a signed
 * manifest's allow-list was advisory, and OkHttp silently re-sent request
 * headers (including solver/CF cookies) across redirect hops.
 *
 * Installed as a NETWORK interceptor it observes every hop including
 * transparent redirect follow-ups, and fails closed ([IOException]) on:
 * non-https, userinfo, explicit non-default ports, and off-allow-list hosts.
 * Cookie hygiene mirrors plan §4 (validation before credentials): a hop onto
 * a second allowed host never carries the first host's `Cookie` header. The
 * initial hop's host rides a request tag because OkHttp rebuilds follow-up
 * requests internally (tags survive the rebuild; shared interceptor state
 * would leak across calls).
 *
 * Pure JVM-safe (OkHttp only) — unit-tested with a mocked chain.
 */
class HostGateInterceptor(
    private val allowedHosts: Set<String>
) : Interceptor {

    /** First-hop host, carried across OkHttp's internal redirect rebuilds. */
    data class InitialHost(val host: String)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (!url.scheme.equals("https", ignoreCase = true)) {
            throw IOException("descriptor fetch requires https: ${url.host}")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("descriptor fetch rejects userinfo urls")
        }
        if (url.port != -1 && url.port != 443) {
            throw IOException("descriptor fetch rejects non-default port ${url.port}")
        }
        val host = url.host.lowercase().trimEnd('.')
        if (!HostPolicy.isHostAllowed(host, allowedHosts)) {
            throw HostNotAllowedException("descriptor fetch host not allowed: $host")
        }
        val first = request.tag(InitialHost::class.java)?.host ?: host
        var gated = request.newBuilder()
            .tag(InitialHost::class.java, InitialHost(first))
            .build()
        if (host != first) {
            gated = gated.newBuilder().removeHeader("Cookie").build()
        }
        return chain.proceed(gated)
    }
}

/**
 * IMG-06: typed host-gate rejection. An allow-list miss is diagnosable
 * (the CDN simply is not declared for the source) rather than a generic
 * transport failure, so the download engine lets this type survive its
 * per-page isolation — exactly like `InsufficientStorageException` — and
 * the worker maps it to the stable `host_not_allowed` Room token for
 * rendering from a string resource. It extends [IOException], so every
 * existing `catch (IOException)` site keeps working unchanged. The
 * scheme/userinfo/port hygiene failures above stay plain [IOException]:
 * they are malformed-URL rejections, not allow-list decisions.
 */
class HostNotAllowedException(message: String) : IOException(message)

/**
 * IMG-01: lightweight network guard for the Coil image client.
 *
 * Mirrors the shared scraper client's scheme/userinfo/port discipline
 * and cross-host `Cookie` strip (Modules.kt network interceptor) but
 * deliberately carries NO registry allow-list: gating Coil on declared
 * hosts is what blanked every cover in v9.6.0 (U-23 — display traffic
 * must never be host-gated). Installed as a NETWORK interceptor so it
 * re-runs on every redirect hop; the first hop's host rides the same
 * [HostGateInterceptor.InitialHost] request tag the scraper gate uses.
 * Local `file://` pages bypass the OkHttp fetcher entirely, so the
 * https requirement cannot break offline reads.
 *
 * Pure JVM-safe (OkHttp only) — unit-tested with a mocked chain.
 */
class ImageFetchGateInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (!url.scheme.equals("https", ignoreCase = true)) {
            throw IOException("image fetch requires https: ${url.host}")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("image fetch rejects userinfo urls")
        }
        if (url.port != -1 && url.port != 443) {
            throw IOException("image fetch rejects non-default port ${url.port}")
        }
        val host = url.host.lowercase().trimEnd('.')
        val first = request.tag(HostGateInterceptor.InitialHost::class.java)?.host ?: host
        var gated = request.newBuilder()
            .tag(
                HostGateInterceptor.InitialHost::class.java,
                HostGateInterceptor.InitialHost(first)
            )
            .build()
        if (host != first) {
            gated = gated.newBuilder().removeHeader("Cookie").build()
        }
        return chain.proceed(gated)
    }
}
