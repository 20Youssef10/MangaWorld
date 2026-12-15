package com.exapps.mangaworld.core.firebase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MW-NET-02: the scraper retry interceptor must only retry idempotent
 * methods. The decision is pinned through the pure seam because
 * `intercept()` itself touches FirebasePerformance (Android-backed on
 * the JVM).
 */
class FirebaseNetworkInterceptorTest {

    @Test
    fun getAndHeadAreIdempotent() {
        assertTrue(isIdempotentMethod("GET"))
        assertTrue(isIdempotentMethod("HEAD"))
        assertTrue(isIdempotentMethod("get"))
        assertTrue(isIdempotentMethod("head"))
    }

    @Test
    fun postPutPatchAndDeleteAreNotRetried() {
        assertFalse(isIdempotentMethod("POST"))
        assertFalse(isIdempotentMethod("PUT"))
        assertFalse(isIdempotentMethod("PATCH"))
        assertFalse(isIdempotentMethod("DELETE"))
        assertFalse(isIdempotentMethod(""))
    }
}
