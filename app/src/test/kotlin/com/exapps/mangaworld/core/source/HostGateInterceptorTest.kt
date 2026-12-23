package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.HostGateInterceptor
import com.exapps.mangaworld.core.source.plugins.HostNotAllowedException
import com.exapps.mangaworld.core.source.plugins.ImageFetchGateInterceptor
import io.mockk.*
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * C-5: the descriptor-path network interceptor validates every hop against
 * the signed manifest's effective hosts (plus https/userinfo/port
 * discipline), and cookies never cross hosts. Mocked chain — no sockets.
 */
class HostGateInterceptorTest {

    private val allowed = setOf("starzmanga.com", "cdn.starzmanga.com")

    private fun chainFor(url: String, cookie: String? = null): Interceptor.Chain {
        val builder = Request.Builder().url(url).get()
        if (cookie != null) builder.header("Cookie", cookie)
        val request = builder.build()
        val chain: Interceptor.Chain = mockk()
        every { chain.request() } returns request
        every { chain.proceed(any()) } answers {
            Response.Builder()
                .request(firstArg())
                .protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .build()
        }
        return chain
    }

    private fun outgoing(chain: Interceptor.Chain): Request {
        val slot = slot<Request>()
        verify { chain.proceed(capture(slot)) }
        return slot.captured
    }

    @Test
    fun initialHopPassesAndSeedsTag() {
        val chain = chainFor("https://starzmanga.com/manga/", "sess=abc")
        HostGateInterceptor(allowed).intercept(chain)
        val out = outgoing(chain)
        // Same-host cookies stay; the initial host is tagged for later hops.
        assertEquals("sess=abc", out.header("Cookie"))
        assertEquals("starzmanga.com", out.tag(HostGateInterceptor.InitialHost::class.java)?.host)
    }

    @Test
    fun offAllowListHopThrows() {
        try {
            HostGateInterceptor(allowed).intercept(chainFor("https://evil.com/x"))
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("evil.com"))
        }
    }

    @Test
    fun offAllowListHopThrowsTypedHostNotAllowed() {
        // IMG-06: the allow-list rejection is the typed token the download
        // engine lets survive per-page isolation. Still an IOException, so
        // generic catch sites are unaffected.
        try {
            HostGateInterceptor(allowed).intercept(chainFor("https://evil.com/x"))
            fail("expected HostNotAllowedException")
        } catch (e: HostNotAllowedException) {
            assertTrue(e.message!!.contains("evil.com"))
        }
        // Hygiene failures (userinfo/port) stay plain IOException — they
        // are malformed-URL rejections, not allow-list decisions.
        try {
            HostGateInterceptor(allowed).intercept(chainFor("https://user@starzmanga.com/x"))
            fail("expected IOException")
        } catch (e: HostNotAllowedException) {
            fail("userinfo must stay a plain IOException, not the typed token")
        } catch (e: IOException) {
            // expected
        }
    }

    @Test
    fun userinfoAndPortHopsThrow() {
        try {
            HostGateInterceptor(allowed).intercept(chainFor("https://user@starzmanga.com/x"))
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("userinfo"))
        }
        try {
            HostGateInterceptor(allowed).intercept(chainFor("https://starzmanga.com:8443/x"))
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("port"))
        }
    }

    @Test
    fun crossHostHopStripsCookies() {
        // A follow-up request retagged from the initial host onto a second
        // allowed host must not carry the first host's cookies.
        val followUp = Request.Builder().url("https://cdn.starzmanga.com/i.png").get()
            .header("Cookie", "sess=abc")
            .tag(
                HostGateInterceptor.InitialHost::class.java,
                HostGateInterceptor.InitialHost("starzmanga.com")
            )
            .build()
        val chain: Interceptor.Chain = mockk()
        every { chain.request() } returns followUp
        every { chain.proceed(any()) } answers {
            Response.Builder()
                .request(firstArg())
                .protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .build()
        }
        HostGateInterceptor(allowed).intercept(chain)
        assertNull(outgoing(chain).header("Cookie"))
    }

    // IMG-01: the Coil image-client guard mirrors the hygiene discipline
    // WITHOUT an allow-list (U-23: display traffic must never be
    // host-gated), so undeclared CDNs pass and only malformed URLs fail.

    @Test
    fun imageGuardPassesAnyHttpsHostAndSeedsTag() {
        val chain = chainFor("https://some-undeclared-cdn.example/img.png", "sess=abc")
        ImageFetchGateInterceptor().intercept(chain)
        val out = outgoing(chain)
        assertEquals("sess=abc", out.header("Cookie"))
        assertEquals(
            "some-undeclared-cdn.example",
            out.tag(HostGateInterceptor.InitialHost::class.java)?.host
        )
    }

    @Test
    fun imageGuardRejectsHttpUserinfoAndPort() {
        try {
            ImageFetchGateInterceptor().intercept(chainFor("http://cdn.example/img.png"))
            fail("expected IOException for cleartext")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("https"))
        }
        try {
            ImageFetchGateInterceptor().intercept(chainFor("https://user@cdn.example/img.png"))
            fail("expected IOException for userinfo")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("userinfo"))
        }
        try {
            ImageFetchGateInterceptor().intercept(chainFor("https://cdn.example:8443/img.png"))
            fail("expected IOException for non-default port")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("port"))
        }
    }

    @Test
    fun imageGuardStripsCookiesCrossHost() {
        val followUp = Request.Builder().url("https://other.example/img.png").get()
            .header("Cookie", "sess=abc")
            .tag(
                HostGateInterceptor.InitialHost::class.java,
                HostGateInterceptor.InitialHost("first.example")
            )
            .build()
        val chain: Interceptor.Chain = mockk()
        every { chain.request() } returns followUp
        every { chain.proceed(any()) } answers {
            Response.Builder()
                .request(firstArg())
                .protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .build()
        }
        ImageFetchGateInterceptor().intercept(chain)
        assertNull(outgoing(chain).header("Cookie"))
    }
}
