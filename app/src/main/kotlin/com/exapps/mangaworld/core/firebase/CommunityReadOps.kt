package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.domain.model.CommunityChatMessage
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityNotification
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.model.ModerationReport
import com.exapps.mangaworld.domain.model.CustomUserList
import com.exapps.mangaworld.domain.model.CustomUserListItem
import com.exapps.mangaworld.domain.model.MangaReview
import com.exapps.mangaworld.domain.model.ReaderReaction
import com.exapps.mangaworld.domain.model.UserFollow
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

/**
 * U-35 read-axis delegate. Bodies moved verbatim from the former inner
 * class in [FirebaseCommunityRepository]; shared state/helpers come from
 * [CommunityOpsBase]. No behaviour change.
 */
internal class CommunityReadOps(
    firestore: com.google.firebase.firestore.FirebaseFirestore,
    realtimeDb: com.google.firebase.database.FirebaseDatabase,
    sessionManager: FirebaseSessionManager,
    readChapterDao: com.exapps.mangaworld.core.data.local.dao.ReadChapterDao,
    private val telemetry: FirebaseTelemetry,
    private val analyticsManager: FirebaseAnalyticsManager,
    private val settingsRepository: com.exapps.mangaworld.domain.repository.SettingsRepository,
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry,
    private val indexStore: com.exapps.mangaworld.core.source.plugins.PluginIndexStore
) : CommunityOpsBase(firestore, realtimeDb, sessionManager, readChapterDao) {
    /** Slice 4 known-online snapshot for stored-row validity filters. */
    private suspend fun knownIdsSnapshot(): Set<String> =
        com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.knownOnlineIds(registry, indexStore)

    private suspend fun fetchPublicLists(userId: String): List<CustomUserList> =
        firestore.collection("users").document(userId).collection("lists")
            .whereEqualTo("isPublic", true)
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .get().await().documents.mapNotNull { it.toCustomUserList() }

    private suspend fun fetchPublicActivity(userId: String): List<CommunityComment> =
        firestore.collectionGroup("comments")
            .whereEqualTo("authorUid", userId)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(30)
            .get().await().documents.mapNotNull { it.toComment() }

    private suspend fun fetchPublicLibrary(userId: String): List<com.exapps.mangaworld.domain.model.FavoriteManga> {
        val knownIds = knownIdsSnapshot()
        val statuses = listOf("reading", "completed", "plan_to_read", "on_hold", "dropped")
        return firestore.collection("users").document(userId).collection("favorites")
            .whereIn("readingStatus", statuses)
            .orderBy("addedAt", Query.Direction.DESCENDING)
            .limit(200).get().await()
            .documents.mapNotNull { doc ->
                FirebaseSyncMerge.favorite(doc)
                    ?.takeIf { com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isKnownOnline(it.sourceId, knownIds) }
                    ?.toLibraryDomain()
            }
    }

    private suspend fun fetchPublicListItems(userId: String, listId: String): List<CustomUserListItem> =
        firestore.collection("users").document(userId)
            .collection("lists").document(listId)
            .collection("items")
            .orderBy("addedAt", Query.Direction.DESCENDING)
            .limit(200)
            .get().await().documents.mapNotNull { it.toCustomUserListItem() }

    /**
     * Listener watchdog: races the live snapshot stream against a one-shot
     * `get()` so a stalled listener can never pin screens on blank initial
     * state (reads land via unary RPC even when the Watch stream stalls —
     * exactly the "saved in Firestore but invisible in the app" report).
     * Rescue-fetch failures are reported unless plainly offline.
     */
    private fun <T> Flow<T>.rescue(
        surface: String,
        detail: String,
        fallback: suspend () -> T
    ): Flow<T> = withStarvationFallback(LISTENER_STARVATION_TIMEOUT_MS, fallback) { e ->
        val code = (e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code
        // UNAVAILABLE = offline (routine). PERMISSION_DENIED = privacy gate
        // (private profile / hidden section / signed-out viewer) — expected.
        if (code != com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE
            && code != com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
        ) {
            runCatching { telemetry.logListenerStarvation(surface, "$detail:rescue", e) }
        }
    }

    /**
     * Reports a failed snapshot listener to Crashlytics — offline stalls and
     * privacy denials are routine and skipped. Anything else
     * (failed-precondition, unavailable-index…) is a config bug worth a
     * non-fatal with the surface that hit it.
     */
    private fun reportListenError(surface: String, error: com.google.firebase.firestore.FirebaseFirestoreException) {
        if (error.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE) return
        // Privacy denials stay non-fatals-free, but are now COUNTED per surface
        // (logListenerDenial) so "denied" stops being indistinguishable from
        // "empty" and "failed" in diagnostics.
        if (error.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED) {
            runCatching { telemetry.logListenerDenial(surface, error.code.name) }
            // RA-4: Crashlytics custom keys are last-write-wins, so also emit
            // a countable analytics event (surface + code params, no PII).
            runCatching {
                analyticsManager.logEvent(
                    "listener_denial",
                    mapOf("surface" to surface, "code" to error.code.name)
                )
            }
            return
        }
        runCatching { telemetry.logListenerStarvation(surface, "listen", error) }
    }

    /**
     * Query-planning failures (FAILED_PRECONDITION — e.g. an index that hasn't
     * finished deploying) get both an immediate report AND an immediate
     * one-shot retry, instead of waiting out the 8s starvation watchdog
     * behind an empty screen. Callers emit empty first for UI liveness; a
     * recovered fetch still lands via trySend. A retry that fails the SAME way
     * stays silent (the listener already reported this incident).
     */
    private fun <T> kotlinx.coroutines.channels.ProducerScope<T>.retryQueryNow(
        surface: String,
        fetch: suspend () -> T
    ) = launch {
        // U-13: cancellation-aware — a cancelled retry fetch must not be
        // reported as a query failure (the watchdog would then log a false
        // starvation report for a screen the user already left).
        suspendRunCatching { fetch() }
            .onSuccess { trySend(it) }
            .onFailure { e ->
                val code = (e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code
                if (code != null
                    && code != com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION
                    && code != com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
                    && code != com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE
                ) {
                    runCatching { telemetry.logListenerStarvation(surface, "immediate-retry", e) }
                }
            }
    }

    private fun observeComments(collection: com.google.firebase.firestore.CollectionReference): Flow<List<CommunityComment>> = callbackFlow {
        val reg = collection.orderBy("createdAt", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}")
                    // Never starve collectors: an errored listener that stays
                    // silent freezes every combine() downstream (blank screen,
                    // dead tabs). Emit empty and keep listening for recovery.
                    reportListenError("community-comments", error)
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val docs = snapshot?.documents.orEmpty()
                val mapped = docs.mapNotNull { it.toComment() }
                if (docs.size > mapped.size) {
                    runCatching { telemetry.logMapperDrops("community-comments", docs.size, mapped.size) }
                }
                trySend(mapped)
            }
        awaitClose { reg.remove() }
    }

    fun observeMangaComments(mangaId: String): Flow<List<CommunityComment>> =
        observeComments(commentsCollection(mangaId, null))
            .rescue("community-comments", "manga") {
                commentsCollection(mangaId, null)
                    .orderBy("createdAt", Query.Direction.ASCENDING)
                    .get().await().documents.mapNotNull { it.toComment() }
            }

    fun observeChapterComments(mangaId: String, chapterUrl: String): Flow<List<CommunityComment>> =
        observeComments(commentsCollection(mangaId, chapterUrl))
            .rescue("community-comments", "chapter") {
                commentsCollection(mangaId, chapterUrl)
                    .orderBy("createdAt", Query.Direction.ASCENDING)
                    .get().await().documents.mapNotNull { it.toComment() }
            }

    fun observeReviews(mangaId: String): Flow<List<MangaReview>> = callbackFlow {
        val reg = firestore.collection("community_manga").document(mangaId)
            .collection("reviews")
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .limit(200)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}")
                    // Same no-starvation guarantee as observeComments.
                    reportListenError("community-reviews", error)
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val reviewDocs = snapshot?.documents.orEmpty()
                val mappedReviews = reviewDocs.mapNotNull { it.toReview() }
                if (reviewDocs.size > mappedReviews.size) {
                    runCatching { telemetry.logMapperDrops("community-reviews", reviewDocs.size, mappedReviews.size) }
                }
                trySend(mappedReviews)
            }
        awaitClose { reg.remove() }
    }.rescue("community-reviews", "manga") {
        firestore.collection("community_manga").document(mangaId)
            .collection("reviews")
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .limit(200)
            .get().await().documents.mapNotNull { it.toReview() }
    }

    fun observeReaderPresenceCount(mangaId: String, chapterUrl: String): Flow<Int> = callbackFlow {
        val members = firestore.collection("community_presence").document(threadId(mangaId, chapterUrl))
            .collection("members")
        // Bounded listener: presence is a live-reader *hint*, so counts saturate
        // at 100 rather than downloading an unbounded subcollection per keystroke.
        val reg = members.limit(100).addSnapshotListener { snapshot, error ->
            if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
            trySend(snapshot?.size() ?: 0)
        }
        awaitClose { reg.remove() }
    }

    fun observePageReactions(mangaId: String, chapterUrl: String, pageIndex: Int): Flow<List<ReaderReaction>> = callbackFlow {
        val reg = firestore.collection("community_presence").document(threadId(mangaId, chapterUrl))
            .collection("reactions")
            .whereEqualTo("pageIndex", pageIndex)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(20)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toReaction() })
            }
        awaitClose { reg.remove() }
    }

    fun observeNotifications(limit: Int): Flow<List<CommunityNotification>> = callbackFlow {
        val uid = sessionManager.currentUserId() ?: run {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        // Slice 4: snapshot at subscribe time for the toNotification
        // validity gate (a later install refreshes on re-subscription).
        val knownIds = knownIdsSnapshot()
        val reg = firestore.collection("users").document(uid)
            .collection("notifications")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(limit.toLong())
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toNotification(knownIds) })
            }
        awaitClose { reg.remove() }
    }

    fun observeChatMessages(roomId: String): Flow<List<CommunityChatMessage>> = callbackFlow {
        val ref = realtimeDb.getReference("chatRooms").child(roomId).child("messages")
        // Download only the most recent window — a full-history value listener made
        // every chat open cost O(all messages) bandwidth (H-review).
        val query = ref.orderByKey().limitToLast(100)
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val messages = snapshot.children.mapNotNull { child ->
                    (child.value as? Map<String, Any?>)?.toChatMessage(child.key.orEmpty())
                }.sortedBy { it.createdAt }
                trySend(messages)
            }

            override fun onCancelled(error: DatabaseError) {
                android.util.Log.w("CommunityRepo", "Chat listener cancelled: ${error.code} ${error.message}")
                trySend(emptyList())
            }
        }
        query.addValueEventListener(listener)
        awaitClose { ref.removeEventListener(listener) }
    }.rescue("community-chat", "messages") {
        realtimeDb.getReference("chatRooms").child(roomId).child("messages")
            .orderByKey().limitToLast(100)
            .get().await().children.mapNotNull { child ->
                (child.value as? Map<String, Any?>)?.toChatMessage(child.key.orEmpty())
            }.sortedBy { it.createdAt }
    }

    fun observeUserLists(): Flow<List<CustomUserList>> = callbackFlow {
        val uid = sessionManager.currentUserId() ?: run {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val reg = firestore.collection("users").document(uid).collection("lists")
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toCustomUserList() })
            }
        awaitClose { reg.remove() }
    }

    fun observePublicProfile(userId: String): Flow<CommunityProfile?> = callbackFlow {
        val reg = firestore.collection("publicProfiles").document(userId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); reportListenError("public-profile", error); trySend(null); return@addSnapshotListener }
                trySend(snapshot?.toProfile())
            }
        awaitClose { reg.remove() }
    }.rescue("public-profile", "doc") {
        firestore.collection("publicProfiles").document(userId).get().await().toProfile()
    }

    fun observePublicLists(userId: String): Flow<List<CustomUserList>> = callbackFlow {
        val reg = firestore.collection("users").document(userId).collection("lists")
            .whereEqualTo("isPublic", true)
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}")
                    reportListenError("public-profile", error)
                    trySend(emptyList())
                    if (error.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION) {
                        retryQueryNow("public-profile") { fetchPublicLists(userId) }
                    }
                    return@addSnapshotListener
                }
                val listDocs = snapshot?.documents.orEmpty()
                val mappedLists = listDocs.mapNotNull { it.toCustomUserList() }
                if (listDocs.size > mappedLists.size) {
                    runCatching { telemetry.logMapperDrops("public-lists", listDocs.size, mappedLists.size) }
                }
                trySend(mappedLists)
            }
        awaitClose { reg.remove() }
    }.rescue("public-profile", "lists") {
        fetchPublicLists(userId)
    }

    fun observePublicActivity(userId: String): Flow<List<CommunityComment>> = callbackFlow {
        val reg = firestore.collectionGroup("comments")
            .whereEqualTo("authorUid", userId)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(30)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}")
                    reportListenError("public-profile", error)
                    trySend(emptyList())
                    if (error.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION) {
                        retryQueryNow("public-profile") { fetchPublicActivity(userId) }
                    }
                    return@addSnapshotListener
                }
                val actDocs = snapshot?.documents.orEmpty()
                val mappedActivity = actDocs.mapNotNull { it.toComment() }
                if (actDocs.size > mappedActivity.size) {
                    runCatching { telemetry.logMapperDrops("public-activity", actDocs.size, mappedActivity.size) }
                }
                trySend(mappedActivity)
            }
        awaitClose { reg.remove() }
    }.rescue("public-profile", "activity") {
        fetchPublicActivity(userId)
    }

    fun observePublicLibrary(userId: String): Flow<com.exapps.mangaworld.domain.repository.PublicLibraryState> = callbackFlow {
        // whereIn proves the rules constraint
        // (resource.data.readingStatus in [...]) at query-planning time.
        val statuses = listOf("reading", "completed", "plan_to_read", "on_hold", "dropped")
        val reg = firestore.collection("users").document(userId).collection("favorites")
            .whereIn("readingStatus", statuses)
            .orderBy("addedAt", Query.Direction.DESCENDING)
            .limit(200)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Public library listener failed: code=${error.code} message=${error.message}")
                    when (error.code) {
                        // Privacy gate → hidden, not failed; counted, not a non-fatal.
                        com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED -> {
                            reportListenError("public-library", error)
                            trySend(com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready(emptyList()))
                        }
                        // Query-planning failure (e.g. undeployed index): signal
                        // now AND race the one-shot get() immediately instead of
                        // waiting out the 8s watchdog behind an empty screen.
                        // A transient that recovers still lands via trySend.
                        com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION -> {
                            reportListenError("public-library", error)
                            trySend(com.exapps.mangaworld.domain.repository.PublicLibraryState.Failed)
                            launch {
                                suspendRunCatching { fetchPublicLibrary(userId) }
                                    .onSuccess { trySend(com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready(it)) }
                                // Failure here is already reported; Failed stands.
                            }
                        }
                        else -> {
                            reportListenError("public-library", error)
                            trySend(com.exapps.mangaworld.domain.repository.PublicLibraryState.Failed)
                        }
                    }
                    return@addSnapshotListener
                }
                val docs = snapshot?.documents.orEmpty()
                // Slice 4: known-online snapshot at emission time (the
                // listener callback itself is not a suspend context).
                launch {
                    val knownIds = knownIdsSnapshot()
                    trySend(
                        com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready(
                            // Dead sources (removed plugins) stay hidden, never AZORA-fallback.
                            docs.mapNotNull { doc ->
                                FirebaseSyncMerge.favorite(doc)
                                    ?.takeIf {
                                        com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isKnownOnline(it.sourceId, knownIds)
                                    }
                                    ?.toLibraryDomain()
                            }
                        )
                    )
                }
            }
        awaitClose { reg.remove() }
    }.rescue("public-library", "favorites") {
        // Never rethrow: the listener already reported; map every outcome so
        // the watchdog's onFallbackError stays silent for this surface.
        suspendRunCatching { fetchPublicLibrary(userId) }.fold(
            onSuccess = { com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready(it) },
            onFailure = { e ->
                if ((e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code ==
                    com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
                ) {
                    com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready(emptyList())
                } else {
                    com.exapps.mangaworld.domain.repository.PublicLibraryState.Failed
                }
            }
        )
    }

    fun observeModerationReports(): Flow<List<ModerationReport>> = callbackFlow {
        val reg = firestore.collection("moderationReports")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toModerationReport() })
            }
        awaitClose { reg.remove() }
    }

    fun observeListItems(listId: String): Flow<List<CustomUserListItem>> = callbackFlow {
        val uid = sessionManager.currentUserId() ?: run {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val reg = firestore.collection("users").document(uid)
            .collection("lists").document(listId)
            .collection("items")
            .orderBy("addedAt", Query.Direction.DESCENDING)
            .limit(200)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toCustomUserListItem() })
            }
        awaitClose { reg.remove() }
    }

    fun observePublicListItems(userId: String, listId: String): Flow<List<CustomUserListItem>> = callbackFlow {
        val reg = firestore.collection("users").document(userId)
            .collection("lists").document(listId)
            .collection("items")
            .orderBy("addedAt", Query.Direction.DESCENDING)
            .limit(200)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}")
                    reportListenError("public-profile", error)
                    trySend(emptyList())
                    if (error.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION) {
                        retryQueryNow("public-profile") { fetchPublicListItems(userId, listId) }
                    }
                    return@addSnapshotListener
                }
                trySend(snapshot?.documents.orEmpty().mapNotNull { it.toCustomUserListItem() })
            }
        awaitClose { reg.remove() }
    }

    suspend fun getUidForUsername(username: String): String? = suspendRunCatching {
        val normalized = username.trim().trimStart('@').lowercase()
        if (normalized.isBlank()) return null
        firestore.collection("usernames").document(normalized).get().await().getString("uid")
    }.getOrNull()

    suspend fun fetchCommentVote(targetId: String): com.exapps.mangaworld.domain.model.VoteOutcome? = suspendRunCatching {
        if (targetId.isBlank()) return null
        val snap = firestore.collectionGroup("comments")
            .whereEqualTo("id", targetId)
            .limit(1).get().await()
        val doc = snap.documents.firstOrNull() ?: return null
        com.exapps.mangaworld.domain.model.VoteOutcome(
            likes = (doc.getLong("likes") ?: 0L).toInt(),
            dislikes = (doc.getLong("dislikes") ?: 0L).toInt()
        )
    }.getOrNull()

    suspend fun fetchReviewVote(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome? = suspendRunCatching {
        if (mangaId.isBlank() || reviewId.isBlank()) return null
        val doc = firestore.collection("community_manga").document(mangaId)
            .collection("reviews").document(reviewId).get().await()
        if (!doc.exists()) return null
        com.exapps.mangaworld.domain.model.VoteOutcome(
            likes = (doc.getLong("likes") ?: 0L).toInt(),
            dislikes = (doc.getLong("dislikes") ?: 0L).toInt()
        )
    }.getOrNull()

    fun isFollowing(targetUid: String): Flow<Boolean> = callbackFlow {
        val uid = sessionManager.currentUserId()
        if (uid == null) { trySend(false); close(); return@callbackFlow }
        val reg = firestore.collection("relationships").document(uid).collection("following").document(targetUid)
            .addSnapshotListener { snapshot, _ -> trySend(snapshot?.exists() == true) }
        awaitClose { reg.remove() }
    }

    fun observeFollowing(userId: String): Flow<List<UserFollow>> = callbackFlow {
        val reg = firestore.collection("relationships").document(userId).collection("following")
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); reportListenError("relationships", error); trySend(emptyList()); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { doc ->
                    UserFollow(uid = doc.getString("uid") ?: doc.id, username = doc.getString("username") ?: "", followedAt = doc.getLong("followedAt") ?: 0L)
                })
            }
        awaitClose { reg.remove() }
    }

    fun observeFollowers(userId: String): Flow<List<UserFollow>> = callbackFlow {
        val reg = firestore.collection("relationships").document(userId).collection("followers")
            .addSnapshotListener { snapshot, error ->
                if (error != null) { android.util.Log.w("CommunityRepo", "Snapshot listener failed: code=${error.code} message=${error.message}"); reportListenError("relationships", error); trySend(emptyList()); return@addSnapshotListener }
                trySend(snapshot?.documents.orEmpty().mapNotNull { doc ->
                    UserFollow(uid = doc.getString("uid") ?: doc.id, username = doc.getString("username") ?: "", followedAt = doc.getLong("followedAt") ?: 0L)
                })
            }
        awaitClose { reg.remove() }
    }

    suspend fun getFollowingCount(userId: String): Int = suspendRunCatching {
        firestore.collection("relationships").document(userId).collection("following")
            .count().get(AggregateSource.SERVER).await().count
    }.getOrDefault(0L).toInt()

    suspend fun getFollowersCount(userId: String): Int = suspendRunCatching {
        firestore.collection("relationships").document(userId).collection("followers")
            .count().get(AggregateSource.SERVER).await().count
    }.getOrDefault(0L).toInt()

    fun getBlockedUsers(): Flow<Set<String>> = settingsRepository.getMutedUserIds()

    suspend fun getPublicUsernames(uids: Set<String>): Map<String, String> {
        if (uids.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        // Small set (blocked users are few); per-doc reads with per-doc
        // guards so one private/denied profile can't fail the whole lookup.
        for (uid in uids.take(FirebaseCommunityRepository.MAX_USERNAME_LOOKUP)) {
            val name = suspendRunCatching {
                val doc = firestore.collection("publicProfiles").document(uid).get().await()
                doc.getString("displayName")?.takeIf { it.isNotBlank() }
                    ?: doc.getString("username")?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (!name.isNullOrBlank()) result[uid] = name
        }
        return result
    }
}
