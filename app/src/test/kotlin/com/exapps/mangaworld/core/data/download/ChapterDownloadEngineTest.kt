package com.exapps.mangaworld.core.data.download

import com.exapps.mangaworld.core.source.plugins.HostNotAllowedException
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * U-33 (TODO 6): the chapter page loop, verified off-device.
 *
 * `ChapterDownloadWorker.doWork` used to own this loop inline, so it could
 * only ever run on a device. The loop now lives in [ChapterDownloadEngine]
 * (worker-agnostic) and this suite drives it with a fake HTTP interceptor —
 * the real engine, the real OkHttp client, the real file layout.
 *
 * What is pinned here:
 * - every page lands as `<n>.jpg` and the chapter gets its `.completed` marker;
 * - a dead page fails the chapter AFTER its siblings had their chance (the
 *   retry path depends on that ordering);
 * - an HTTP-200 HTML challenge page never becomes a page file;
 * - a resumed chapter does not re-download what is already on disk;
 * - the completion marker is idempotent.
 */
class ChapterDownloadEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var targetDir: File
    private lateinit var requestedUrls: MutableList<String>
    private lateinit var responses: MutableMap<String, Pair<Int, ByteArray>>
    private lateinit var engine: ChapterDownloadEngine

    /**
     * ≥1 KiB, structurally complete JPEG (SOI header + filler + EOI tail):
     * the engine rejects smaller / non-image / truncated bodies (NET-06).
     */
    private val pageBytes: ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(2048) { 0x11 } +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private val htmlBytes: ByteArray =
        "<!doctype html><html><body>blocked</body></html>".toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        targetDir = tmp.newFolder("chapter")
        requestedUrls = mutableListOf()
        responses = mutableMapOf()

        val client = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls += url
                val (code, bytes) = responses[url] ?: (404 to "nf".toByteArray(Charsets.UTF_8))
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(bytes.toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }
        ).build()

        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepository.getCookies(any()) } returns flowOf(null)

        engine = ChapterDownloadEngine(client, settingsRepository)
        // NET-11: pin the storage seam so the suite is hermetic on any
        // runner disk; the floor test overrides it to 0 explicitly.
        engine.availableBytesProvider = { Long.MAX_VALUE }
    }

    @Test
    fun `downloads every page and writes the completion marker`() = runBlocking {
        val pages = listOf(
            "https://cdn.x.com/p1.jpg",
            "https://cdn.x.com/p2.jpg",
            "https://cdn.x.com/p3.jpg"
        )
        pages.forEach { responses[it] = 200 to pageBytes }

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        assertEquals(3, outcome.onDisk)
        assertEquals(3, outcome.total)
        assertTrue(outcome.markedComplete)
        assertEquals(pages, requestedUrls)
        listOf("1.jpg", "2.jpg", "3.jpg").forEach { name ->
            val file = File(targetDir, name)
            assertTrue("$name missing", file.exists())
            assertEquals(pageBytes.size.toLong(), file.length())
        }
        assertTrue(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
        // No staging file is left behind.
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER_PART).exists())
        assertFalse(File(targetDir, "1.jpg.part").exists())
    }

    @Test
    fun `a dead page fails the chapter but keeps the good pages on disk`() = runBlocking {
        val pages = listOf(
            "https://cdn.x.com/p1.jpg",
            "https://cdn.x.com/p2.jpg",
            "https://cdn.x.com/p3.jpg"
        )
        responses[pages[0]] = 200 to pageBytes
        responses[pages[2]] = 200 to pageBytes
        // pages[1] stays unstubbed → 404.

        try {
            engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
            fail("a dead page must fail the chapter")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("incomplete download") == true)
        }

        // The siblings had their chance — their files are on disk.
        assertTrue(File(targetDir, "1.jpg").exists())
        assertTrue(File(targetDir, "3.jpg").exists())
        assertFalse(File(targetDir, "2.jpg").exists())
        // No marker: the chapter is not readable.
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    @Test
    fun `an HTML challenge body never becomes a page file`() = runBlocking {
        val url = "https://cdn.x.com/p1.jpg"
        responses[url] = 200 to htmlBytes

        try {
            engine.downloadChapterPages(listOf(url), referer = "", targetDir = targetDir)
            fail("a challenge page must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }

        assertFalse(File(targetDir, "1.jpg").exists())
        // The rejected body is not left behind as a staging file either.
        assertFalse(File(targetDir, "1.jpg.part").exists())
    }

    @Test
    fun `a resumed chapter does not re-download what is already on disk`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        responses[pages[0]] = 200 to pageBytes
        // First attempt: p2 dies — 1.jpg lands and the H-2 sidecar is written.
        try {
            engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
            fail("first attempt must fail on the dead page")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }
        requestedUrls.clear()
        responses[pages[1]] = 200 to pageBytes

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        assertEquals(2, outcome.onDisk)
        assertTrue(outcome.markedComplete)
        // Only the missing page was fetched (sidecar matched → trusted resume).
        assertEquals(listOf(pages[1]), requestedUrls)
    }

    @Test
    fun `a changed page list wipes stale pages and restarts clean`() = runBlocking {
        val v2Bytes: ByteArray =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
                ByteArray(2048) { 0x22 } +
                byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        val first = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        responses[first[0]] = 200 to pageBytes
        // p2 dead on attempt 1: 1.jpg (old bytes) + sidecar[first] on disk.
        try {
            engine.downloadChapterPages(first, referer = "", targetDir = targetDir)
            fail("first attempt must fail on the dead page")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }
        requestedUrls.clear()

        // Same first URL, rotated second URL: the list fingerprint differs,
        // so even page 1 must be re-fetched rather than paired with new URLs.
        val rotated = listOf(first[0], "https://cdn.x.com/p2-rotated.jpg")
        responses[rotated[0]] = 200 to v2Bytes
        responses[rotated[1]] = 200 to v2Bytes

        val outcome = engine.downloadChapterPages(rotated, referer = "", targetDir = targetDir)

        assertTrue(outcome.markedComplete)
        assertEquals(rotated, requestedUrls)
        assertEquals(v2Bytes.size.toLong(), File(targetDir, "1.jpg").length())
        assertTrue(File(targetDir, "1.jpg").readBytes().contentEquals(v2Bytes))
    }

    @Test
    fun `a shrunk page list completes without leftover tail pages counting`() = runBlocking {
        val three = listOf(
            "https://cdn.x.com/p1.jpg",
            "https://cdn.x.com/p2.jpg",
            "https://cdn.x.com/p3.jpg"
        )
        responses[three[0]] = 200 to pageBytes
        responses[three[1]] = 200 to pageBytes
        // p3 dead on attempt 1.
        try {
            engine.downloadChapterPages(three, referer = "", targetDir = targetDir)
            fail("first attempt must fail on the dead page")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }
        requestedUrls.clear()

        val two = three.take(2)
        val outcome = engine.downloadChapterPages(two, referer = "", targetDir = targetDir)

        assertEquals(2, outcome.onDisk)
        assertTrue(outcome.markedComplete)
        // The changed list wiped the directory: both pages re-fetched, and
        // no stale 3.jpg survives to be served as a phantom third page.
        assertEquals(two, requestedUrls)
        assertFalse(File(targetDir, "3.jpg").exists())
    }

    @Test
    fun `foreign extra page files never count toward completion`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        responses[pages[0]] = 200 to pageBytes
        try {
            engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
            fail("first attempt must fail on the dead page")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }
        // Foreign leftovers from some other chapter attempt.
        File(targetDir, "99.jpg").writeBytes(pageBytes)
        File(targetDir, "3.jpg").writeBytes(pageBytes)
        requestedUrls.clear()
        responses[pages[1]] = 200 to pageBytes

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        // Counted over expected indices 1..2 only.
        assertEquals(2, outcome.onDisk)
        assertEquals(listOf(pages[1]), requestedUrls)
        // Round-3 F-H2-2: foreign numbered files outside 1..total are
        // deleted by prepareChapterDirForPages on every branch — the
        // reader serves every numbered image, so 99.jpg/3.jpg left on
        // disk would become phantom tail pages.
        assertFalse(File(targetDir, "99.jpg").exists())
        assertFalse(File(targetDir, "3.jpg").exists())
    }

    @Test
    fun `oversized sidecar is rejected as mismatch and refetches`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        pages.forEach { responses[it] = 200 to pageBytes }
        // F-L1: the sidecar is a 64-char hash. A >4 KiB sidecar (even one
        // starting with the right hash) is treated as a mismatch without
        // being read whole: pages are wiped and re-fetched.
        File(targetDir, "1.jpg").writeBytes(pageBytes)
        val hash = ChapterDownloadEngine.expectedPagesHash(pages)
        File(targetDir, ChapterDownloadEngine.PAGES_SIDECAR)
            .writeText(hash + "x".repeat(5000))

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        assertTrue(outcome.markedComplete)
        assertEquals(pages, requestedUrls)
    }

    @Test
    fun `legacy partial dir without sidecar is wiped fail-safe`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        pages.forEach { responses[it] = 200 to pageBytes }
        // Pre-H-2 partial: non-empty 1.jpg, no sidecar, no marker — the
        // files were written against an unknown page list, so they are not
        // trusted even though they look complete.
        File(targetDir, "1.jpg").writeBytes(pageBytes)

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        assertTrue(outcome.markedComplete)
        assertEquals(pages, requestedUrls)
    }

    @Test
    fun `legacy completed dir without sidecar is adopted not wiped`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg")
        // Pre-H-2 completed chapter a user can already read offline: the
        // engine must adopt (write sidecar, keep pages), never destroy it.
        File(targetDir, "1.jpg").writeBytes(pageBytes)
        File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).writeText("ok")
        // No stub for p1: any fetch would 404 and fail the chapter.

        val outcome = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)

        assertTrue(outcome.markedComplete)
        assertEquals(1, outcome.onDisk)
        assertTrue(requestedUrls.isEmpty())
        assertTrue(File(targetDir, "1.jpg").exists())
    }

    @Test
    fun `the completion marker is idempotent`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg")
        responses[pages[0]] = 200 to pageBytes

        val first = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
        assertTrue(first.markedComplete)

        // A second run must not fail because the marker already exists.
        val second = engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
        assertTrue(second.markedComplete)
        assertEquals(1, second.onDisk)
        assertTrue(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    @Test
    fun `progress is reported for the chapter`() = runBlocking {
        val pages = listOf("https://cdn.x.com/p1.jpg", "https://cdn.x.com/p2.jpg")
        pages.forEach { responses[it] = 200 to pageBytes }
        val seen = mutableListOf<Pair<Int, Int>>()

        engine.downloadChapterPages(
            pages = pages,
            referer = "",
            targetDir = targetDir,
            onProgress = { done, total -> seen += done to total }
        )

        // The first report is the pre-flight count, the last one is the
        // disk-truthful recount.
        assertTrue(seen.isNotEmpty())
        assertEquals(0 to 2, seen.first())
        assertEquals(2 to 2, seen.last())
    }

    @Test
    fun `storage floor blocks downloads with the stable token and writes nothing`() = runBlocking {
        // NET-11: below the 500 MB reserve the engine fails with its typed
        // token before any page is fetched or written.
        engine.availableBytesProvider = { 0L }
        val pages = listOf("https://cdn.x.com/p1.jpg")
        responses[pages[0]] = 200 to pageBytes

        try {
            engine.downloadChapterPages(pages, referer = "", targetDir = targetDir)
            fail("a below-floor volume must fail the chapter")
        } catch (expected: InsufficientStorageException) {
            assertEquals("insufficient_storage", expected.message)
        }
        assertTrue(requestedUrls.isEmpty())
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    @Test
    fun `a body shorter than its declared length never completes`() = runBlocking {
        // NET-06: a cleanly-closed truncated body (declared Content-Length
        // past the actual bytes) is rejected even though magic+size pass.
        val lyingBody = object : ResponseBody() {
            override fun contentType() = "image/jpeg".toMediaType()
            override fun contentLength() = pageBytes.size + 5000L
            override fun source(): Buffer = Buffer().write(pageBytes)
        }
        val lyingClient = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(lyingBody)
                    .build()
            }
        ).build()
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepository.getCookies(any()) } returns flowOf(null)
        val strictEngine = ChapterDownloadEngine(lyingClient, settingsRepository)
        strictEngine.availableBytesProvider = { Long.MAX_VALUE }

        try {
            strictEngine.downloadChapterPages(
                listOf("https://cdn.x.com/p1.jpg"), referer = "", targetDir = targetDir
            )
            fail("a truncated body must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download (truncation rejected per page)
        }
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    // NET-06 (Slice A2): a header-valid JPEG cut mid-scan (no EOI tail) is
    // rejected even when its declared length honestly matches the bytes —
    // the structural trailer check is the only guard that can see it.
    @Test
    fun `truncated JPEG without EOI never completes`() = runBlocking {
        val truncated = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(2048) { 0x11 }
        val url = "https://cdn.x.com/p1.jpg"
        responses[url] = 200 to truncated

        try {
            engine.downloadChapterPages(listOf(url), referer = "", targetDir = targetDir)
            fail("a truncated JPEG must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download (structure rejected per page)
        }
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, "1.jpg.part").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    // NET-06 (Slice A2): the chunked case — no declared length at all, body
    // cleanly closed but cut mid-scan. Content-Length equality cannot fire;
    // the structural check must.
    @Test
    fun `chunked truncated JPEG without length never completes`() = runBlocking {
        val truncated = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(2048) { 0x11 }
        val chunkedBody = object : ResponseBody() {
            override fun contentType() = "image/jpeg".toMediaType()
            override fun contentLength() = -1L
            override fun source(): Buffer = Buffer().write(truncated)
        }
        val strictEngine = engineServing(chunkedBody)

        try {
            strictEngine.downloadChapterPages(
                listOf("https://cdn.x.com/p1.jpg"), referer = "", targetDir = targetDir
            )
            fail("a chunked truncated JPEG must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download (structure rejected per page)
        }
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    // IMG-06 (.part cleanup): the copy block had a catch-all installed so
    // every failure deletes the .part staging file — cancellation and
    // HTTP/mid-stream failures included. The previous shape only deleted
    // for InsufficientStorageException.

    /**
     * A 200 body whose stream yields [bytes] from the preload buffer, then
     * throws [failure] on a subsequent read. Delegating [okio.Source]
     * wrapper around a preload [Buffer] — the follow-up read is where the
     * simulated failure lands (the engine has already created the .part
     * staging file by then, so its deletion is observable).
     */
    private fun failingBody(bytes: ByteArray, failure: () -> Throwable): ResponseBody {
        val delegate = Buffer().write(bytes)
        val source = object : okio.Source {
            private var reads = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                reads++
                if (reads > 1) throw failure()
                return delegate.read(sink, byteCount)
            }
            override fun timeout(): okio.Timeout = delegate.timeout()
            override fun close() = delegate.close()
        }
        return object : ResponseBody() {
            override fun contentType() = "image/jpeg".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun source(): okio.BufferedSource = source.buffer()
        }
    }

    private fun engineServing(body: ResponseBody): ChapterDownloadEngine {
        val client = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
        ).build()
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepository.getCookies(any()) } returns flowOf(null)
        return ChapterDownloadEngine(client, settingsRepository).apply {
            availableBytesProvider = { Long.MAX_VALUE }
        }
    }

    @Test
    fun `cancellation mid-stream leaves no part file`() = runBlocking {
        val strictEngine = engineServing(
            failingBody(pageBytes) { CancellationException("cancelled mid-stream") }
        )

        try {
            strictEngine.downloadChapterPages(
                listOf("https://cdn.x.com/p1.jpg"), referer = "", targetDir = targetDir
            )
            fail("cancellation must abort the chapter")
        } catch (expected: CancellationException) {
            // expected: the typed cancellation propagates, never swallowed
        }

        assertFalse("1.jpg.part must be cleaned up on cancellation", File(targetDir, "1.jpg.part").exists())
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    @Test
    fun `mid-stream IO failure leaves no part file`() = runBlocking {
        val strictEngine = engineServing(
            failingBody(pageBytes) { IOException("simulated mid-stream failure") }
        )

        try {
            strictEngine.downloadChapterPages(
                listOf("https://cdn.x.com/p1.jpg"), referer = "", targetDir = targetDir
            )
            fail("a mid-stream failure must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download (per-page isolation caught it)
        }

        // The engine opened 1.jpg.part before streaming — the catch-all
        // must have deleted it on the way out.
        assertFalse("1.jpg.part must be cleaned up on IO failure", File(targetDir, "1.jpg.part").exists())
        assertFalse(File(targetDir, "1.jpg").exists())
    }

    @Test
    fun `an HTTP error response leaves no part file`() = runBlocking {
        val url = "https://cdn.x.com/p1.jpg"
        responses[url] = 500 to pageBytes

        try {
            engine.downloadChapterPages(listOf(url), referer = "", targetDir = targetDir)
            fail("an HTTP 500 must fail the chapter")
        } catch (expected: IllegalStateException) {
            // expected: incomplete download
        }

        assertFalse(File(targetDir, "1.jpg.part").exists())
        assertFalse(File(targetDir, "1.jpg").exists())
        assertFalse(File(targetDir, ChapterDownloadEngine.COMPLETION_MARKER).exists())
    }

    @Test
    fun `host gate rejection survives per-page isolation with its type`() = runBlocking {
        // IMG-06: HostNotAllowedException thrown by the gated client must
        // reach the caller as itself (the worker maps it to the stable
        // host_not_allowed token), not collapse into the generic
        // incomplete-download failure.
        val client = OkHttpClient.Builder().addInterceptor(
            Interceptor { _ ->
                throw HostNotAllowedException("scraper fetch host not allowed: cdn.x.com")
            }
        ).build()
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepository.getCookies(any()) } returns flowOf(null)
        val gatedEngine = ChapterDownloadEngine(client, settingsRepository).apply {
            availableBytesProvider = { Long.MAX_VALUE }
        }

        try {
            gatedEngine.downloadChapterPages(
                listOf("https://cdn.x.com/p1.jpg"), referer = "", targetDir = targetDir
            )
            fail("a host-gate rejection must fail the chapter with its type")
        } catch (expected: HostNotAllowedException) {
            assertTrue(expected.message?.contains("cdn.x.com") == true)
        }

        assertFalse(File(targetDir, "1.jpg.part").exists())
        assertFalse(File(targetDir, "1.jpg").exists())
    }
}
