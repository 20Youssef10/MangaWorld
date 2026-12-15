package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.data.remote.scraper.StellarDecryptInterceptor
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.data.remote.scraper.sniffImageMime
import io.mockk.every
import io.mockk.mockk
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Stellar CDN interceptor: host-gated transparent decryption. Non-matching traffic
 * passes through untouched; missing keys and bad tags fail open to the original
 * bytes (Coil renders its error state) — nothing here can crash image loading.
 * Pure OkHttp + javax.crypto: fully JVM-testable, no Android, no Coil internals.
 */
class StellarDecryptInterceptorTest {

    private val chapter = "https://stellarsaber.pro/chapter/kengan-ashura-x/"
    private val binUrl = "https://cdn-stellarsaber.com/stellar-cdn/abc123.bin"
    private val key = ByteArray(16) { (it * 3).toByte() }

    private fun webpBytes(): ByteArray =
        "RIFF....WEBP".toByteArray(Charsets.UTF_8) + ByteArray(64) { it.toByte() }

    private fun encryptedBin(plain: ByteArray): ByteArray {
        val iv = ByteArray(12) { 9 }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain)
    }

    private fun request(url: String = binUrl, referer: String? = chapter): Request =
        Request.Builder().url(url).apply {
            if (referer != null) header("Referer", referer)
            header("User-Agent", "t")
        }.build()

    private fun responseFor(request: Request, bytes: ByteArray, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "err")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    private fun chainReturning(response: Response, request: Request): Interceptor.Chain {
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns request
        every { chain.proceed(any()) } returns response
        return chain
    }

    @Test
    fun decryptsMatchingTraffic() {
        val plain = webpBytes()
        val req = request()
        val store = StellarKeyStore().also { it.put(chapter, key) }
        val out = StellarDecryptInterceptor(store).intercept(chainReturning(responseFor(req, encryptedBin(plain)), req))
        assertArrayEquals(plain, out.body!!.bytes())
        assertEquals("image/webp", out.body!!.contentType().toString())
    }

    @Test
    fun nonMatchingTrafficPassesThroughUntouched() {
        val plain = webpBytes()
        val req = request(url = "https://ar.kenmanga.com/wp-content/uploads/cover.webp")
        val resp = responseFor(req, plain)
        val store = StellarKeyStore().also { it.put(chapter, key) }
        assertSame(resp, StellarDecryptInterceptor(store).intercept(chainReturning(resp, req)))
    }

    @Test
    fun missingKeyPassesOriginalBytesThrough() {
        val bin = encryptedBin(webpBytes())
        val req = request()
        val out = StellarDecryptInterceptor(StellarKeyStore())
            .intercept(chainReturning(responseFor(req, bin), req))
        assertArrayEquals(bin, out.body!!.bytes())
    }

    @Test
    fun tamperedPayloadPassesThroughWithoutCrash() {
        val bin = encryptedBin(webpBytes()).also { it[30] = (it[30].toInt() xor 1).toByte() }
        val req = request()
        val store = StellarKeyStore().also { it.put(chapter, key) }
        val out = StellarDecryptInterceptor(store).intercept(chainReturning(responseFor(req, bin), req))
        // Original (still encrypted) bytes flow on; Coil renders its error state.
        assertArrayEquals(bin, out.body!!.bytes())
    }

    @Test
    fun missingRefererSkipsDecryption() {
        val bin = encryptedBin(webpBytes())
        val req = request(referer = null)
        val store = StellarKeyStore().also { it.put(chapter, key) }
        val out = StellarDecryptInterceptor(store).intercept(chainReturning(responseFor(req, bin), req))
        assertArrayEquals(bin, out.body!!.bytes())
    }

    /** Counting source: generates bytes on the fly, never materialises [total]. */
    private class GeneratingSource(private val total: Long) : Source {
        var produced: Long = 0
            private set

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (produced >= total) return -1L
            val count = minOf(byteCount, total - produced, 8192L).toInt()
            sink.write(ByteArray(count) { 0xFF.toByte() })
            produced += count
            return count.toLong()
        }

        override fun close() {}

        override fun timeout(): Timeout = Timeout.NONE
    }

    private fun generatingBody(source: GeneratingSource, declaredLength: Long): ResponseBody =
        object : ResponseBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = declaredLength
            override fun source(): BufferedSource = source.buffer()
        }

    @Test
    fun oversizedDeclaredBinReturnsSynthetic502WithoutReadingBody() {
        val declared = StellarDecryptInterceptor.MAX_BIN_BYTES + 1
        val source = GeneratingSource(declared)
        val req = request()
        val resp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(generatingBody(source, declared))
            .build()
        val store = StellarKeyStore().also { it.put(chapter, key) }
        val out = StellarDecryptInterceptor(store).intercept(chainReturning(resp, req))
        assertEquals(502, out.code)
        assertEquals(0L, source.produced)
        assertEquals(0, out.body!!.bytes().size)
    }

    @Test
    fun oversizedChunkedBinReturnsSynthetic502AtCap() {
        val source = GeneratingSource(StellarDecryptInterceptor.MAX_BIN_BYTES + 1024L * 1024L)
        val req = request()
        val resp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(generatingBody(source, -1L))
            .build()
        val store = StellarKeyStore().also { it.put(chapter, key) }
        val out = StellarDecryptInterceptor(store).intercept(chainReturning(resp, req))
        assertEquals(502, out.code)
        assertTrue("read must pass the cap before refusing", source.produced > StellarDecryptInterceptor.MAX_BIN_BYTES)
        assertTrue(
            "reads must stop at the cap, not drain the body",
            source.produced <= StellarDecryptInterceptor.MAX_BIN_BYTES + 64L * 1024L
        )
        assertEquals(0, out.body!!.bytes().size)
    }

    @Test
    fun sniffMime() {
        assertEquals("image/webp", sniffImageMime(webpBytes()))
        assertEquals("image/jpeg", sniffImageMime(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)))
        assertEquals(
            "image/png",
            sniffImageMime(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3, 4))
        )
        assertNull(sniffImageMime(byteArrayOf(1, 2, 3)))
    }
}

// Phase 8 deletion slice: the HijalaOwnershipTest that lived in this
// file tested hijalaOwnsChapter in the deleted builtin scrapers. The
// ownership rule is now guest-side (config chapterOwnershipPrefix);
// its coverage is MangaReaderGuestParityTest's synthetic
// hijalaOwnershipFiltersForeignChapterRows guest test.

