package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor
import com.exapps.mangaworld.core.firebase.work.CommunityWriteFailureKind
import com.exapps.mangaworld.core.firebase.work.CommunityWriteKind
import com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox
import com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler
import com.exapps.mangaworld.core.firebase.work.PendingCommunityWrite
import com.exapps.mangaworld.core.firebase.work.classifyCommunityWriteFailure
import com.exapps.mangaworld.core.firebase.work.communityMentions
import com.exapps.mangaworld.core.firebase.work.describeCommunityWriteFailure
import com.exapps.mangaworld.core.firebase.work.isReplyAnchor
import android.content.Context
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.UsernameRules
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.UUID

/**
 * Write-side helpers for [CommunityWriteOps] (post/comment plumbing, vote
 * and report paths, profile gates, moderation validation). Superclass of
 * the ops class so helper bodies moved verbatim from
 * [FirebaseCommunityRepository] keep their bare call sites. No behaviour
 * change.
 */
internal abstract class CommunityWriteHelpers(
    firestore: com.google.firebase.firestore.FirebaseFirestore,
    realtimeDb: com.google.firebase.database.FirebaseDatabase,
    sessionManager: FirebaseSessionManager,
    readChapterDao: com.exapps.mangaworld.core.data.local.dao.ReadChapterDao,
    protected val context: android.content.Context,
    protected val settingsRepository: com.exapps.mangaworld.domain.repository.SettingsRepository,
    protected val communityWriteOutbox: com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox,
    protected val communityWriteExecutor: com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor,
    protected val communityWriteScheduler: com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler
) : CommunityOpsBase(firestore, realtimeDb, sessionManager, readChapterDao) {
    protected suspend fun softDeleteComment(docRef: com.google.firebase.firestore.DocumentReference) {
        docRef.update(
            mapOf(
                "text" to "",
                "mentions" to emptyList<String>(),
                "isDeleted" to true,
                "editedAt" to System.currentTimeMillis()
            )
        ).await()
    }

    protected suspend fun postComment(
        mangaId: String,
        slug: String,
        sourceId: String,
        chapterUrl: String?,
        text: String,
        spoiler: Boolean,
        replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?
    ) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        val trimmed = text.trim()
        require(trimmed.isNotBlank()) { context.getString(R.string.community_error_empty_content) }
        validateModeration(trimmed)
        // U-19: replies go through POST /api/community/replies, which writes
        // the reply doc and increments the root replyCount in ONE server
        // transaction. There is deliberately NO fallback to the direct
        // Firestore write + push-reply bump below: that side-channel bump is
        // the bug (a failed push left replyCount at 0, so a root with
        // replies could be hard-deleted). Top-level comments keep the direct
        // write until the server-only migration (see firestore.rules).
        if (isReplyCreate(replyTarget)) {
            // FE-21: durable outbox anchor BEFORE the first attempt. The
            // anchor id IS the client replyId sent to the endpoint, whose
            // create-if-absent transaction makes every retry (manual tap,
            // worker-style re-drive, double-submit) land exactly one reply.
            // A retryable failure keeps the row (recordRetry); a terminal
            // failure records + drops it; success removes it. Cancellation
            // keeps the row untouched, mirroring the top-level path below.
            val anchor = resolveReplyOutboxWrite(
                profile = profile,
                mangaId = mangaId,
                chapterUrl = chapterUrl,
                slug = slug,
                sourceId = sourceId,
                text = trimmed,
                spoiler = spoiler,
                replyTarget = replyTarget!!
            )
            // Wave-2D: arm the recovery worker for the anchor (mirrors the
            // top-level path below). The worker's REPLY delivery replays the
            // same replyId, so it cannot race the foreground attempt into a
            // duplicate — and if this process dies mid-attempt, the anchor
            // is still delivered later instead of waiting for a manual retry.
            communityWriteScheduler.schedule()
            try {
                createReplyViaEndpoint(
                    mangaId = mangaId,
                    chapterUrl = chapterUrl,
                    slug = slug,
                    sourceId = sourceId,
                    text = trimmed,
                    spoiler = spoiler,
                    replyTarget = replyTarget!!,
                    replyId = anchor.id
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                handleFailedCommunityWrite(anchor, t)
                throw t
            }
            communityWriteOutbox.remove(anchor.id)
            return@nonCancellableTimed
        }
        // FB-02 (Wave-2D): the create rules require an existing publicProfiles
        // doc whose snapshot equals this comment's. A legacy named user who
        // never completed profile setup has none — ensure one (create-if-
        // absent, private by default) before enqueueing, and build the
        // snapshot from the ensured profile so the two always agree.
        val ensuredProfile = ensurePublicProfile(profile)
        val comment = CommunityComment(
            id = UUID.randomUUID().toString(),
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            slug = slug,
            sourceId = sourceId,
            parentId = replyTarget?.parentId,
            threadRootId = replyTarget?.parentId,
            reviewId = replyTarget?.reviewId,
            replyToUid = replyTarget?.replyToUid,
            replyToUsername = replyTarget?.replyToUsername,
            authorUid = ensuredProfile.uid,
            authorName = ensuredProfile.displayName.ifBlank { ensuredProfile.username },
            authorUsername = ensuredProfile.username,
            authorAvatarUrl = ensuredProfile.avatarUrl,
            authorBadge = ensuredProfile.badgeLabel,
            text = trimmed,
            mentions = extractMentions(trimmed),
            spoiler = spoiler,
            createdAt = System.currentTimeMillis()
        )
        // U-18e: durable write path. The intent is persisted BEFORE the first
        // attempt and the recovery worker is scheduled, so a process death
        // mid-write cannot swallow the comment. The comment document id IS the
        // write id, so the worker's replay overwrites the same document
        // instead of posting it twice.
        val write = PendingCommunityWrite(
            id = comment.id,
            kind = CommunityWriteKind.COMMENT,
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            slug = slug,
            sourceId = sourceId,
            text = trimmed,
            spoiler = spoiler,
            authorUid = ensuredProfile.uid,
            authorName = ensuredProfile.displayName.ifBlank { ensuredProfile.username },
            authorUsername = ensuredProfile.username,
            authorAvatarUrl = ensuredProfile.avatarUrl,
            authorBadge = ensuredProfile.badgeLabel,
            createdAt = comment.createdAt
        )
        communityWriteOutbox.enqueue(write)
        communityWriteScheduler.schedule()
        try {
            communityWriteExecutor.execute(write)
        } catch (cancellation: CancellationException) {
            // The attempt was cut short (deadline / cancellation): the row
            // stays, the worker re-drives it.
            throw cancellation
        } catch (t: Throwable) {
            handleFailedCommunityWrite(write, t)
            throw t
        }
        communityWriteOutbox.remove(write.id)
        // Top-level mentions still notify via push-reply (which carries the
        // old tally hook for old apps). Replies never reach here — the
        // replies endpoint owns their count and their REPLY/MENTION fan-out,
        // so a push failure can't undercount a new-path reply.
        if (shouldNotifyViaPushReply(replyTarget, comment.mentions)) {
            sendPushNotification(mangaId, chapterUrl, comment.id)
        }
        }
    }

    /**
     * U-18e: a failed foreground write.
     *
     * A retryable failure keeps the row in the outbox (the worker re-drives
     * it with backoff); a terminal failure is recorded and dropped, because
     * retrying it could never succeed. Either way the failure is never
     * silently swallowed: the caller rethrows it to the UI.
     */
    protected suspend fun handleFailedCommunityWrite(
        write: PendingCommunityWrite,
        error: Throwable
    ) {
        when (classifyCommunityWriteFailure(error)) {
            CommunityWriteFailureKind.TERMINAL -> {
                communityWriteOutbox.recordFailure(write.id, describeCommunityWriteFailure(error))
                communityWriteOutbox.remove(write.id)
            }
            CommunityWriteFailureKind.RETRYABLE -> {
                communityWriteOutbox.recordRetry(write.id, describeCommunityWriteFailure(error))
            }
        }
    }

    /**
     * FE-21: finds (or durably creates) the outbox anchor for one reply
     * intent. A manual retry re-enters postMangaComment with the same
     * profile/manga/chapter/target/text, so the pending anchor is reused
     * and its id rides along as the client `replyId`; the server's
     * create-if-absent transaction then guarantees one reply doc and one
     * replyCount increment however many attempts actually committed.
     *
     * The target is encoded in the anchor's review-only fields
     * (reviewTitle = parentId, reviewBody = reviewId) and the anchor's kind
     * is REPLY (Wave-2D): the recovery worker delivers it through the same
     * replies endpoint with the same replyId, so a process death mid-attempt
     * still lands exactly one reply. Wave-1D anchors persisted under COMMENT
     * with the same field encoding are recognised by [isReplyAnchor] and
     * reused, never delivered as top-level comments.
     */
    protected suspend fun resolveReplyOutboxWrite(
        profile: CommunityProfile,
        mangaId: String,
        chapterUrl: String?,
        slug: String,
        sourceId: String,
        text: String,
        spoiler: Boolean,
        replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget
    ): PendingCommunityWrite {
        val parentId = replyTarget.parentId
        val reviewId = replyTarget.reviewId
        val existing = communityWriteOutbox.pending().firstOrNull { write ->
            write.isReplyAnchor() &&
                write.mangaId == mangaId &&
                write.chapterUrl == chapterUrl &&
                write.slug == slug &&
                write.sourceId == sourceId &&
                write.text == text &&
                write.spoiler == spoiler &&
                write.authorUid == profile.uid &&
                write.reviewTitle == parentId &&
                write.reviewBody == reviewId
        }
        if (existing != null) return existing
        val anchor = PendingCommunityWrite(
            id = UUID.randomUUID().toString(),
            kind = CommunityWriteKind.REPLY,
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            slug = slug,
            sourceId = sourceId,
            text = text,
            spoiler = spoiler,
            authorUid = profile.uid,
            authorName = profile.displayName.ifBlank { profile.username },
            authorUsername = profile.username,
            authorAvatarUrl = profile.avatarUrl,
            authorBadge = profile.badgeLabel,
            createdAt = System.currentTimeMillis(),
            reviewTitle = parentId,
            reviewBody = reviewId
        )
        communityWriteOutbox.enqueue(anchor)
        return anchor
    }

    /**
     * U-19 reply-create: POST /api/community/replies (vote-pattern HTTP).
     * Throws on any non-2xx — the caller must surface the failure, never
     * retry via the old direct-write + push-reply bump (that bump is the
     * defect this endpoint replaces). FE-21: [replyId] is the durable
     * outbox anchor id; the server treats a replay as a duplicate ack.
     */
    protected suspend fun createReplyViaEndpoint(
        mangaId: String,
        chapterUrl: String?,
        slug: String,
        sourceId: String,
        text: String,
        spoiler: Boolean,
        replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget,
        replyId: String
    ) {
        // Replies must survive navigation like every other community write.
        nonCancellableTimed {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val token = sessionManager.currentIdToken() ?: error(context.getString(R.string.community_error_sign_in))
                val payload = buildReplyRequestPayload(
                    mangaId = mangaId,
                    chapterUrl = chapterUrl,
                    slug = slug,
                    sourceId = sourceId,
                    text = text,
                    spoiler = spoiler,
                    replyTarget = replyTarget,
                    replyId = replyId
                )
                val body = org.json.JSONObject().apply {
                    for ((key, value) in payload) {
                        when (value) {
                            is String -> put(key, value)
                            is Boolean -> put(key, value)
                            is Number -> put(key, value)
                            else -> put(key, value.toString())
                        }
                    }
                }
                val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}$REPLIES_ENDPOINT_PATH").openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $token")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.outputStream.use { output -> output.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    check(conn.responseCode in 200..299) { context.getString(R.string.community_error_post) }
                    // Strict read — a body without the server-issued reply id
                    // is a failed create like any other non-2xx.
                    val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                    check(json.optString("id", "").isNotBlank()) { context.getString(R.string.community_error_post) }
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    protected suspend fun sendPushNotification(mangaId: String, chapterUrl: String?, commentId: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val token = sessionManager.currentIdToken() ?: return@withContext
                val body = org.json.JSONObject().apply {
                    put("mangaId", mangaId)
                    put("commentId", commentId)
                    if (chapterUrl != null) put("chapterUrl", chapterUrl)
                }
                val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/notifications/push-reply").openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $token")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.outputStream.use { os -> os.write(body.toString().toByteArray()) }
                    conn.responseCode // just trigger the request
                } finally {
                    conn.disconnect()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Push notifications are best-effort — never fail the parent write.
                Unit
            }
        }

    /**
     * Edit-mention trigger: the dashboard diffs current @mentions against
     * already-notified ones in `commentNotificationDispatches` and notifies
     * only fresh mentions. Best-effort — never fails the edit.
     */
    protected suspend fun notifyEdit(
        mangaId: String,
        chapterUrl: String?,
        commentId: String? = null,
        reviewId: String? = null
    ) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val token = sessionManager.currentIdToken() ?: return@withContext
            val body = org.json.JSONObject().apply {
                put("mangaId", mangaId)
                if (chapterUrl != null) put("chapterUrl", chapterUrl)
                if (commentId != null) put("commentId", commentId)
                if (reviewId != null) put("reviewId", reviewId)
            }
            val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/notifications/push-edit").openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.outputStream.use { os -> os.write(body.toString().toByteArray()) }
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            Unit
        }
    }

    /**
     * Follow trigger: client already wrote the relationships batch; the server
     * verifies it exists then fans out the FOLLOW notification + FCM via the
     * Admin SDK (clients cannot write to another user's notifications).
     */
    protected suspend fun notifyFollow(targetUid: String) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val token = sessionManager.currentIdToken() ?: return@withContext
                val body = org.json.JSONObject().apply { put("targetUid", targetUid) }
                val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/notifications/follow").openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $token")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.outputStream.use { os -> os.write(body.toString().toByteArray()) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                Unit
            }
        }

    protected suspend fun voteOnContent(targetType: String, mangaId: String?, targetId: String, vote: Int): com.exapps.mangaworld.domain.model.VoteOutcome {
        require(targetId.isNotBlank()) { context.getString(R.string.community_error_invalid_content) }
        // Votes must survive navigation like every other community write.
        return nonCancellableTimed {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val token = sessionManager.currentIdToken() ?: error(context.getString(R.string.community_error_sign_in))
            val body = org.json.JSONObject().apply {
                put("targetType", targetType)
                put("targetId", targetId)
                if (mangaId != null) put("mangaId", mangaId)
                put("vote", vote)
            }
            val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/community/vote").openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.outputStream.use { output -> output.write(body.toString().toByteArray(Charsets.UTF_8)) }
                check(conn.responseCode in 200..299) { context.getString(R.string.community_error_vote) }
                // Authoritative post-vote state (rec-2): drives the optimistic
                // echo reconcile. Strict read — a body without counts is a
                // failed vote like any other non-2xx.
                val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                val action = json.optString("action", "added")
                com.exapps.mangaworld.domain.model.VoteOutcome(
                    likes = json.getInt("likes"),
                    dislikes = json.getInt("dislikes"),
                    myVote = if (action == "removed") null else vote,
                    action = action
                )
            } finally {
                conn.disconnect()
            }
        }
        }
    }

    protected suspend fun reportContent(
        targetId: String,
        targetType: String,
        mangaId: String,
        chapterUrl: String?,
        reportedUid: String,
        reason: String
    ) {
        nonCancellableTimed {
        val reporter = requireNamedProfile()
        val trimmedReason = reason.trim().take(500)
        require(trimmedReason.isNotBlank()) { context.getString(R.string.community_error_report_reason_required) }
        // #2 report-flood quota + dedupe. Firestore rules cannot rate-limit, so
        // the client enforces: at most MAX_REPORTS_PER_HOUR recent reports per
        // reporter (single-field query — no composite index needed), and one
        // open report per reporter+target via a deterministic doc ID, so a
        // double-tap or replay cannot stack duplicates.
        val hourAgo = System.currentTimeMillis() - REPORT_WINDOW_MS
        val recent = firestore.collection("moderationReports")
            .whereEqualTo("reporterUid", reporter.uid)
            .limit(REPORT_QUOTA_PROBE)
            .get().await()
        val recentCount = recent.documents.count {
            (it.getLong("createdAt") ?: 0L) > hourAgo
        }
        require(recentCount < MAX_REPORTS_PER_HOUR) { context.getString(R.string.community_error_report_quota) }
        val dedupeId = reportDedupeId(reporter.uid, targetType, targetId)
        val existing = firestore.collection("moderationReports").document(dedupeId).get().await()
        if (existing.exists() && existing.getString("status") == "open") {
            error(context.getString(R.string.community_error_report_duplicate))
        }
        val reportId = if (existing.exists()) UUID.randomUUID().toString() else dedupeId
        firestore.collection("moderationReports").document(reportId)
            .set(
                mapOf(
                    "id" to reportId,
                    // Keep commentId for older releases while exposing the typed name to new consumers.
                    "commentId" to targetId,
                    "targetId" to targetId,
                    "targetType" to targetType,
                    "mangaId" to mangaId,
                    "chapterUrl" to chapterUrl,
                    "reportedUid" to reportedUid,
                    "reporterUid" to reporter.uid,
                    "reason" to trimmedReason,
                    "createdAt" to System.currentTimeMillis(),
                    "status" to "open"
                )
            )
            .await()
        }
    }

    protected suspend fun currentProfileOrThrow(): CommunityProfile {
        val uid = sessionManager.ensureFirebaseSession() ?: error(context.getString(R.string.community_error_sign_in))
        return getCurrentProfile() ?: defaultProfile(uid)
    }

    /**
     * Write-path gate: community writes are named-users-only. This must run
     * BEFORE [currentProfileOrThrow], which silently provisions an anonymous
     * session that server rules reject — guests get a sign-in error, not an
     * opaque PERMISSION_DENIED. (F8: defense in depth alongside
     * firestore.rules canWriteCommunity.)
     */
    protected suspend fun requireNamedProfile(): CommunityProfile {
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        return currentProfileOrThrow()
    }

    /**
     * FB-02 follow-through (Wave-2D): guarantees a `publicProfiles` doc exists
     * before a DIRECT Firestore comment/review create, because the Wave-1E
     * create rules require one (missing doc fails closed) whose snapshot
     * fields equal the submitted author snapshot.
     *
     * Create-if-absent ONLY: an existing doc is returned as parsed and never
     * written, so existing privacy flags are untouched. A missing doc is
     * created in one transaction with private-by-default flags
     * (`isPublic: false` + the three show* flags — the same posture as the
     * FB-01 backfill) and the snapshot fields of the in-memory [profile]
     * (bounded/coerced to what `validProfileStrings` accepts), and that
     * ensured profile is returned for the caller to build the snapshot from.
     * A concurrent creator wins the transaction; the loser re-reads theirs.
     *
     * Blank/invalid usernames are OMITTED rather than written empty (the
     * rules reject a present-but-blank username); the rules' `.get(field,
     * default)` reads then resolve to `""`, matching the ensured profile.
     *
     * Callers: the comment and review CREATE seams only (before enqueueing
     * the durable write, so a worker replay finds the doc already there).
     * Replies are server-created (Admin SDK) and need no doc. A failure here
     * surfaces to the caller before anything is enqueued — nothing is lost,
     * the composer text is retained for a manual retry.
     */
    protected suspend fun ensurePublicProfile(profile: CommunityProfile): CommunityProfile {
        val profileRef = firestore.collection("publicProfiles").document(profile.uid)
        val existingSnap = profileRef.get().await()
        if (existingSnap.exists()) {
            return existingSnap.toProfile() ?: profile
        }
        val now = System.currentTimeMillis()
        val ensured = profile.copy(
            username = profile.username.takeIf { UsernameRules.REGEX.matches(it) } ?: "",
            displayName = profile.displayName.take(64),
            avatarUrl = profile.avatarUrl?.take(2048),
            badgeLabel = profile.badgeLabel.takeIf { it in FirebaseCommunityRepository.ENSURED_PROFILE_BADGES } ?: "Beginner",
            isPublic = false,
            showListsPublic = false,
            showActivityPublic = false,
            showLibraryPublic = false,
            createdAt = profile.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )
        val data = mutableMapOf<String, Any>(
            "displayName" to ensured.displayName,
            "badgeLabel" to ensured.badgeLabel,
            "isPublic" to false,
            "showListsPublic" to false,
            "showActivityPublic" to false,
            "showLibraryPublic" to false,
            "createdAt" to ensured.createdAt,
            "updatedAt" to ensured.updatedAt
        )
        if (ensured.username.isNotBlank()) data["username"] = ensured.username
        ensured.avatarUrl?.let { data["avatarUrl"] = it }
        var stored: CommunityProfile? = null
        firestore.runTransaction { transaction ->
            val current = transaction.get(profileRef)
            if (!current.exists()) {
                transaction.set(profileRef, data)
                stored = ensured
            }
        }.await()
        return stored ?: profileRef.get().await().toProfile() ?: ensured
    }

    protected fun extractMentions(text: String): List<String> = communityMentions(text)

    protected suspend fun propagateAuthorSnapshot(profile: CommunityProfile) {
        val authorFields = mapOf<String, Any?>(
            "authorName" to profile.displayName.ifBlank { profile.username },
            "authorUsername" to profile.username,
            "authorAvatarUrl" to profile.avatarUrl
        )
        val commentReferences = collectAuthorContentRefs(profile.uid, "comments")
        val reviewReferences = collectAuthorContentRefs(profile.uid, "reviews")

        // Rules read the single public-profile document to validate each author snapshot. Keep
        // batches safely below Firestore's 20 document-access-call ceiling even if rule reads
        // are not cached across writes.
        (commentReferences + reviewReferences)
            .chunked(15)
            .forEach { references ->
                firestore.runBatch { batch ->
                    references.forEach { reference -> batch.update(reference, authorFields) }
                }.await()
            }
    }

    /**
     * Paginated collectionGroup fetch of one author's content, hard-capped so a
     * prolific author cannot turn a profile rename into an unbounded read burst
     * (H-review). 300-page batches × 10 pages ≈ 3 000 docs per collection.
     */
    protected suspend fun collectAuthorContentRefs(uid: String, collection: String): List<DocumentReference> {
        val references = mutableListOf<DocumentReference>()
        var lastUpdatedAt: Long? = null
        var pages = 0
        do {
            var query: Query = firestore.collectionGroup(collection)
                .whereEqualTo("authorUid", uid)
                .orderBy("updatedAt")
                .limit(300)
            lastUpdatedAt?.let { ts -> query = query.startAfter(ts) }
            val snapshot = query.get().await()
            references += snapshot.documents.map { it.reference }
            lastUpdatedAt = snapshot.documents.lastOrNull()?.getLong("updatedAt")
            pages++
        } while (snapshot.size() == 300 && pages < 10)
        return references
    }

    /**
     * Content gate for every community write.
     *
     * Server-only: the dashboard's /api/community/moderate re-checks the
     * published `community_banned_keywords` Remote Config parameter with the
     * Admin SDK, which a repackaged APK cannot skip (H-review). The former
     * client-side Layer-1 check read the same parameter locally — redundant
     * with the server gate and trivially bypassed — so it was removed; the
     * server remains the single source of truth. Server check is fail-open
     * so an outage can't silence the whole community; post-hoc
     * moderationReports remain the backstop.
     */
    protected suspend fun validateModeration(text: String) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val token = sessionManager.currentIdToken() ?: return@withContext
                val body = org.json.JSONObject().apply { put("text", text) }
                val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/community/moderate").openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $token")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.outputStream.use { os -> os.write(body.toString().toByteArray()) }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val response = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                        require(response.optBoolean("allowed", true)) {
                            context.getString(R.string.community_error_banned_content)
                        }
                    }
                    // Non-2xx → fail-open (server outage must not block posting).
                } finally {
                    conn.disconnect()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Network/parse failure → fail-open, matching the endpoint's contract.
            }
        }
    }

    protected suspend fun getCurrentProfileForUid(uid: String): CommunityProfile? =
        firestore.collection("publicProfiles").document(uid).get().await().toProfile()

    protected suspend fun publicProfileUsername(uid: String): String =
        getCurrentProfileForUid(uid)?.username ?: ""
}

/** Probe cap: quota math only needs to know "more than 10 in the window". */
private const val REPORT_QUOTA_PROBE = 25L
