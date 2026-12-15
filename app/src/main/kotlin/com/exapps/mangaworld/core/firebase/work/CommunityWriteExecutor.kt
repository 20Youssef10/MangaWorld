package com.exapps.mangaworld.core.firebase.work

import com.exapps.mangaworld.core.firebase.CloudinaryUploader
import com.exapps.mangaworld.core.firebase.REPLIES_ENDPOINT_PATH
import com.exapps.mangaworld.core.firebase.buildReplyRequestPayload
import com.exapps.mangaworld.core.firebase.toMap
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityReplyTarget
import com.exapps.mangaworld.domain.model.MangaReview
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * U-18e: performs one durable community write.
 *
 * The interface is the seam that lets the worker and the foreground path run
 * the SAME code (a worker-only copy of the write logic would drift from the
 * production one within a release) and lets the JVM suite drive the retry
 * policy with a fake executor.
 */
interface CommunityWriteExecutor {
    /**
     * Publishes [write] and returns the id of the created/updated document.
     *
     * @throws Exception when the write did not land. The caller classifies the
     *   failure (retryable vs terminal) — see [classifyCommunityWriteFailure].
     */
    suspend fun execute(write: PendingCommunityWrite): String
}

/**
 * Production [CommunityWriteExecutor]: Firestore for comments and reviews,
 * the replies endpoint for reply anchors (Wave-2D FE-21 follow-through).
 *
 * All writes are idempotent by construction, so replaying them after a
 * process death cannot duplicate anything:
 * - a comment is stored under the write id;
 * - a review is stored under the author's uid (one review per user per manga);
 * - a reply carries the write id as the client replyId, and the endpoint's
 *   create-if-absent transaction acks a replay as a duplicate.
 */
@Singleton
class FirestoreCommunityWriteExecutor @Inject constructor(
    private val firestore: FirebaseFirestore
) : CommunityWriteExecutor {

    override suspend fun execute(write: PendingCommunityWrite): String = when (write.kind) {
        // A legacy Wave-1D anchor (COMMENT kind, target in the review-only
        // fields) must never land as a top-level comment — see isReplyAnchor.
        CommunityWriteKind.COMMENT -> if (write.isReplyAnchor()) writeReply(write) else writeComment(write)
        CommunityWriteKind.REVIEW -> writeReview(write)
        CommunityWriteKind.REPLY -> writeReply(write)
    }

    /**
     * Wave-2D: delivers one reply anchor through POST /api/community/replies,
     * mirroring the repository's foreground `createReplyViaEndpoint` (same
     * payload builder, same 5s bounds) so foreground and worker delivery can
     * never drift apart. The write id rides along as the client replyId, so
     * a replay after a lost response is a server-side duplicate ack, not a
     * second reply.
     *
     * Failure mapping (see [classifyCommunityWriteFailure]):
     * - missing target / signed-in author mismatch -> IllegalState/Argument,
     *   TERMINAL (recorded + dropped by the drainer; retrying unchanged
     *   could never succeed, and posting under a different author than the
     *   anchor's must never happen);
     * - HTTP 408/429/5xx and transport errors -> IOException, RETRYABLE
     *   (the drainer's bounded attempt budget + WorkManager backoff apply);
     * - any other non-2xx (400 invalid/conflict, 401/403 auth, 404 parent
     *   gone) -> IllegalArgumentException, TERMINAL.
     */
    private suspend fun writeReply(write: PendingCommunityWrite): String {
        val parentId = write.reviewTitle?.takeIf { it.isNotBlank() }
        val reviewId = write.reviewBody?.takeIf { it.isNotBlank() }
        require(parentId != null || reviewId != null) {
            "reply write ${write.id} carries no target"
        }
        // The endpoint derives the author from the token, so the anchor may
        // only be delivered as its own author — the HTTP twin of the rules'
        // authorUid binding on the Firestore paths.
        val authUser = FirebaseAuth.getInstance().currentUser
        check(authUser != null && authUser.uid == write.authorUid) {
            "reply write ${write.id}: signed-in author mismatch"
        }
        val token = authUser!!.getIdToken(true).await()?.token
        if (token.isNullOrBlank()) throw IOException("reply write ${write.id}: no id token")

        withContext(Dispatchers.IO) {
            val payload = buildReplyRequestPayload(
                mangaId = write.mangaId,
                chapterUrl = write.chapterUrl,
                slug = write.slug,
                sourceId = write.sourceId,
                text = write.text,
                spoiler = write.spoiler,
                replyTarget = CommunityReplyTarget(parentId = parentId, reviewId = reviewId),
                replyId = write.id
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
            val conn = java.net.URL("${CloudinaryUploader.DASHBOARD_BASE_URL}$REPLIES_ENDPOINT_PATH")
                .openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.doOutput = true
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                conn.outputStream.use { output -> output.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 200..299) {
                    // Strict read, mirroring the foreground path: a 2xx body
                    // without the server-issued reply id is a failed create.
                    // Retryable (IOException): the replyId makes the replay a
                    // duplicate ack if the server did commit.
                    val json = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                    if (json.optString("id", "").isBlank()) {
                        throw IOException("reply write ${write.id}: response carries no reply id")
                    }
                } else if (isRetryableReplyHttpStatus(code)) {
                    throw IOException("reply write ${write.id}: endpoint HTTP $code")
                } else {
                    throw IllegalArgumentException("reply write ${write.id}: endpoint HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
        return write.id
    }

    private suspend fun writeComment(write: PendingCommunityWrite): String {
        val comment = CommunityComment(
            id = write.id,
            mangaId = write.mangaId,
            chapterUrl = write.chapterUrl,
            slug = write.slug,
            sourceId = write.sourceId,
            authorUid = write.authorUid,
            authorName = write.authorName,
            authorUsername = write.authorUsername,
            authorAvatarUrl = write.authorAvatarUrl,
            authorBadge = write.authorBadge ?: DEFAULT_BADGE,
            text = write.text,
            mentions = communityMentions(write.text),
            spoiler = write.spoiler,
            createdAt = write.createdAt
        )
        commentsCollection(write.mangaId, write.chapterUrl)
            .document(write.id)
            .set(comment.toMap())
            .await()
        return write.id
    }

    private suspend fun writeReview(write: PendingCommunityWrite): String {
        val rating = (write.rating ?: 0).coerceIn(1, 5)
        val reviewRef = firestore.collection("community_manga")
            .document(write.mangaId)
            .collection("reviews")
            .document(write.authorUid)
        val existing = reviewRef.get().await()
        val now = System.currentTimeMillis()
        if (existing.exists()) {
            // Edit path: keep `createdAt` and every field the rules do not
            // allow us to rewrite.
            reviewRef.update(
                mapOf(
                    "rating" to rating,
                    "title" to write.reviewTitle.orEmpty(),
                    "body" to write.reviewBody.orEmpty(),
                    // Refresh the denormalized author snapshot so the card always
                    // matches the current public profile (allowed by rules).
                    "authorName" to write.authorName,
                    "authorUsername" to write.authorUsername,
                    "authorAvatarUrl" to write.authorAvatarUrl,
                    "isDeleted" to false,
                    "updatedAt" to now
                )
            ).await()
        } else {
            val review = MangaReview(
                id = write.authorUid,
                mangaId = write.mangaId,
                authorUid = write.authorUid,
                authorName = write.authorName,
                authorUsername = write.authorUsername,
                authorAvatarUrl = write.authorAvatarUrl,
                authorBadge = write.authorBadge ?: DEFAULT_BADGE,
                rating = rating,
                title = write.reviewTitle.orEmpty(),
                body = write.reviewBody.orEmpty(),
                updatedAt = now,
                isDeleted = false
            )
            reviewRef.set(review.toMap()).await()
        }
        return write.authorUid
    }

    private fun commentsCollection(mangaId: String, chapterUrl: String?) =
        if (chapterUrl == null) {
            firestore.collection("community_manga").document(mangaId).collection("comments")
        } else {
            firestore.collection("community_manga").document(mangaId)
                .collection("chapters").document(communityChapterKey(chapterUrl))
                .collection("comments")
        }

    private companion object {
        const val DEFAULT_BADGE = "Beginner"
    }
}

/**
 * Pure HTTP-status policy for reply delivery, pinned by unit test like the
 * Firestore code-name seam in [kindForFirestoreCode]: 408/429/5xx may succeed
 * later (retryable); every other non-2xx is a refusal that retrying the same
 * payload cannot fix (terminal).
 */
internal fun isRetryableReplyHttpStatus(code: Int): Boolean =
    code == 408 || code == 429 || code in 500..599
