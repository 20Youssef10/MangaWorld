package com.exapps.mangaworld.core.data.download

import com.exapps.mangaworld.core.data.readCappedBackupText
import com.exapps.mangaworld.core.data.resolveCookieForUrl
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * U-33 (TODO 6): the worker-agnostic chapter page engine.
 *
 * `ChapterDownloadWorker.doWork` used to own the page loop inline. That made
 * the loop untestable: a `CoroutineWorker` only runs on a device, and the JVM
 * suite may not drive worker code (the reader-load wedge taught us that).
 * The loop is pure I/O + file work, so it lives here and the worker keeps the
 * Room bookkeeping and the notifications.
 *
 * Contract (identical to the pre-extraction inline loop):
 * - pages are fetched in chunks of [PARALLEL_DOWNLOADS], so one dead page
 *   cannot cancel its siblings through structured concurrency;
 * - a page is written to `<n>.jpg.part` and renamed, so a crash never leaves a
 *   half-written file the reader could serve;
 * - an HTTP-200 HTML challenge page is rejected by the size floor + magic
 *   sniff — the caller turns that into the stable retry path;
 * - the `.completed` marker is written only when every page is on disk, and it
 *   is idempotent (a second run must not fail because the marker exists);
 * - H-2 resume integrity: a `.pages.sha256` sidecar records the expected
 *   page list (SHA-256 of the joined URLs) at first attempt. A later attempt
 *   whose page list differs wipes the chapter's page files and restarts
 *   clean, and only files named for indices `1..total` count toward
 *   completion — foreign/leftover files can neither inflate the count nor
 *   be adopted under a rotated URL.
 */
@Singleton
class ChapterDownloadEngine @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val settingsRepository: SettingsRepository
) {

    /**
     * Downloads every page of one chapter into [targetDir] and writes the
     * completion marker.
     *
     * @throws IllegalStateException when the chapter could not be completed
     *   (a dead page). The caller owns the retry policy — the engine never
     *   retries on its own.
     */
    suspend fun downloadChapterPages(
        pages: List<String>,
        referer: String,
        targetDir: File,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }
    ): ChapterDownloadOutcome {
        if (!targetDir.exists()) targetDir.mkdirs()
        val total = pages.size
        prepareChapterDirForPages(pages, targetDir)
        var done = existingPageCount(targetDir, total)
        onProgress(done, total)

        val targets = pages.mapIndexed { index, pageUrl -> pageUrl to File(targetDir, "${index + 1}.jpg") }
        targets.chunked(PARALLEL_DOWNLOADS).forEach { chunk ->
            coroutineScope {
                // One bad page must not cancel its 3 siblings via structured
                // concurrency and discard a whole chunk every attempt.
                // Isolate per-page failures; completeness is checked below.
                chunk.map { (pageUrl, outFile) ->
                    async {
                        ensureActive()
                        try {
                            downloadPage(pageUrl, referer, outFile)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    }
                }.awaitAll().forEach { downloaded ->
                    if (downloaded) done += 1
                }
            }
            onProgress(done, total)
        }

        // Disk-truthful recount over EXPECTED indices only (`1..total`): the
        // increment counter drifts whenever files pre-exist (resumed
        // attempts, concurrent winner) while their downloads report
        // "skipped", and any-file counting let leftover tail pages from a
        // longer earlier page list inflate the result (H-2). What matters
        // is which expected pages are on disk now.
        val onDisk = existingPageCount(targetDir, total)
        onProgress(onDisk, total)
        check(onDisk >= total) { "incomplete download: $onDisk/$total" }

        val pendingMarker = File(targetDir, COMPLETION_MARKER_PART)
        val completionMarker = File(targetDir, COMPLETION_MARKER)
        // Idempotent marker: a previous attempt (or a concurrent winner) may
        // have already completed. renameTo fails when the destination exists —
        // that is success, not failure. The copyTo fallback covers
        // filesystems where renameTo is flaky.
        if (!completionMarker.exists()) {
            pendingMarker.writeText("ok")
            if (!pendingMarker.renameTo(completionMarker) && !completionMarker.exists()) {
                runCatching {
                    pendingMarker.copyTo(completionMarker, overwrite = true)
                    pendingMarker.delete()
                }
                check(completionMarker.exists()) { "completion marker could not be written" }
            }
        }
        return ChapterDownloadOutcome(
            onDisk = onDisk,
            total = total,
            markedComplete = completionMarker.exists()
        )
    }

    /**
     * Downloads one page to [outFile] via a `.part` file + rename.
     *
     * @return true when the page was fetched by this call, false when a
     *   non-empty file was already on disk (the resume path).
     */
    private suspend fun downloadPage(pageUrl: String, referer: String, outFile: File): Boolean {
        // H-2: resume trusts only a non-empty file that still sniffs as an
        // image (this engine only ever writes magic-validated pages). An
        // invalid leftover is deleted and re-fetched below.
        if (outFile.exists() && outFile.length() > 0L && outFile.hasImageMagic()) return false
        if (outFile.exists()) outFile.delete()

        val reqBuilder = Request.Builder()
            .url(pageUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
        // M-10: non-ASCII/CRLF header values throw IllegalArgumentException
        // inside OkHttp — percent-encode at the boundary (AGENTS.md).
        if (referer.isNotBlank()) reqBuilder.header("Referer", referer.encodeForHeader())
        // U-13: a cancelled cookie lookup must abort the page download, not
        // silently continue with no Cookie header (zombie write after the
        // worker was cancelled).
        suspendRunCatching { resolveCookieForUrl(settingsRepository, pageUrl) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { reqBuilder.header("Cookie", it.encodeCookieForHeader()) }

        val tempFile = File(outFile.absolutePath + ".part")
        if (tempFile.exists()) tempFile.delete()
        val call = okHttpClient.newCall(reqBuilder.build())
        // M-4 (audit A): the blocking execute() is not cancellable by itself —
        // tie the Call's lifetime to the coroutine so a cancelled worker
        // stops streaming instead of writing into a torn-down directory.
        currentCoroutineContext()[kotlinx.coroutines.Job]
            ?.invokeOnCompletion { cause -> if (cause is CancellationException) runCatching { call.cancel() } }
        call.execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} for $pageUrl")
            val body = response.body ?: error("Empty body for $pageUrl")
            // Per-file cap: a pathological response must not stream unbounded to disk.
            var copied = 0L
            body.byteStream().use { input ->
                tempFile.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > MAX_PAGE_BYTES) error("Page exceeds size cap for $pageUrl")
                        out.write(buf, 0, n)
                    }
                }
            }
        }
        // An HTTP-200 HTML challenge/block page must not complete as N.jpg:
        // size floor + magic sniff engage the existing MAX_DOWNLOAD_ATTEMPTS retry.
        if (tempFile.length() < MIN_PAGE_BYTES || !tempFile.hasImageMagic()) {
            tempFile.delete()
            error("Downloaded non-image body for $pageUrl")
        }
        check(tempFile.renameTo(outFile)) { "page rename failed for $pageUrl" }
        return true
    }

    /**
     * H-2: counts only the expected indices `1..total` — a leftover `99.jpg`
     * from a longer earlier page list, or any other foreign image file,
     * can never inflate progress or satisfy the completion check.
     */
    private fun existingPageCount(dir: File, total: Int): Int {
        if (total <= 0) return 0
        var count = 0
        for (index in 1..total) {
            val present = PAGE_EXTENSIONS.any { ext ->
                val candidate = File(dir, "$index.$ext")
                candidate.isFile && candidate.length() > 0L
            }
            if (present) count++
        }
        return count
    }

    /**
     * H-2 sidecar gate, run at the start of every attempt:
     * - sidecar present and matching → resume trusted pages as-is;
     * - sidecar present but stale (page list changed: shrunk, grown, or a
     *   URL rotated) → wipe page files/markers/`.part` staging and restart;
     * - no sidecar and no completion marker (legacy partial dir, or a fresh
     *   dir) → untrusted leftovers are wiped fail-safe; a fresh dir simply
     *   has nothing to wipe;
     * - no sidecar but a completion marker (legacy completed chapter) →
     *   adopt: record the expectation, keep the readable pages. Deleting a
     *   chapter the user can already read offline would be data loss, and
     *   the enqueue dedup means the engine only re-runs here when a fresh
     *   download was explicitly requested anyway.
     * The sidecar is (re)written before any page is fetched, so a crash
     * mid-chapter still leaves the expectation on disk for the next attempt.
     */
    private fun prepareChapterDirForPages(pages: List<String>, targetDir: File) {
        val expected = expectedPagesHash(pages)
        val sidecar = File(targetDir, PAGES_SIDECAR)
        if (sidecar.isFile) {
            // F-L1 + Round-3 C L-3: the sidecar is a 64-char hex hash.
            // The length pre-check is only a fast path — the read itself
            // is bounded (readCappedBackupText, the same capped reader
            // the metadata path uses), so a file that grows between the
            // check and the read still cannot load unbounded into
            // memory. TooLarge lands in getOrDefault("") -> mismatch ->
            // the existing wipe-and-restart path below.
            val recorded = if (sidecar.length() > MAX_SIDECAR_BYTES) {
                ""
            } else {
                runCatching {
                    sidecar.inputStream().use { readCappedBackupText(it, MAX_SIDECAR_BYTES) }.trim()
                }.getOrDefault("")
            }
            if (recorded != expected) wipeChapterPageFiles(targetDir)
        } else if (!File(targetDir, COMPLETION_MARKER).exists()) {
            wipeChapterPageFiles(targetDir)
        }
        // Round-3 F-H2-2/F-H2-3: on every branch (including matching /
        // adopted dirs), delete foreign numbered files whose stem is
        // outside 1..pages.size — the reader serves every numbered
        // image, so a leftover 99.jpg would become a phantom tail
        // page — and delete a png/webp alias when the canonical .jpg
        // for the same stem also exists (the reader would otherwise
        // serve the same page twice). A png/webp with NO .jpg sibling
        // (legacy-only page) is kept.
        targetDir.listFiles()?.forEach { file ->
            if (!file.isFile || !PAGE_FILE_REGEX.matches(file.name.lowercase())) return@forEach
            val stem = file.nameWithoutExtension.toIntOrNull() ?: return@forEach
            val ext = file.extension.lowercase()
            if (stem < 1 || stem > pages.size) {
                file.delete()
            } else if (ext != "jpg" && File(targetDir, "$stem.jpg").exists()) {
                file.delete()
            }
        }
        sidecar.writeText(expected)
    }

    /** Deletes this chapter's page files, staging files and markers (never the directory). */
    private fun wipeChapterPageFiles(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name.lowercase()
            if (PAGE_FILE_REGEX.matches(name) ||
                name.endsWith(".part") ||
                name == COMPLETION_MARKER ||
                name == COMPLETION_MARKER_PART
            ) {
                file.delete()
            }
        }
    }

    companion object {
        /** Marker written only when every page of the chapter is on disk. */
        const val COMPLETION_MARKER = ".completed"

        /** Staging name for the completion marker (atomic rename source). */
        const val COMPLETION_MARKER_PART = ".completed.part"

        /** H-2 expectation sidecar: SHA-256 of the joined page URLs. */
        const val PAGES_SIDECAR = ".pages.sha256"

        private const val PARALLEL_DOWNLOADS = 4
        private const val MAX_SIDECAR_BYTES = 4096L
        private const val MIN_PAGE_BYTES = 1024L
        private const val MAX_PAGE_BYTES = 50L * 1024L * 1024L
        private val PAGE_EXTENSIONS = setOf("jpg", "png", "webp")
        private val PAGE_FILE_REGEX = Regex("""\d+\.(jpg|png|webp)""")

        /** H-2: stable fingerprint of the expected page list (index order matters). */
        internal fun expectedPagesHash(pages: List<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(pages.joinToString("\n").toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Identical to the surviving copy in `StellarFlavourKeyFetcher` (the deleted
 * `BaseScraperImpl` helper): percent-encodes non-ASCII so a URL is safe as a
 * Referer header. Falls back to the raw value when the URL cannot be parsed.
 */
internal fun String.encodeForHeader(): String = runCatching {
    val u = java.net.URL(this)
    java.net.URI(u.protocol, u.userInfo, u.host, u.port, u.path, u.query, u.ref)
        .toASCIIString()
}.getOrDefault(this.filter { it != '\r' && it != '\n' })

/**
 * Round-3 F-M10-1: Cookie values (`name=value; name2=value2`) are not
 * URLs — the URL-shaped [encodeForHeader] only worked for them by
 * parse-failure fallback accident, and a value that happened to parse
 * as a URL would be mangled. Cookie encoder instead: strip CR/LF
 * (header injection) and percent-encode non-ASCII / control chars as
 * UTF-8 %XX, leaving printable ASCII untouched.
 */
internal fun String.encodeCookieForHeader(): String {
    val sb = StringBuilder(length)
    for (ch in this) {
        when {
            ch == '\r' || ch == '\n' -> Unit
            ch.code in 32..126 -> sb.append(ch)
            else -> ch.toString().toByteArray(Charsets.UTF_8)
                .forEach { b -> sb.append("%02X".format(b.toInt() and 0xFF)) }
        }
    }
    return sb.toString()
}

/** Result of one [ChapterDownloadEngine.downloadChapterPages] run. */
data class ChapterDownloadOutcome(
    /** Pages present on disk when the run finished. */
    val onDisk: Int,
    /** Pages the chapter was supposed to have. */
    val total: Int,
    /** True when the completion marker exists (the chapter is readable). */
    val markedComplete: Boolean
)
