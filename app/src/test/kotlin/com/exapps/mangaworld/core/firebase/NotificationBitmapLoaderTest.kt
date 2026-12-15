package com.exapps.mangaworld.core.firebase

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MW-NET-13: push images ride the ungated first-party client, so the
 * loader re-checks the URL itself (https only, no userinfo, no
 * non-443 port). Valid-URL decode stays device territory
 * (BitmapFactory is Android-stubbed on the JVM); the pure predicate
 * and the reject-before-network behaviour are pinned here.
 */
class NotificationBitmapLoaderTest {

    private fun recordingClient(seen: MutableList<Request>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                seen += chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(0).toResponseBody("image/png".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun httpsCloudinaryUrlIsAllowed() {
        assertTrue(isAllowedNotificationImageUrl("https://res.cloudinary.com/demo/image/upload/v1/x.jpg"))
        assertTrue(isAllowedNotificationImageUrl("https://res.cloudinary.com:443/demo/x.jpg"))
    }

    @Test
    fun unsafeUrlsAreRejected() {
        assertFalse(isAllowedNotificationImageUrl("http://res.cloudinary.com/demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("https://user@res.cloudinary.com/demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("https://user:pass@res.cloudinary.com/demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("https://res.cloudinary.com:8443/demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("data:image/png;base64,AAA"))
        assertFalse(isAllowedNotificationImageUrl("https:///demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("res.cloudinary.com/demo/x.jpg"))
        assertFalse(isAllowedNotificationImageUrl("not a url"))
        assertFalse(isAllowedNotificationImageUrl(""))
        assertFalse(isAllowedNotificationImageUrl(null))
    }

    @Test
    fun loadRejectsUnsafeUrlsBeforeAnyNetworkCall() = runBlocking {
        val seen = mutableListOf<Request>()
        val loader = NotificationBitmapLoader(recordingClient(seen))

        assertNull(loader.load("http://res.cloudinary.com/demo/x.jpg"))
        assertNull(loader.load("https://user@res.cloudinary.com/demo/x.jpg"))
        assertNull(loader.load("https://res.cloudinary.com:8443/demo/x.jpg"))
        assertNull(loader.load("data:image/png;base64,AAA"))
        assertNull(loader.load(null))

        assertEquals("rejected URLs must never reach the network", 0, seen.size)
    }
}
