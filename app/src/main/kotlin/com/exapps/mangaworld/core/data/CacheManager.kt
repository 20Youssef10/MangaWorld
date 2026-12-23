package com.exapps.mangaworld.core.data

import android.content.Context
import coil3.imageLoader
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    // NET-08: the shared client owns the on-disk HTTP cache (Modules.kt
    // `http_cache`, 50 MB). Injected so clearHttpCache() can evict through
    // the live Cache object instead of deleting files under it.
    private val okHttpClient: okhttp3.OkHttpClient
) {
    private val coilDir: File = File(context.cacheDir, "coil_image_cache")

    suspend fun getImageCacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        dirSize(coilDir)
    }

    suspend fun clearImageCache() = withContext(Dispatchers.IO) {
        // IMG-02: evict through the live Coil caches (mirrors clearHttpCache
        // below). The old unconditional deleteRecursively() removed the
        // disk-cache directory from under Coil's open journal, corrupting
        // it; the raw delete is now only the null-diskCache fallback, when
        // no live journal exists to fight.
        val loader = context.imageLoader
        suspendRunCatching { loader.diskCache?.clear() }
        suspendRunCatching { loader.memoryCache?.clear() }
        if (loader.diskCache == null && coilDir.exists()) coilDir.deleteRecursively()
    }

    /**
     * NET-08: evict the shared OkHttp HTTP cache. Cached responses are
     * keyed by URL and can outlive the account that fetched them, so the
     * account-switch wipe calls this in its post-commit envelope.
     * `evictAll()` goes through the live `Cache` object (never a raw
     * recursive delete under an open journal); a client built without a
     * cache is a no-op.
     */
    suspend fun clearHttpCache() = withContext(Dispatchers.IO) {
        suspendRunCatching { okHttpClient.cache?.evictAll() }
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }
}
