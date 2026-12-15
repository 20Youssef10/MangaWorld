package com.exapps.mangaworld.presentation.webview

import android.content.Context
import com.exapps.mangaworld.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.exapps.mangaworld.core.data.remote.scraper.SCRAPER_USER_AGENT
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme

class WebViewSolverActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL    = "extra_url"
        const val EXTRA_DOMAIN = "extra_domain"
        const val RESULT_COOKIES = "result_cookies"

        /**
         * NET-09 (owner choice: remap, NOT widen): resolve the host to SOLVE
         * on. If [domain] is a descriptor's base host, solve there; if it is
         * another `effectiveHosts` entry (e.g. an `api.` subdomain that threw
         * the CF challenge), remap to that descriptor's BASE host — cf_clearance
         * is zone-scoped and the solver already solves on the origin, so
         * widening the JS-WebView surface to CDN/API hosts buys nothing.
         * Returns null for any off-list domain. Pure (JVM-testable).
         */
        internal fun solverSolveDomain(
            domain: String,
            descriptors: List<com.exapps.mangaworld.core.source.plugins.PluginManifest>
        ): String? {
            val lower = domain.lowercase().trimEnd('.')
            if (lower.isBlank()) return null
            for (descriptor in descriptors) {
                val baseHost = HostPolicy.hostOf(descriptor.baseUrl)
                if (baseHost.isBlank()) continue
                if (lower == baseHost) return baseHost
                if (lower in descriptor.effectiveHosts.map { it.lowercase().trimEnd('.') }) {
                    return baseHost
                }
            }
            return null
        }

        /**
         * NET-09 predicate (parity with HostGateInterceptor): https only,
         * NO userinfo, NO explicit non-443 port. Pure OkHttp parse so it is
         * JVM-testable (android.net.Uri is stubbed off-device). Defence in
         * depth: the loaded URL is rebuilt from the solved host regardless,
         * but a credential/port-bearing input must never pass the gate.
         */
        internal fun isSolverUrlAllowed(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (!parsed.scheme.equals("https", ignoreCase = true)) return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            if (parsed.port != 443) return false
            return true
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url    = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        val domain = intent.getStringExtra(EXTRA_DOMAIN) ?: run { finish(); return }

        val registry = EntryPointAccessors.fromApplication(
            applicationContext, WebViewRegistryEntryPoint::class.java
        ).sourceRegistry()
        val descriptors = registry.allDescriptors()
        // NET-09: remap an effective-host challenge domain to its descriptor's
        // base host (solve there — cf_clearance is zone-scoped); off-list
        // domains and userinfo/non-443 input URLs are rejected outright.
        val solveDomain = solverSolveDomain(domain, descriptors)
        if (solveDomain == null || !isSolverUrlAllowed(url)) {
            finish()
            return
        }
        // Bind URL host to the expected domain: a confused caller must not let
        // us harvest another host's cookies under an allowlisted domain.
        val urlHost = url.toHttpUrlOrNull()?.host?.lowercase()
        if (urlHost == null || urlHost != domain.lowercase().trimEnd('.')) {
            finish()
            return
        }

        // Clear old cookies for this domain so the WebView solver
        // doesn't immediately close thinking the old cf_clearance is still valid
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.getCookie("https://$solveDomain")?.let { oldCookies ->
            // Remove each old cookie individually
            oldCookies.split(";").forEach { c ->
                val name = c.trim().substringBefore("=")
                if (name.isNotBlank()) {
                    cm.setCookie("https://$solveDomain", "$name=; Max-Age=0; path=/")
                }
            }
            cm.flush()
        }

        setContent {
            MangaWorldTheme(darkTheme = true) {
                CloudflareWebView(
                    url = url,
                    // NET-09: solve (and harvest) on the remapped base host.
                    domain = solveDomain,
                    onVerified = { cookies ->
                        setResult(RESULT_OK,
                            Intent().putExtra(RESULT_COOKIES, cookies)
                                    .putExtra(EXTRA_DOMAIN, solveDomain))
                        finish()
                    },
                    onClose = { finish() }
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CloudflareWebView(
    url: String,
    domain: String,
    onVerified: (String) -> Unit,
    onClose: () -> Unit
) {
    var isLoading by remember { mutableStateOf(true) }
    var progress  by remember { mutableFloatStateOf(0f) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var solverTimedOut by remember { mutableStateOf(false) }
    var solverStatus by remember { mutableStateOf("") }
    // cf_clearance is domain-scoped — always solve on the origin, not a deep
    // failing URL (e.g. /api/... or /?s=... returns JSON/blank in WebView).
    val solverUrl = "https://$domain/"
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(30_000)
        if (!solverTimedOut) solverTimedOut = true
    }

    Column(Modifier.fillMaxSize().background(MangaColors.Background)) {

        Row(
            Modifier.fillMaxWidth().background(MangaColors.Surface).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Close, LocalContext.current.getString(R.string.close), tint = Color.White)
            }
            Text(stringResource(R.string.fmt_067, domain),
                style = MaterialTheme.typography.bodyMedium,
                color = MangaColors.OnSurface,
                modifier = Modifier.weight(1f))
            IconButton(onClick = { webViewRef?.reload() }) {
                Icon(Icons.Filled.Refresh, LocalContext.current.getString(R.string.reload_alt), tint = MangaColors.Cyan)
            }
        }

        if (isLoading) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                color = MangaColors.Primary,
                trackColor = MangaColors.SurfaceContainer
            )
        }

        if (solverTimedOut) {
            Row(
                Modifier.fillMaxWidth().background(MangaColors.SurfaceContainer).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.cloudflare_timeout),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MangaColors.OnSurface,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    solverTimedOut = false
                    solverStatus = ""
                    webViewRef?.reload()
                }) {
                    Text(stringResource(R.string.retry), color = MangaColors.Cyan)
                }
            }
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).also { wv ->
                    webViewRef = wv
                    wv.settings.apply {
                        javaScriptEnabled  = true
                        domStorageEnabled  = true
                        databaseEnabled    = true
                        userAgentString    = SCRAPER_USER_AGENT
                        loadWithOverviewMode = true
                        useWideViewPort    = true
                        allowContentAccess = false
                        allowFileAccess = false
                        setSupportZoom(true)
                        // HTTPS challenges have no legitimate HTTP subresources.
                        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }

                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, false)

                    // NOTE: Do NOT call removeAllCookies here — the targeted
                    // domain-only clearing in onCreate is sufficient and prevents
                    // wiping cookies from other sources.

                    wv.webViewClient = object : WebViewClient() {
                        @Deprecated("Needed for API < 23")
                        @Suppress("OverridingDeprecatedMember")
                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                            // Solver trap: taps/links leaving the expected host are
                            // blocked so the header row never mislabels the page.
                            val host = runCatching { android.net.Uri.parse(url).host?.lowercase() }.getOrNull()
                            return host != domain.lowercase()
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: android.webkit.WebResourceRequest?
                        ): Boolean {
                            val host = runCatching { request?.url?.host?.lowercase() }.getOrNull()
                            return host != domain.lowercase()
                        }

                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            if (pageUrl == null) return
                            val title = view?.title ?: ""
                            val isCfPage = title.contains("Just a moment", ignoreCase = true) ||
                                           title.contains("Attention Required", ignoreCase = true)
                            // v9.5.8: don't treat bare "orchestrate" as CF — it
                            // re-fires on normal pages and loops (review 2026-11-07).
                            val status = title
                            solverStatus = status
                            // Exact host match: "evil.com/?x=<domain>".contains(domain)
                            // is true, and its cookies must never be stored under ours.
                            val pageHost = runCatching { android.net.Uri.parse(pageUrl).host?.lowercase() }.getOrNull()
                            if (!isCfPage && pageHost == domain.lowercase()) {
                                // Harvest from the origin (cf_clearance is domain-scoped);
                                // pageUrl may be a challenge or interstitial that never
                                // carries the cookie itself.
                                val originCookies = cm.getCookie("https://$domain").orEmpty()
                                val pageCookies = cm.getCookie(pageUrl).orEmpty()
                                // U-23: deny-by-default export — only the clearance
                                // cookie is returned, never the whole jar (the old
                                // whole-jar forward leaked session cookies cross-host
                                // via missing cookie-strip on redirects).
                                val allCookies = listOf(originCookies, pageCookies)
                                    .filter { it.isNotBlank() }
                                    .joinToString("; ")
                                val clearanceOnly = extractClearanceCookies(allCookies)
                                // Some Turnstile variants use cf_chl_* or cf_clearance under
                                // a different name — any cf_ cookie means progress, so keep
                                // waiting; only cf_clearance verifies.
                                if (clearanceOnly.isNotBlank() && clearanceOnly.contains("cf_clearance")) {
                                    cm.flush()
                                    onVerified(clearanceOnly)
                                } else if (allCookies.isNotEmpty() && title.isNotBlank() &&
                                    !title.contains("Just a moment", ignoreCase = true)) {
                                    // Non-CF page reached with cookies but no clearance yet:
                                    // do NOT verify — the origin is still gating.
                                }
                            }
                        }

                        @Deprecated("Needed for API < 23")
                        override fun onReceivedError(
                            view: WebView?, errorCode: Int,
                            description: String?, failingUrl: String?
                        ) { /* ignore: Cloudflare pages intentionally return errors */ }
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress  = newProgress / 100f
                            isLoading = newProgress < 100
                        }
                    }

                    wv.loadUrl(solverUrl)
                }
            },
            onRelease = { wv ->
                // U-17: without this the WebView (DOM + native) leaked per solve.
                try {
                    wv.stopLoading()
                    wv.removeAllViews()
                    wv.destroy()
                } catch (_: Exception) { /* already destroyed */ }
                webViewRef = null
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** U-23: keep only `cf_clearance` pairs (deduped); everything else is dropped. */
internal fun extractClearanceCookies(raw: String): String {
    if (raw.isBlank()) return ""
    return raw.split(";")
        .map { it.trim() }
        .mapNotNull { pair ->
            val name = pair.substringBefore("=", "").trim()
            if (name.equals("cf_clearance", ignoreCase = true)) pair else null
        }
        .distinct()
        .joinToString("; ")
}

/** Hilt entry point: the solver activity is not an @AndroidEntryPoint (no VM), so the registry arrives via lookup. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface WebViewRegistryEntryPoint {
    fun sourceRegistry(): SourceRegistry
}
