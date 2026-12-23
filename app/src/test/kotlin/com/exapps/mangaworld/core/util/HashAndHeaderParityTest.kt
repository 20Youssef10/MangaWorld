package com.exapps.mangaworld.core.util

import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import com.exapps.mangaworld.core.source.wasm.WasmRunnerFactory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * OVER-07 parity fixtures: the single-sourced `core.util` helpers must
 * reproduce the exact outputs the former per-file copies produced
 * (SHA-256 hex pins are compared byte-for-byte at plugin install/load;
 * the header encoder's CR/LF-stripping fallback is the canonical
 * behaviour every caller now shares).
 */
class HashAndHeaderParityTest {

    @Test
    fun sha256HexMatchesKnownVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".toByteArray(Charsets.UTF_8))
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0))
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "abc".sha256()
        )
    }

    @Test
    fun wasmDelegatesMatchUtil() {
        val bytes = "guest-bytes".toByteArray(Charsets.UTF_8)
        val expected = sha256Hex(bytes)
        assertEquals(expected, WasmRunnerFactory.sha256Hex(bytes))
        assertEquals(expected, WasmPluginLoader.sha256Hex(bytes))
    }

    @Test
    fun encodeForHeaderLeavesAsciiUrlUnchanged() {
        assertEquals(
            "https://example.com/manga/naruto",
            "https://example.com/manga/naruto".encodeForHeader()
        )
    }

    @Test
    fun encodeForHeaderPercentEncodesNonAscii() {
        assertEquals(
            "https://example.com/%D9%85%D8%A7%D9%86%D8%AC%D8%A7",
            "https://example.com/مانجا".encodeForHeader()
        )
    }

    @Test
    fun encodeForHeaderStripsCrLfOnParseFailure() {
        // Canonical (download-engine) fallback: unparseable input returns
        // the raw value MINUS CR/LF — the Stellar fetcher's former raw
        // fallback is gone, so a header value can never inject lines.
        assertEquals(
            "not a urlInjected: x",
            "not a url\r\nInjected: x".encodeForHeader()
        )
    }
}
