package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor
import com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox
import com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler
import android.content.Context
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
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * U-18: every NonCancellable write is bounded by a 30s deadline so a hung
 * Firestore write cannot outlive onCleared() unbounded.
 */
internal suspend fun <T> nonCancellableTimed(block: suspend () -> T): T =
    withContext(NonCancellable) { withTimeout(30_000L) { block() } }

@Singleton
class FirebaseCommunityRepository @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val sessionManager: FirebaseSessionManager,
    private val readChapterDao: ReadChapterDao,
    private val settingsRepository: com.exapps.mangaworld.domain.repository.SettingsRepository,
    private val telemetry: FirebaseTelemetry,
    private val analyticsManager: FirebaseAnalyticsManager,
    // U-18e: the durable write path. A comment/review write is persisted in
    // the outbox BEFORE the first attempt, so a process death mid-write cannot
    // swallow it; the worker re-drives whatever survived.
    private val communityWriteOutbox: com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox,
    private val communityWriteExecutor: com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor,
    private val communityWriteScheduler: com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler,
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry,
    private val indexStore: com.exapps.mangaworld.core.source.plugins.PluginIndexStore,
    // ARCH-01: single dashboard transport for the write axis.
    private val dashboardApiClient: DashboardApiClient
) : CommunityRepository {

    private val firestore = FirebaseFirestore.getInstance()
    private val realtimeDb = FirebaseDatabase.getInstance()

    // U-35: axis delegates (CommunityReadOps / CommunityWriteOps, sharing
    // CommunityOpsBase). This facade only routes.
    private val readOps = CommunityReadOps(
        firestore = firestore,
        realtimeDb = realtimeDb,
        sessionManager = sessionManager,
        readChapterDao = readChapterDao,
        telemetry = telemetry,
        analyticsManager = analyticsManager,
        settingsRepository = settingsRepository,
        registry = registry,
        indexStore = indexStore
    )

    private val writeOps = CommunityWriteOps(
        firestore = firestore,
        realtimeDb = realtimeDb,
        sessionManager = sessionManager,
        readChapterDao = readChapterDao,
        context = context,
        settingsRepository = settingsRepository,
        communityWriteOutbox = communityWriteOutbox,
        communityWriteExecutor = communityWriteExecutor,
        communityWriteScheduler = communityWriteScheduler,
        dashboardApiClient = dashboardApiClient
    )

    override fun observeMangaComments(mangaId: String): Flow<List<CommunityComment>> = readOps.observeMangaComments(mangaId)

    override fun observeChapterComments(mangaId: String, chapterUrl: String): Flow<List<CommunityComment>> = readOps.observeChapterComments(mangaId, chapterUrl)

    override fun observeReviews(mangaId: String): Flow<List<MangaReview>> = readOps.observeReviews(mangaId)

    override fun observeReaderPresenceCount(mangaId: String, chapterUrl: String): Flow<Int> = readOps.observeReaderPresenceCount(mangaId, chapterUrl)

    override fun observePageReactions(mangaId: String, chapterUrl: String, pageIndex: Int): Flow<List<ReaderReaction>> = readOps.observePageReactions(mangaId, chapterUrl, pageIndex)

    override fun observeNotifications(limit: Int): Flow<List<CommunityNotification>> = readOps.observeNotifications(limit)

    override fun observeChatMessages(roomId: String): Flow<List<CommunityChatMessage>> = readOps.observeChatMessages(roomId)

    override fun observeUserLists(): Flow<List<CustomUserList>> = readOps.observeUserLists()

    override fun observePublicProfile(userId: String): Flow<CommunityProfile?> = readOps.observePublicProfile(userId)

    override fun observePublicLists(userId: String): Flow<List<CustomUserList>> = readOps.observePublicLists(userId)

    override fun observePublicActivity(userId: String): Flow<List<CommunityComment>> = readOps.observePublicActivity(userId)

    override fun observePublicLibrary(userId: String): Flow<com.exapps.mangaworld.domain.repository.PublicLibraryState> = readOps.observePublicLibrary(userId)

    override fun observeModerationReports(): Flow<List<ModerationReport>> = readOps.observeModerationReports()

    override fun observeListItems(listId: String): Flow<List<CustomUserListItem>> = readOps.observeListItems(listId)

    override fun observePublicListItems(userId: String, listId: String): Flow<List<CustomUserListItem>> = readOps.observePublicListItems(userId, listId)

    override suspend fun getCurrentProfile(): CommunityProfile? = readOps.getCurrentProfile()

    override suspend fun getUidForUsername(username: String): String? = readOps.getUidForUsername(username)

    override suspend fun upsertProfile(username: String, bio: String, isPublic: Boolean, avatarUrl: String?, bannerUrl: String?, displayName: String, location: String, birthday: Long?) = writeOps.upsertProfile(username, bio, isPublic, avatarUrl, bannerUrl, displayName, location, birthday)

    override suspend fun updateProfilePrivacyFlag(flag: com.exapps.mangaworld.domain.repository.ProfilePrivacyFlag, value: Boolean) = writeOps.updateProfilePrivacyFlag(flag, value)

    override suspend fun createOrUpdateList(listId: String?, name: String, description: String, coverUrl: String, rating: Float, genres: List<String>, isPublic: Boolean): String = writeOps.createOrUpdateList(listId, name, description, coverUrl, rating, genres, isPublic)

    override suspend fun deleteList(listId: String) = writeOps.deleteList(listId)

    override suspend fun addMangaToList(listId: String, item: CustomUserListItem) = writeOps.addMangaToList(listId, item)

    override suspend fun removeMangaFromList(listId: String, mangaId: String) = writeOps.removeMangaFromList(listId, mangaId)

    override suspend fun postMangaComment(mangaId: String, slug: String, sourceId: String, text: String, spoiler: Boolean, replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?) = writeOps.postMangaComment(mangaId, slug, sourceId, text, spoiler, replyTarget)

    override suspend fun postChapterComment(mangaId: String, slug: String, sourceId: String, chapterUrl: String, text: String, spoiler: Boolean, replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?) = writeOps.postChapterComment(mangaId, slug, sourceId, chapterUrl, text, spoiler, replyTarget)

    override suspend fun upsertReview(mangaId: String, slug: String, sourceId: String, rating: Int, title: String, body: String) = writeOps.upsertReview(mangaId, slug, sourceId, rating, title, body)

    override suspend fun updateComment(comment: CommunityComment, text: String, spoiler: Boolean) = writeOps.updateComment(comment, text, spoiler)

    override suspend fun deleteComment(comment: CommunityComment) = writeOps.deleteComment(comment)

    override suspend fun deleteReview(review: MangaReview) = writeOps.deleteReview(review)

    override suspend fun sendPageReaction(mangaId: String, chapterUrl: String, pageIndex: Int, emoji: String, normalizedX: Float, normalizedY: Float) = writeOps.sendPageReaction(mangaId, chapterUrl, pageIndex, emoji, normalizedX, normalizedY)

    override suspend fun sendChatMessage(roomId: String, text: String) = writeOps.sendChatMessage(roomId, text)

    override suspend fun reportComment(comment: CommunityComment, reason: String) = writeOps.reportComment(comment, reason)

    override suspend fun reportReview(review: MangaReview, reason: String) = writeOps.reportReview(review, reason)

    override suspend fun likeComment(commentId: String, mangaId: String): com.exapps.mangaworld.domain.model.VoteOutcome = writeOps.likeComment(commentId, mangaId)

    override suspend fun dislikeComment(commentId: String, mangaId: String): com.exapps.mangaworld.domain.model.VoteOutcome = writeOps.dislikeComment(commentId, mangaId)

    override suspend fun likeReview(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome = writeOps.likeReview(mangaId, reviewId)

    override suspend fun dislikeReview(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome = writeOps.dislikeReview(mangaId, reviewId)

    override suspend fun fetchCommentVote(targetId: String): com.exapps.mangaworld.domain.model.VoteOutcome? = readOps.fetchCommentVote(targetId)

    override suspend fun fetchReviewVote(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome? = readOps.fetchReviewVote(mangaId, reviewId)

    override suspend fun setReaderPresence(mangaId: String, chapterUrl: String, active: Boolean) = writeOps.setReaderPresence(mangaId, chapterUrl, active)

    override suspend fun markNotificationRead(notificationId: String) = writeOps.markNotificationRead(notificationId)

    override suspend fun markNotificationsRead(ids: List<String>) = writeOps.markNotificationsRead(ids)

    // ─── Following ──────────────────────────────────────────────────────
    override suspend fun followUser(targetUid: String) = writeOps.followUser(targetUid)

    override suspend fun unfollowUser(targetUid: String) = writeOps.unfollowUser(targetUid)

    override fun isFollowing(targetUid: String): Flow<Boolean> = readOps.isFollowing(targetUid)

    override fun observeFollowing(userId: String): Flow<List<UserFollow>> = readOps.observeFollowing(userId)

    override fun observeFollowers(userId: String): Flow<List<UserFollow>> = readOps.observeFollowers(userId)

    override suspend fun getFollowingCount(userId: String): Int = readOps.getFollowingCount(userId)

    override suspend fun getFollowersCount(userId: String): Int = readOps.getFollowersCount(userId)

    override suspend fun blockUser(uid: String) = writeOps.blockUser(uid)

    override suspend fun unblockUser(uid: String) = writeOps.unblockUser(uid)

    override fun getBlockedUsers(): Flow<Set<String>> = readOps.getBlockedUsers()

    override suspend fun getPublicUsernames(uids: Set<String>): Map<String, String> = readOps.getPublicUsernames(uids)

    internal companion object {
        const val MAX_USERNAME_LOOKUP = 100

        /** The seven badge tiers `validProfileStrings` accepts (mirrors the rules list). */
        val ENSURED_PROFILE_BADGES = setOf(
            "Beginner", "Page Turner", "Chapter Hunter", "Manga Enthusiast",
            "Shonen Specialist", "Avid Reader", "Pirate King"
        )
    }
}

/** At most this many reports per reporter per rolling hour (#2 flood quota). */
internal const val MAX_REPORTS_PER_HOUR = 10
internal const val REPORT_WINDOW_MS = 3_600_000L

/** U-19 endpoint path (dashboard-first deploy: live before app release). */
internal const val REPLIES_ENDPOINT_PATH = "/api/community/replies"

/**
 * U-19 routing: a post is a reply iff it targets a root comment or a review.
 * A non-null target carrying neither id is treated as top-level (legacy
 * shape) so a malformed target can't force the endpoint into a 400.
 */
internal fun isReplyCreate(replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?): Boolean =
    replyTarget?.let { it.parentId != null || it.reviewId != null } == true

/**
 * Pure payload builder for POST /api/community/replies (no Android, no
 * network — unit-testable). Author snapshot, mentions and the addressee are
 * derived server-side; the client sends only semantic fields. Exactly one
 * of parentId/reviewId is sent — never both, never neither for a reply.
 */
internal fun buildReplyRequestPayload(
    mangaId: String,
    chapterUrl: String?,
    slug: String,
    sourceId: String,
    text: String,
    spoiler: Boolean,
    replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget,
    // FE-21: stable client reply id (the durable outbox anchor). Optional
    // so existing callers/tests remain source-compatible; when present the
    // server dedupes retries by it (create-if-absent).
    replyId: String? = null
): Map<String, Any?> {
    val payload = mutableMapOf<String, Any?>(
        "mangaId" to mangaId,
        "slug" to slug,
        "sourceId" to sourceId,
        "text" to text,
        "spoiler" to spoiler
    )
    if (replyId != null) payload["replyId"] = replyId
    if (chapterUrl != null) payload["chapterUrl"] = chapterUrl
    val parentId = replyTarget.parentId
    val reviewId = replyTarget.reviewId
    if (parentId != null) {
        payload["parentId"] = parentId
    } else if (reviewId != null) {
        payload["reviewId"] = reviewId
    }
    return payload
}

/**
 * Totally-ordered notification routing: replies are answered by the replies
 * endpoint alone (count + REPLY/MENTION fan-out server-side), so they must
 * never also call push-reply (which would double-count the tally).
 * Only top-level comments with mentions use the push-reply path.
 */
internal fun shouldNotifyViaPushReply(
    replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?,
    mentions: List<String>
): Boolean = !isReplyCreate(replyTarget) && mentions.isNotEmpty()

/** Delete gating: a referenced root (replyCount > 0) must stay as an anchor. */
internal fun shouldSoftDeleteRoot(replyCount: Int): Boolean = replyCount > 0

/** Deterministic open-report doc ID: reporter x type x target (#2 dedupe). */
internal fun reportDedupeId(reporterUid: String, targetType: String, targetId: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val raw = "$reporterUid|$targetType|$targetId".toByteArray()
    return "r_" + digest.digest(raw).joinToString("") { "%02x".format(it) }
}
