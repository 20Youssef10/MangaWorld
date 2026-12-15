package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.di.FirstPartyClient
import com.exapps.mangaworld.core.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fire-and-forget achievement event reporting. The reader calls these from
 * page/chapter bookkeeping; nothing here may block UI or navigation — every
 * method returns immediately, work happens on [scope], failures are dropped
 * (the offline-event-loss residual: an event that never reaches the
 * dashboard is simply not counted, exactly like a lost analytics ping).
 *
 * Page reads are batched in memory: the server accepts a bounded count
 * (1..100) per PAGE_READ event, so the reporter flushes every
 * [PAGE_FLUSH_THRESHOLD] pages, on chapter completion, and on session end.
 * Each POST carries a random eventId the server dedupes on, so a retry
 * after a timeout cannot double-count.
 *
 * Anonymous/guest sessions report nothing (vote/replies/sync parity: the
 * dashboard rejects anonymous callers, and an anon uid churns per install).
 */
@Singleton
class AchievementEventReporter @Inject constructor(
    private val sessionManager: FirebaseSessionManager,
    // MW-NET-01: dashboard origin — the ungated first-party client.
    @FirstPartyClient private val okHttpClient: OkHttpClient,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    /** Test seam: replaces the HTTP poster (event wire name, count, eventId). */
    internal var poster: suspend (event: String, count: Int, eventId: String) -> Boolean =
        { event, count, eventId -> postEvent(event, count, eventId) }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val batcher = AchievementPageBatcher()
    private val flushMutex = Mutex()

    fun recordPageRead(pages: Int = 1) {
        if (!isNamedUser()) {
            batcher.clear()
            return
        }
        if (batcher.add(pages) <= 0) return
        scope.launch { flushPages() }
    }

    fun recordChapterRead() {
        if (!isNamedUser()) {
            batcher.clear()
            return
        }
        scope.launch {
            flushPages()
            runCatching { poster(EVENT_CHAPTER_READ, 1, newEventId()) }
        }
    }

    /** Session teardown / reader close: ship whatever pages accumulated. */
    fun flushAsync() {
        if (!isNamedUser()) {
            batcher.clear()
            return
        }
        scope.launch { flushPages() }
    }

    private suspend fun flushPages() {
        flushMutex.withLock {
            val count = batcher.takePending()
            if (count <= 0) return
            val sent = runCatching { poster(EVENT_PAGE_READ, count, newEventId()) }.getOrDefault(false)
            if (!sent) {
                // Fail-open but not lossy-by-accident: put the batch back so a
                // later flush (chapter end / next session) retries it. The
                // server dedupes on eventId, but a failed POST never reached
                // it, so re-queueing cannot double-count. Cap the re-queue:
                // a permanently unreachable dashboard must not grow this
                // without bound across a long session.
                val requeued = batcher.requeue(count)
                if (requeued > MAX_REQUEUED_PAGES) batcher.clear()
            }
        }
    }

    private fun isNamedUser(): Boolean {
        val user = sessionManager.currentUser() ?: return false
        return !user.isAnonymous
    }

    private fun newEventId(): String = UUID.randomUUID().toString()

    private suspend fun postEvent(event: String, count: Int, eventId: String): Boolean {
        val token = sessionManager.currentIdToken() ?: return false
        val payload = JSONObject().apply {
            put("event", event)
            if (event == EVENT_PAGE_READ) put("count", count)
            put("eventId", eventId)
        }
        val request = Request.Builder()
            .url("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/achievements/events")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $token")
            .build()
        return try {
            okHttpClient.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            runCatching { android.util.Log.w(TAG, "achievement event failed: ${e.message}") }
            false
        }
    }

    companion object {
        private const val TAG = "AchievementEvents"
        internal const val EVENT_PAGE_READ = "PAGE_READ"
        internal const val EVENT_CHAPTER_READ = "CHAPTER_READ"
        internal const val PAGE_FLUSH_THRESHOLD = 10
        private const val MAX_REQUEUED_PAGES = 500
    }
}

/**
 * Pure in-memory page accumulator. [add] returns the pending total once the
 * flush threshold is reached (the caller then flushes), otherwise 0.
 * Synchronized: reader callbacks and flushes race on different threads.
 */
internal class AchievementPageBatcher {
    private var pending = 0

    @Synchronized fun add(pages: Int): Int {
        if (pages <= 0) return 0
        pending += pages
        return if (pending >= AchievementEventReporter.PAGE_FLUSH_THRESHOLD) pending else 0
    }

    @Synchronized fun takePending(): Int {
        val taken = pending
        pending = 0
        return taken
    }

    /** Put a failed batch back; returns the new pending total. */
    @Synchronized fun requeue(count: Int): Int {
        pending += count.coerceAtLeast(0)
        return pending
    }

    @Synchronized fun clear() {
        pending = 0
    }

    @Synchronized fun pendingCount(): Int = pending
}
