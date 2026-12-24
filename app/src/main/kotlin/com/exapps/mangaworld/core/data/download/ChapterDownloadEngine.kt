package com.exapps.mangaworld.core.data.download

import android.graphics.BitmapFactory
import android.os.StatFs
import com.exapps.mangaworld.core.data.readCappedBackupText
import com.exapps.mangaworld.core.data.resolveCookieForUrl
import com.exapps.mangaworld.core.source.plugins.HostNotAllowedException
import com.exapps.mangaworld.core.util.encodeForHeader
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
     * NET-11 seam: available bytes on [File]'s volume. Default is StatFs on
     * the target path (the downloads root's volume, not internal storage),
     * falling back to [File.usableSpace] when StatFs is unavailable (the
     * JVM stub in unit tests throws; an unmounted Android volume reports
     * 0 from both, which fails safe into the floor check). Internal var so
     * JVM tests can pin the floor without a device; Hilt construction is
     * unaffected (no extra constructor binding).
     */
    internal var availableBytesProvider: (File) -> Long = { file -> availableBytesOnVolume(file) }

    /**
     * NET-06 seam: header-bounds validity (width/height > 0 via a
     * bounds-only decode — the `CloudinaryUploader`/`NotificationBitmapLoader`
     * precedent). A decoder that cannot run at all (JVM stub) passes: the
     * magic + size floor + Content-Length + structural-trailer checks still
     * apply, and a real decode reporting no dimensions fails.
     *
     * Residual, stated honestly: a structurally complete trailer over
     * corrupt scan data can still pass (full decode per page is
     * disproportionate) — but the realistic truncation shape (chunked body
     * cut mid-scan, no declared length) now fails the structural check in
     * [isUsablePageFile] (`File.hasCompleteImageStructure`, Slice A2):
     * JPEG EOI / PNG IEND / GIF trailer / WebP RIFF-size / HEIF box-walk.
     */
    internal var pageBoundsValidator: (File) -> Boolean = { file ->
        runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            options.outWidth > 0 && options.outHeight > 0
        }.getOrDefault(true)
    }

    /**
     * NET-06 single usability predicate for BOTH the download and resume
     * paths (and completion recounts): size floor + image magic +
     * structural completeness (Slice A2: trailer/box validation in
     * `File.hasCompleteImageStructure`, head+tail reads only) + bounds
     * decode. Previously resume trusted any non-empty magic-valid file
     * (16-byte sniff) and recounts counted any non-empty expected-index
     * file, so a truncated/polyglot page could complete a chapter.
     *
     * Write-path gate only by design: the reader's local-page filter
     * (`getLocalChapterPages`, hot path) stays length+magic — pages that
     * reached disk through this engine are already structurally validated.
     */
    internal fun isUsablePageFile(file: File): Boolean =
        file.isFile && file.length() >= MIN_PAGE_BYTES && file.hasImageMagic() &&
            file.hasCompleteImageStructure() && pageBoundsValidator(file)

    /** NET-11: throws [InsufficientStorageException] below the reserve floor. */
    private fun checkStorageFloor(dir: File) {
        // StatFs/usableSpace need an EXISTING path: a not-yet-created page
        // file reports failure/0, which would false-block every fresh
        // download. Stat the nearest existing ancestor (the chapter dir,
        // same volume) instead.
        val existing = if (dir.exists()) dir else dir.parentFile ?: dir
        if (availableBytesProvider(existing) < MIN_FREE_BYTES) throw InsufficientStorageException()
    }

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
        // NET-11 entry floor — only when pages still need writing, so a
        // chapter already fully on disk (idempotent re-run) completes even
        // on a nearly-full volume. Per-page/per-chunk checks in
        // downloadPage cover the long-download tail. No UI warn-but-proceed
        // seam reaches the engine (manual and auto downloads share this
        // path), so the floor is a hard engine token for both — see the
        // impl report; an auto-only pre-flight belongs in AutoDownloadWorker.
        if (done < total) checkStorageFloor(targetDir)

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
                        } catch (e: InsufficientStorageException) {
                            // NET-11: the storage token must survive the
                            // per-page isolation below — a full disk stops
                            // the chapter (and its siblings) with its cause.
                            throw e
                        } catch (e: HostNotAllowedException) {
                            // IMG-06: the host-gate token must survive the
                            // per-page isolation exactly like the storage
                            // token — a CDN missing from the gate's declared
                            // hosts stops the chapter with its cause, and
                            // the worker renders host_not_allowed instead
                            // of the generic download_error.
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
        // H-2 + NET-06: resume trusts only a usable page file (size floor +
        // magic + bounds — this engine only ever writes validated pages).
        // An invalid leftover is deleted and re-fetched below.
        if (outFile.exists() && isUsablePageFile(outFile)) return false
        if (outFile.exists()) outFile.delete()
        // NET-11 per-page floor: a multi-chapter run must stop before the
        // next page starts filling the last of the reserve.
        checkStorageFloor(outFile)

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
        var copied = 0L
        // Declared length (-1 when chunked/unknown): compared after the
        // copy below (NET-06) — a cleanly-closed truncated body is the
        // common server-failure shape the magic sniff cannot see.
        var declaredLength = -1L
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code} for $pageUrl")
                val body = response.body ?: error("Empty body for $pageUrl")
                declaredLength = body.contentLength()
                // Per-file cap: a pathological response must not stream unbounded to disk.
                body.byteStream().use { input ->
                    tempFile.outputStream().use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            copied += n
                            if (copied > MAX_PAGE_BYTES) error("Page exceeds size cap for $pageUrl")
                            // NET-11 per-chunk floor: stop streaming before
                            // this page eats into the reserve.
                            checkStorageFloor(outFile)
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (declaredLength >= 0L && copied != declaredLength) {
                error("Truncated body for $pageUrl ($copied of $declaredLength bytes)")
            }
            // An HTTP-200 HTML challenge/block page must not complete as N.jpg:
            // the shared NET-06 usability predicate (size floor + magic +
            // bounds) engages the existing MAX_DOWNLOAD_ATTEMPTS retry.
            if (!isUsablePageFile(tempFile)) {
                error("Downloaded non-image body for $pageUrl")
            }
            check(tempFile.renameTo(outFile)) { "page rename failed for $pageUrl" }
        } catch (t: Throwable) {
            // IMG-06: catch-all around copy + validation + rename. EVERY
            // failure path — cancellation, mid-stream IOException, size
            // cap, truncation, non-image body, rename failure — deletes
            // the .part staging file before rethrowing; the previous
            // shape only cleaned up for InsufficientStorageException and
            // left <n>.jpg.part litter on every other failure. Rethrow
            // preserves CancellationException semantics (and every typed
            // token): never a bare runCatching swallow.
            tempFile.delete()
            throw t
        }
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
            // NET-06: recounts use the same usability predicate as the
            // download/resume paths — a non-empty but unusable expected
            // file (truncated/polyglot) no longer counts toward completion.
            val present = PAGE_EXTENSIONS.any { ext ->
                isUsablePageFile(File(dir, "$index.$ext"))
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

        /** NET-11: free-space reserve floor (500 MB) on the downloads volume. */
        internal const val MIN_FREE_BYTES = 500L * 1024L * 1024L
        private val PAGE_EXTENSIONS = setOf("jpg", "png", "webp")
        private val PAGE_FILE_REGEX = Regex("""\d+\.(jpg|png|webp)""")

        /** H-2: stable fingerprint of the expected page list (index order matters). */
        internal fun expectedPagesHash(pages: List<String>): String =
            com.exapps.mangaworld.core.util.sha256Hex(
                pages.joinToString("\n").toByteArray(Charsets.UTF_8)
            )
    }
}

// OVER-07: String.encodeForHeader() is single-sourced in
// core.util.HeaderEncoding (the CR/LF-stripping variant this file carried
// is now canonical for every caller, incl. StellarFlavourKeyFetcher).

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

/**
 * NET-11 stable token: thrown when the downloads volume falls below the
 * reserve floor ([ChapterDownloadEngine.MIN_FREE_BYTES]). The worker maps
 * engine failures to its generic stable `download_error` token today; this
 * type keeps the storage-full cause distinguishable in logs/tests without
 * persisting any localised string.
 */
internal class InsufficientStorageException :
    IllegalStateException("insufficient_storage")

/**
 * NET-11 shared floor probe (Slice A2): available bytes on [file]'s volume —
 * StatFs, falling back to [File.usableSpace] when StatFs is unavailable (the
 * JVM stub in unit tests throws; an unmounted Android volume reports 0 from
 * both, which fails safe into the floor checks). Callers must pass an
 * EXISTING path on the target volume (StatFs/usableSpace need one; a
 * not-yet-created file reports failure/0). Single source for the engine
 * provider default, the cover-copy floor (DownloadQueueManager) and the
 * import floor (via the DownloadQueueManager companion facade).
 */
internal fun availableBytesOnVolume(file: File): Long =
    runCatching { StatFs(file.absolutePath).availableBytes }
        .getOrElse { file.usableSpace }

/** Result of one [ChapterDownloadEngine.downloadChapterPages] run. */
data class ChapterDownloadOutcome(
    /** Pages present on disk when the run finished. */
    val onDisk: Int,
    /** Pages the chapter was supposed to have. */
    val total: Int,
    /** True when the completion marker exists (the chapter is readable). */
    val markedComplete: Boolean
)
