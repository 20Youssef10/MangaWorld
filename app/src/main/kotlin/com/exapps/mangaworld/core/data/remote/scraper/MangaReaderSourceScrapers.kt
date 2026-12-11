package com.exapps.mangaworld.core.data.remote.scraper

import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.domain.repository.SettingsRepository
import okhttp3.OkHttpClient
import javax.inject.Inject

/** hijala.com — MangaReader theme, Arabic, Cloudflare protected.
 *  Individual manga pages use direct slug URLs: /{slug}/ (not /manga/{slug}/).
 *  Browse page uses /manga/?order=..., search uses /?s=... */
class HijalaScraper @Inject constructor(client: OkHttpClient, settingsRepo: SettingsRepository) :
    MangaReaderBaseScraper(client, "hijala", "https://hijala.com", settingsRepo, pageSize = 30, searchPageSize = 10) {
    override val listPath: String = "/manga/"

    /**
     * Ownership gate (audit 2026-09-24): Hijala served a chapter row belonging to a
     * different series, and `/lookism-1/` redirects to `/lookism-10/` — chapter URLs
     * are opaque and must never be derived. Accept only rows whose final segment
     * belongs to this series slug; the base empty-fallback keeps healthy lists intact.
     */
    override fun isValidChapterUrl(seriesSlug: String, chapterUrl: String): Boolean =
        hijalaOwnsChapter(seriesSlug, chapterUrl)
}

/**
 * Hijala chapter-ownership rule, extracted pure for unit tests (audit 2026-09-24).
 */
internal fun hijalaOwnsChapter(seriesSlug: String, chapterUrl: String): Boolean {
    val segment = chapterUrl.trimEnd('/').substringAfterLast("/")
    return segment == seriesSlug || segment.startsWith("$seriesSlug-")
}

/** lavascans.com — MangaReader theme, Arabic, Cloudflare protected.
 *  Browse listing is at /browse-manga/ not /manga/. */
class LavaScansScraper @Inject constructor(client: OkHttpClient, settingsRepo: SettingsRepository) :
    MangaReaderBaseScraper(client, "lavascans", "https://lavascans.com", settingsRepo, pageSize = 32, searchPageSize = 10) {
    override val listPath: String = "/browse-manga/"
}

/** stellarsaber.pro — Flavor theme + encrypted CDN reader (AES-128-GCM, live-verified).
 *
 * Reader flow (report 16): chapter HTML exposes `img.reader__page[data-cdn-url]` slots
 * (transparent-GIF placeholders) plus `flavorReaderData` (`chapterId`, `cdnNonce`).
 * POST `flavor_cdn_get_key` returns a base64 16-byte key; each `.bin` object is
 * 12-byte IV + ciphertext + 16-byte tag. Decryption happens lazily in the Coil
 * decrypt interceptor from the per-chapter key; the scraper only fetches the
 * key app-side and returns the `.bin` slots. Key and nonces are volatile —
 * never persisted, never reused across chapters.
 *
 * Wave 3: the flavour logic itself now lives in MangaReaderBaseScraper
 * ([MangaReaderBaseScraper.flavourChapterPages]) behind
 * [MangaReaderBaseScraper.isStellarFlavourReader], so a signed descriptor
 * can serve this source without Kotlin. This builtin only enables the gate
 * and supplies the app-side key store — behaviour is unchanged.
 */
class StellarSaberScraper @Inject constructor(
    client: OkHttpClient,
    settingsRepo: SettingsRepository,
    private val keyStore: com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
) : MangaReaderBaseScraper(client, "stellarsaber", "https://stellarsaber.pro", settingsRepo, pageSize = 32, searchPageSize = 10) {

    override fun isStellarFlavourReader(): Boolean = true

    override fun stellarKeyStore(): com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore = keyStore
}
