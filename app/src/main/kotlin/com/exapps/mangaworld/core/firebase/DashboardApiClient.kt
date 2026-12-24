package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.di.FirstPartyClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ARCH-01: the ONE transport for first-party dashboard JSON POSTs.
 *
 * Replaces the seven hand-rolled `HttpURLConnection` blocks that ran
 * alongside the gated OkHttp stack (community replies/vote/moderate,
 * notification push triggers, worker reply delivery). Those blocks
 * worked only because they bypassed the U-23 host gate ad hoc; the
 * split is now explicit — this client is built from the dedicated
 * `@FirstPartyClient` (`Modules.kt`), which carries no host gate, no
 * scraper retry interceptor and no HTTP cache.
 *
 * Transport semantics preserved from the `HttpURLConnection` blocks:
 * - 5 s connect / read timeouts (write 5 s added for the OkHttp shape;
 *   a 10 s call timeout bounds connect+read, the former worst case).
 * - No redirect following (HttpURLConnection never follows POST
 *   redirects; OkHttp would by default, including POST→GET downgrade).
 * - No connection-failure retry (OkHttp's default would silently
 *   re-send a non-idempotent POST; HttpURLConnection did not).
 * - UTF-8 JSON body (`toRequestBody(String, …)`); the former blocks
 *   used the platform default charset on some endpoints, which is
 *   UTF-8 on Android — no wire change.
 * - `Authorization: Bearer <token>` + `Content-Type: application/json`,
 *   exactly as before. Callers keep their own token-null handling.
 *
 * Result interpretation stays AT THE CALL SITES: this client returns
 * the raw `(code, body)` and lets transport failures
 * (`java.io.IOException`, incl. timeouts) propagate — each former
 * block classified codes/bodies/exceptions differently (strict reply
 * ack, best-effort pushes, fail-open moderation, retryable-vs-terminal
 * worker mapping), and unifying that mapping here would change
 * behaviour. Cancellation aborts the blocking call (the
 * StellarFlavourKeyFetcher hook pattern) and surfaces as
 * [CancellationException] to the caller.
 */
@Singleton
class DashboardApiClient @Inject constructor(
    @FirstPartyClient client: OkHttpClient
) {
    // Derived once (shares pool/dispatcher/interceptors with the
    // @FirstPartyClient instance); see class KDoc for the deltas.
    private val transport: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    data class DashboardResponse(val code: Int, val body: String)

    /**
     * POSTs [bodyJson] to `<dashboard origin><path>` with a bearer
     * token. [path] is a fixed app-side path (no caller-supplied
     * absolute URLs — the origin is hard-coded, per the
     * `@FirstPartyClient` contract in Modules.kt).
     */
    suspend fun postJson(path: String, bearerToken: String, bodyJson: String): DashboardResponse =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${CloudinaryUploader.DASHBOARD_BASE_URL}$path")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $bearerToken")
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()
            val call = transport.newCall(request)
            // Cancellation aborts the blocking execute (Stellar fetcher
            // pattern); the CancellationException itself propagates.
            currentCoroutineContext()[kotlinx.coroutines.Job]
                ?.invokeOnCompletion { cause -> if (cause is CancellationException) runCatching { call.cancel() } }
            call.execute().use { response ->
                DashboardResponse(
                    code = response.code,
                    body = response.body?.string().orEmpty()
                )
            }
        }
}
