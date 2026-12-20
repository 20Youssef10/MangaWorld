package com.exapps.mangaworld.core.source.scriptshared

import com.exapps.mangaworld.core.data.remote.scraper.ChapterLockedException
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.domain.model.Chapter
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.LatestChapterItem
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType

/**
 * Engine-owned result validation/mapping for sandboxed remote plugins —
 * extracted verbatim from `ScriptRunner.kt` (Train A slice 2, freeze §1.6)
 * so ONE implementation serves both engines: the Rhino script path feeds it
 * `toKotlin` output, the Wasm path (`WasmScraper`) feeds it a JSON-decoded
 * plain-data tree (Map/List/String/Number/Boolean/null). Behaviour is the
 * Rhino behaviour, moved without semantic edits; the only mechanical
 * changes are the `manifest` parameter (was the adapter's property) and
 * visibility widening from `private` to `internal` on the five entry
 * mappers. `ScriptRunnerTest` is the characterization net for the move.
 *
 * Pre-validation conversion caps (freeze §1.6, formerly in the runner) live
 * here too: depth / array / key / node budgets are enforced by the Rhino
 * converter (`ScriptScraper.toKotlin`) against these constants; the Wasm
 * JSON decoder enforces the same budgets in slice 2's scraper conversion.
 */
internal object ScriptResultMapping {

    const val MAX_DEPTH = 25
    const val MAX_ARRAY = 10_000
    const val MAX_KEY_CHARS = 128

    /**
     * Per-list item cap applied by every list mapper below: manga lists
     * (search/browse/popular), home sections (featured/latest/trending),
     * detail chapters + related manga, and chapter pages. Raised
     * 500 → 4,096 (2026-12-19): live sizing evidence is olympus
     * `martial-peak` with 3,858 chapters in one detail result (97 pages
     * at 40/page; the olympus guest merges into 4,096-entry arena lists),
     * which the old cap silently truncated to the first 500. 4,096 is
     * still memory-trivial for every list it bounds — chapter/page
     * entries are a few hundred bytes expanded, so even the worst list
     * is ~1–2 MB — and total work stays bounded upstream by the result
     * byte cap (16 MiB guest copy-out), [MAX_ARRAY] and the 200k-node
     * decode budget. Guests are signed official payloads; this cap is
     * defence-in-depth. Residual ceiling: a guest list longer than
     * 4,096 truncates to its first 4,096 entries in guest order.
     */
    const val MAX_ITEMS = 4096
    const val MAX_ID = 256
    const val MAX_TITLE = 500
    const val MAX_URL = 2_048
    const val MAX_DESC = 20_000
    const val MAX_GENRE = 64
    const val MAX_GENRES = 100
    const val MAX_HEADER = 1_024
    const val MAX_PAGE_HEADERS = 20
    const val MAX_RESULT_NODES = 200_000

    /**
     * Never script-settable on result page headers: identity stays with the
     * solver store, framing with the HTTP stack.
     */
    internal val DENIED_PAGE_HEADERS = setOf(
        "cookie", "authorization", "proxy-authenticate", "proxy-authorization",
        "host", "content-length", "transfer-encoding", "connection"
    )

    // ─── Result validators (engine-owned mapping) ────────────────────────────

    @Suppress("UNCHECKED_CAST")
    internal fun asMap(raw: Any?, what: String): Map<String, Any?> =
        (raw as? Map<String, Any?>) ?: throw ScriptResultException("$what must be an object")

    private fun Map<String, Any?>.reqString(key: String): String =
        (this[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw ScriptResultException("'$key' must be a non-blank string")

    private fun Map<String, Any?>.optString(key: String, max: Int = 2_048): String? =
        (this[key] as? String)?.take(max)

    private fun Map<String, Any?>.reqFinite(key: String): Double {
        val n = (this[key] as? Number)?.toDouble()
            ?: throw ScriptResultException("'$key' must be a number")
        if (!n.isFinite()) throw ScriptResultException("'$key' must be finite")
        return n
    }

    private fun Map<String, Any?>.optFinite(key: String): Double? =
        (this[key] as? Number)?.toDouble()?.also {
            if (!it.isFinite()) throw ScriptResultException("'$key' must be finite")
        }

    private fun Map<String, Any?>.optBool(key: String): Boolean = this[key] as? Boolean ?: false

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.reqList(key: String): List<Any?> =
        (this[key] as? List<Any?>) ?: throw ScriptResultException("'$key' must be an array")

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.optList(key: String): List<Any?> =
        (this[key] as? List<Any?>) ?: emptyList()

    private fun httpsOrBlank(url: String?, what: String, manifest: PluginManifest): String {
        if (url.isNullOrBlank()) return ""
        if (!url.startsWith("https://")) throw ScriptResultException("$what must be https")
        if (url.any { it < ' ' }) throw ScriptResultException("$what carries control chars")
        confineToAllowlist(url, what, manifest)
        return url.take(MAX_URL)
    }

    private fun httpsRequired(url: Any?, what: String, manifest: PluginManifest): String {
        val s = (url as? String)?.takeIf { it.isNotBlank() }
            ?: throw ScriptResultException("$what must be a non-blank string")
        if (!s.startsWith("https://")) throw ScriptResultException("$what must be https")
        if (s.any { it < ' ' }) throw ScriptResultException("$what carries control chars")
        confineToAllowlist(s, what, manifest)
        return s.take(MAX_URL)
    }

    /**
     * Result-URL confinement (S-review): fetched content (pages, chapters,
     * covers) may only point at the manifest's own host set. The manifest MUST
     * list every image CDN (plan §4) — an off-allowlist URL is a packaging
     * error (or a compromised script), and failing loudly at smoke keeps it
     * out of distribution instead of pointing the reader at a stranger.
     * Opaque navigation strings (slugs, detail urls) are NOT confined here —
     * they re-enter through the bridge, which gates every fetch.
     */
    private fun confineToAllowlist(url: String, what: String, manifest: PluginManifest) {
        val host = runCatching { java.net.URI(url).host }
            .getOrNull()?.lowercase()?.trimEnd('.').orEmpty()
        if (!HostPolicy.isHostAllowed(host, manifest.effectiveHosts)) {
            throw ScriptResultException("$what host not allowed")
        }
    }

    private fun mapManga(m: Map<String, Any?>, manifest: PluginManifest): MangaItem {
        val id = m.reqString("id").take(MAX_ID)
        val title = m.reqString("title").take(MAX_TITLE)
        return MangaItem(
            id = id,
            slug = (m.optString("slug", MAX_ID))?.takeIf { it.isNotBlank() } ?: id,
            title = title,
            coverUrl = httpsOrBlank(m.optString("coverUrl"), "coverUrl", manifest),
            source = manifest.id,
            genres = m.optStringList("genres", MAX_GENRES),
            status = MangaStatus.from(m.optString("status")),
            type = MangaType.from(m.optString("type")),
            rating = m.optFinite("rating")?.toFloat(),
            latestChapter = m.optFinite("latestChapter")?.toInt(),
            totalChapters = m.optFinite("totalChapters")?.toInt(),
            lastUpdated = m.optFinite("lastUpdated")?.toLong(),
            isNew = m.optBool("isNew"),
            url = (m.optString("url", MAX_URL)).orEmpty(),
            description = (m.optString("description", MAX_DESC)).orEmpty()
        )
    }

    private fun Map<String, Any?>.optStringList(key: String, cap: Int): List<String> =
        optList(key).take(cap).map {
            (it as? String)?.take(MAX_GENRE)?.takeIf { s -> s.isNotBlank() }
                ?: throw ScriptResultException("'$key' must be strings")
        }

    internal fun mapMangaList(raw: Any?, manifest: PluginManifest): List<MangaItem> {
        val list = (raw as? List<Any?>) ?: throw ScriptResultException("expected an array")
        return list.take(MAX_ITEMS).map {
            mapManga(asMap(it, "manga"), manifest)
        }
    }

    internal fun mapHome(raw: Any?, manifest: PluginManifest): HomeData {
        val m = asMap(raw, "home")
        val featured = m.optList("featured").take(MAX_ITEMS).map { mapManga(asMap(it, "manga"), manifest) }
        // v9.5.4 (Finding 5): scripts may omit latest.coverUrl (manonga v10 does).
        // Backfill from featured covers by slug so the Latest section is never
        // cover-less when the script knows the cover.
        val coverBySlug = featured.associate { it.slug to it.coverUrl }
        val latest = m.optList("latest").take(MAX_ITEMS).map { raw ->
            val lc = mapLatest(asMap(raw, "chapter"), manifest)
            if (lc.coverUrl.isBlank()) {
                val c = coverBySlug[lc.mangaSlug]
                if (!c.isNullOrBlank()) lc.copy(coverUrl = c) else lc
            } else lc
        }
        return HomeData(
            featured = featured,
            latestChapters = latest,
            trending = m.optList("trending").take(MAX_ITEMS).map { mapManga(asMap(it, "manga"), manifest) }
        )
    }

    private fun mapLatest(m: Map<String, Any?>, manifest: PluginManifest): LatestChapterItem {
        val slug = m.reqString("mangaSlug").take(MAX_ID)
        return LatestChapterItem(
            mangaId = (m.optString("mangaId", MAX_ID))?.takeIf { it.isNotBlank() } ?: slug,
            mangaSlug = slug,
            mangaTitle = m.reqString("mangaTitle").take(MAX_TITLE),
            coverUrl = httpsOrBlank(m.optString("coverUrl"), "coverUrl", manifest),
            chapterNumber = m.reqFinite("chapterNumber").toFloat(),
            chapterTitle = m.optString("chapterTitle", MAX_TITLE),
            chapterUrl = httpsRequired(m["chapterUrl"], "chapterUrl", manifest),
            timeAgo = (m.optString("timeAgo", 64)).orEmpty(),
            publishedAt = m.optFinite("publishedAt")?.toLong(),
            source = manifest.id,
            isNew = m.optBool("isNew")
        )
    }

    internal fun mapDetail(raw: Any?, manifest: PluginManifest): MangaDetail {
        val m = asMap(raw, "detail")
        val slug = (m.optString("slug", MAX_ID))?.takeIf { it.isNotBlank() }
            ?: m.reqString("id").take(MAX_ID)
        val id = (m.optString("id", MAX_ID))?.takeIf { it.isNotBlank() } ?: slug
        val mangaId = "${manifest.id.value}_$slug"
        return MangaDetail(
            id = id,
            slug = slug,
            title = m.reqString("title").take(MAX_TITLE),
            coverUrl = httpsOrBlank(m.optString("coverUrl"), "coverUrl", manifest),
            source = manifest.id,
            alternativeTitles = m.optStringList("alternativeTitles", MAX_GENRES),
            authorName = m.optString("authorName", MAX_TITLE),
            artistName = m.optString("artistName", MAX_TITLE),
            description = (m.optString("description", MAX_DESC)).orEmpty(),
            genres = m.optStringList("genres", MAX_GENRES),
            tags = m.optStringList("tags", MAX_GENRES),
            status = MangaStatus.from(m.optString("status")),
            type = MangaType.from(m.optString("type")),
            rating = m.optFinite("rating")?.toFloat(),
            // v9.5.4 (Finding 5): scripts return chapters[] without totalChapters
            // (manonga v10). Derive it — otherwise the detail header always shows 0.
            totalChapters = m.optFinite("totalChapters")?.toInt()
                ?: m.optList("chapters").size,
            views = m.optString("views", 64),
            lastUpdated = m.optString("lastUpdated", 64),
            chapters = m.optList("chapters").take(MAX_ITEMS).map { mapChapter(asMap(it, "chapter"), mangaId, manifest) },
            relatedManga = m.optList("relatedManga").take(MAX_ITEMS).map { mapManga(asMap(it, "manga"), manifest) },
            url = (m.optString("url", MAX_URL)).orEmpty()
        )
    }

    private fun mapChapter(m: Map<String, Any?>, mangaId: String, manifest: PluginManifest): Chapter {
        val number = m.reqFinite("number").toFloat()
        return Chapter(
            id = (m.optString("id", MAX_ID))?.takeIf { it.isNotBlank() } ?: "$mangaId#$number",
            mangaId = mangaId,
            number = number,
            title = m.optString("title", MAX_TITLE),
            url = httpsRequired(m["url"], "chapter url", manifest),
            coverUrl = httpsOrBlank(m.optString("coverUrl"), "coverUrl", manifest),
            date = m.optFinite("date")?.toLong(),
            dateText = m.optString("dateText", 64),
            views = m.optFinite("views")?.toInt(),
            // Server-gated (coin/premium) chapter flag from guests that
            // evidence it in their payloads (azora island `isLocked`,
            // lavascans lock rows); absent/false = free.
            isPaid = m.optBool("isPaid")
        )
    }

    internal fun mapPages(raw: Any?, manifest: PluginManifest): List<ChapterPage> {
        // Locked-chapter sentinel: guests that evidence a server-gated
        // chapter (coin lock / premium wall, no page images) return
        // `{"locked":true}` instead of trapping. Translate to the typed
        // ChapterLockedException the reader/download paths already map
        // to the locked UI / stable terminal token. Any other object
        // shape keeps the strict pages-must-be-an-array failure below.
        @Suppress("UNCHECKED_CAST")
        val asObject = raw as? Map<String, Any?>
        if (asObject != null && asObject["locked"] == true) {
            throw ChapterLockedException()
        }
        val list = (raw as? List<Any?>) ?: throw ScriptResultException("pages must be an array")
        return list.take(MAX_ITEMS).mapIndexed { index, item ->
            val m = asMap(item, "page")
            ChapterPage(
                index = index,
                url = httpsRequired(m["url"], "page url", manifest),
                headers = pageHeaders(m)
            )
        }
    }

    private fun pageHeaders(m: Map<String, Any?>): Map<String, String> {
        val raw = m["headers"] ?: return emptyMap()
        @Suppress("UNCHECKED_CAST")
        val map = (raw as? Map<String, Any?>) ?: throw ScriptResultException("headers must be an object")
        if (map.size > MAX_PAGE_HEADERS) throw ScriptResultException("too many page headers")
        return map.entries.associate { (k, v) ->
            if (k.length > MAX_HEADER || '\r' in k || '\n' in k) {
                throw ScriptResultException("bad page header name")
            }
            // Credential/transport headers stay bridge-managed: a script may set
            // Referer/User-Agent-shaped literals, never identity or framing.
            if (k.lowercase() in DENIED_PAGE_HEADERS) {
                throw ScriptResultException("page header not allowed: $k")
            }
            val value = (v as? String) ?: throw ScriptResultException("page header must be strings")
            if (value.length > MAX_HEADER || '\r' in value || '\n' in value) {
                throw ScriptResultException("bad page header value")
            }
            k to value
        }
    }

    internal fun mapGenres(raw: Any?): List<String> {
        val list = (raw as? List<Any?>) ?: throw ScriptResultException("genres must be an array")
        return list.take(MAX_GENRES).map {
            (it as? String)?.take(MAX_GENRE)?.takeIf { s -> s.isNotBlank() }
                ?: throw ScriptResultException("genres must be strings")
        }
    }

}
