package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor
import com.exapps.mangaworld.core.firebase.work.CommunityWriteKind
import com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox
import com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler
import com.exapps.mangaworld.core.firebase.work.PendingCommunityWrite
import com.exapps.mangaworld.core.util.suspendRunCatching
import android.content.Context
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.domain.model.CommunityChatMessage
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CustomUserList
import com.exapps.mangaworld.domain.model.CustomUserListItem
import com.exapps.mangaworld.domain.model.MangaReview
import com.exapps.mangaworld.domain.model.ReaderReaction
import com.exapps.mangaworld.domain.UsernameRules
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.UUID

/**
 * U-35 write-axis delegate. Bodies moved verbatim from the former inner
 * class in [FirebaseCommunityRepository]; shared state/helpers come from
 * [CommunityOpsBase] via [CommunityWriteHelpers]. No behaviour change.
 */
internal class CommunityWriteOps(
    firestore: com.google.firebase.firestore.FirebaseFirestore,
    realtimeDb: com.google.firebase.database.FirebaseDatabase,
    sessionManager: FirebaseSessionManager,
    readChapterDao: com.exapps.mangaworld.core.data.local.dao.ReadChapterDao,
    context: android.content.Context,
    settingsRepository: com.exapps.mangaworld.domain.repository.SettingsRepository,
    communityWriteOutbox: com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox,
    communityWriteExecutor: com.exapps.mangaworld.core.firebase.work.CommunityWriteExecutor,
    communityWriteScheduler: com.exapps.mangaworld.core.firebase.work.CommunityWriteScheduler,
    dashboardApiClient: DashboardApiClient
) : CommunityWriteHelpers(firestore, realtimeDb, sessionManager, readChapterDao, context, settingsRepository, communityWriteOutbox, communityWriteExecutor, communityWriteScheduler, dashboardApiClient) {
    suspend fun upsertProfile(username: String, bio: String, isPublic: Boolean, avatarUrl: String?, bannerUrl: String?, displayName: String, location: String, birthday: Long?) {
        nonCancellableTimed {
        val uid = sessionManager.ensureFirebaseSession() ?: return@nonCancellableTimed
        val normalized = username.trim().lowercase()
        require(normalized.isNotBlank()) { context.getString(R.string.auth_error_username_required) }
        require(normalized.length in 3..20) { context.getString(R.string.auth_error_username_invalid) }
        require(UsernameRules.REGEX.matches(normalized)) { context.getString(R.string.auth_error_username_invalid) }

        val existing = getCurrentProfile() ?: defaultProfile(uid)
        // Badge is server-owned (dashboard events endpoint): preserve
        // whatever the server last wrote instead of recomputing locally.
        val newBadge = existing.badgeLabel
        // A-13: displayName/location are pass-through (blank clears them) —
        // the old ifBlank-keep-old fallback made them impossible to clear.
        // A-14: backfill createdAt for pre-v8.4.5 profiles that lack it.
        val now = System.currentTimeMillis()
        val profile = existing.copy(
            username = username.trim(),
            displayName = displayName.trim(),
            bio = bio.trim(),
            location = location.trim(),
            birthday = birthday,
            isPublic = isPublic,
            badgeLabel = newBadge,
            avatarUrl = avatarUrl ?: existing.avatarUrl,
            bannerUrl = bannerUrl ?: existing.bannerUrl,
            createdAt = existing.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )

        val usernameRef = firestore.collection("usernames").document(normalized)
        val profileRef = firestore.collection("publicProfiles").document(uid)
        firestore.runTransaction { transaction ->
            // If username changed, check uniqueness and clean up old username doc
            val oldNormalized = existing.username.trim().lowercase()
            if (oldNormalized != normalized && oldNormalized.isNotBlank()) {
                val oldUsernameOwner = transaction.get(firestore.collection("usernames").document(oldNormalized)).getString("uid")
                if (oldUsernameOwner == uid) {
                    transaction.delete(firestore.collection("usernames").document(oldNormalized))
                }
            }
            val currentOwner = transaction.get(usernameRef).getString("uid")
            require(currentOwner == null || currentOwner == uid) { context.getString(R.string.auth_error_username_taken) }
            // Use SetOptions.merge to update existing doc, never create a separate one
            transaction.set(profileRef, profile.toEditableMap(), SetOptions.merge())
            transaction.set(
                usernameRef,
                mapOf("uid" to uid, "username" to profile.username, "updatedAt" to profile.updatedAt)
            )
        }.await()

        // Propagate the denormalized author snapshot without exceeding Firestore's 500-write batch limit.
        try {
            propagateAuthorSnapshot(profile)
        } catch (throwable: kotlinx.coroutines.CancellationException) {
            throw throwable
        } catch (_: Exception) {
            // The profile itself is already saved. A later profile update can retry this best-effort sync.
        }
        }
    }

    suspend fun updateProfilePrivacyFlag(flag: com.exapps.mangaworld.domain.repository.ProfilePrivacyFlag, value: Boolean) {
        nonCancellableTimed {
        val uid = sessionManager.ensureFirebaseSession() ?: return@nonCancellableTimed
        // Single-key merge: no read, so a concurrent toggle from another
        // device can never be clobbered (RA-5). Rules allow any subset of the
        // profile allowlist, so one key + updatedAt passes as-is.
        firestore.collection("publicProfiles").document(uid).set(
            mapOf(
                flag.field to value,
                "updatedAt" to System.currentTimeMillis()
            ),
            SetOptions.merge()
        ).await()
        }
    }

    suspend fun createOrUpdateList(listId: String?, name: String, description: String, coverUrl: String, rating: Float, genres: List<String>, isPublic: Boolean): String {
        return nonCancellableTimed {
        // L3 (guest-cloud-access audit): custom lists are a named-user cloud
        // feature. Check BEFORE ensureFirebaseSession(), which would mint an
        // anonymous session (sendChatMessage parity, L392).
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val uid = sessionManager.ensureFirebaseSession() ?: error(context.getString(R.string.community_error_sign_in))
        val id = listId ?: UUID.randomUUID().toString()
        val doc = firestore.collection("users").document(uid).collection("lists").document(id)
        // Server-side count — the old full-collection download existed only for a number.
        val existingCount = suspendRunCatching {
            doc.collection("items").count().get(AggregateSource.SERVER).await().count
        }.getOrDefault(0L).toInt()
        val payload = CustomUserList(
            id = id,
            name = name.trim(),
            description = description.trim(),
            coverUrl = coverUrl,
            rating = rating,
            genres = genres,
            isPublic = isPublic,
            itemCount = existingCount,
            updatedAt = System.currentTimeMillis()
        )
        doc.set(payload.toMap()).await()
        id
        }
    }

    suspend fun deleteList(listId: String) {
        nonCancellableTimed {
        // L3 named-user guard (see createOrUpdateList).
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val uid = sessionManager.ensureFirebaseSession() ?: return@nonCancellableTimed
        val doc = firestore.collection("users").document(uid).collection("lists").document(listId)
        val items = doc.collection("items").get().await().documents
        // Firestore batches cap at 500 operations — chunk so large lists can
        // actually be deleted (M-review; mirrors FirebaseSyncManager.commitChunked).
        (items.map { it.reference } + doc).chunked(400).forEach { chunk ->
            firestore.runBatch { batch ->
                chunk.forEach(batch::delete)
            }.await()
        }
        }
    }

    suspend fun addMangaToList(listId: String, item: CustomUserListItem) {
        nonCancellableTimed {
        // L3 named-user guard (see createOrUpdateList).
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val uid = sessionManager.ensureFirebaseSession() ?: return@nonCancellableTimed
        val listDoc = firestore.collection("users").document(uid).collection("lists").document(listId)
        val itemDoc = listDoc.collection("items").document(item.mangaId)
        val existed = itemDoc.get().await().exists()
        itemDoc.set(item.toMap()).await()
        listDoc.update(
            mapOf(
                "itemCount" to FieldValue.increment(if (existed) 0 else 1),
                "updatedAt" to System.currentTimeMillis()
            )
        ).await()
        }
    }

    suspend fun removeMangaFromList(listId: String, mangaId: String) {
        nonCancellableTimed {
        // L3 named-user guard (see createOrUpdateList).
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val uid = sessionManager.ensureFirebaseSession() ?: return@nonCancellableTimed
        val listDoc = firestore.collection("users").document(uid).collection("lists").document(listId)
        val itemDoc = listDoc.collection("items").document(mangaId)
        // Mirror addMangaToList: only decrement when the item actually existed,
        // otherwise repeated removes drive itemCount negative (L-review).
        val existed = itemDoc.get().await().exists()
        if (!existed) return@nonCancellableTimed
        itemDoc.delete().await()
        listDoc.update(
            mapOf(
                "itemCount" to FieldValue.increment(-1),
                "updatedAt" to System.currentTimeMillis()
            )
        ).await()
        }
    }

    suspend fun postMangaComment(mangaId: String, slug: String, sourceId: String, text: String, spoiler: Boolean, replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?) {
        postComment(mangaId, slug, sourceId, null, text, spoiler, replyTarget)
    }

    suspend fun postChapterComment(mangaId: String, slug: String, sourceId: String, chapterUrl: String, text: String, spoiler: Boolean, replyTarget: com.exapps.mangaworld.domain.model.CommunityReplyTarget?) {
        postComment(mangaId, slug, sourceId, chapterUrl, text, spoiler, replyTarget)
    }

    suspend fun upsertReview(mangaId: String, slug: String, sourceId: String, rating: Int, title: String, body: String) {
        // U-18e: the write is persisted in the durable outbox BEFORE the
        // first attempt, so a process death mid-write cannot swallow the
        // review. A review is stored under the author's uid (one review
        // per user per manga), so the worker's replay updates the SAME
        // document instead of posting a second one.
        //
        // Review edits must survive navigation: the ViewModel's viewModelScope is
        // cancelled the moment the screen is left, which previously aborted the
        // read-then-write below mid-flight while the UI already showed success.
        // NonCancellable lets this block finish even after the parent scope dies.
        nonCancellableTimed {
        val profile = requireNamedProfile()
        val trimmedTitle = title.trim()
        val trimmedBody = body.trim()
        require(trimmedTitle.isNotBlank() || trimmedBody.isNotBlank()) {
            context.getString(R.string.community_error_empty_content)
        }
        validateModeration(trimmedTitle)
        validateModeration(trimmedBody)
        // FB-02 (Wave-2D): same ensure-before-create seam as the comment
        // path — a profile-less legacy named user gets a private default
        // doc (create-if-absent) and the review snapshot is built from
        // the ensured profile, so the create-time snapshot equality in
        // the rules can pass.
        val ensuredProfile = ensurePublicProfile(profile)
        val write = PendingCommunityWrite(
            id = ensuredProfile.uid,
            kind = CommunityWriteKind.REVIEW,
            mangaId = mangaId,
            chapterUrl = null,
            slug = slug,
            sourceId = sourceId,
            text = trimmedBody,
            spoiler = false,
            authorUid = ensuredProfile.uid,
            authorName = ensuredProfile.displayName.ifBlank { ensuredProfile.username },
            authorUsername = ensuredProfile.username,
            authorAvatarUrl = ensuredProfile.avatarUrl,
            authorBadge = ensuredProfile.badgeLabel,
            createdAt = System.currentTimeMillis(),
            rating = rating.coerceIn(1, 5),
            reviewTitle = trimmedTitle,
            reviewBody = trimmedBody
        )
        communityWriteOutbox.enqueue(write)
        communityWriteScheduler.schedule()
        try {
            communityWriteExecutor.execute(write)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            handleFailedCommunityWrite(write, t)
            throw t
        }
        communityWriteOutbox.remove(write.id)
        // Edit-mentions: the dashboard diffs @mentions in title+body against
        // already-notified ones and notifies only fresh mentions (best-effort).
        notifyEdit(mangaId = mangaId, chapterUrl = null, commentId = null, reviewId = ensuredProfile.uid)
        }
    }

    suspend fun updateComment(comment: CommunityComment, text: String, spoiler: Boolean) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        require(profile.uid == comment.authorUid) { context.getString(R.string.community_error_author_edit) }
        val trimmed = text.trim()
        require(trimmed.isNotBlank()) { context.getString(R.string.community_error_empty_content) }
        validateModeration(trimmed)
        commentsCollection(comment.mangaId, comment.chapterUrl).document(comment.id)
            .update(
                mapOf(
                    "text" to trimmed,
                    "spoiler" to spoiler,
                    "mentions" to extractMentions(trimmed),
                    "editedAt" to System.currentTimeMillis()
                )
            )
            .await()
        // Edit-mentions: server diffs against already-notified mentions so only
        // newly-added @mentions fire (best-effort, never fails the edit).
        notifyEdit(mangaId = comment.mangaId, chapterUrl = comment.chapterUrl, commentId = comment.id)
        }
    }

    suspend fun deleteComment(comment: CommunityComment) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        require(profile.uid == comment.authorUid) { context.getString(R.string.community_error_author_delete) }
        val docRef = commentsCollection(comment.mangaId, comment.chapterUrl).document(comment.id)
        // replyCount is transactionally maintained by POST /api/community/replies
        // (U-19), so a zero here genuinely means unreferenced; firestore.rules
        // still re-checks server-side and denies a delete below count > 0,
        // with the soft-delete fallback preserving intent on stale snapshots.
        if (shouldSoftDeleteRoot(comment.replyCount)) {
            // Referenced by replies — retain the anchor document so the thread
            // stays navigable; content is blanked and flagged.
            docRef.update(
                mapOf(
                    "text" to "",
                    "mentions" to emptyList<String>(),
                    "isDeleted" to true,
                    "editedAt" to System.currentTimeMillis()
                )
            ).await()
        } else {
            // v8 (#5): unreferenced content is removed PERMANENTLY instead of
            // leaving a "[deleted]" husk behind. If the server still considers
            // it referenced (fresh replies landed since this snapshot), rules
            // deny the delete — degrade to the soft anchor so the user's
            // intent always succeeds visibly.
            try {
                docRef.delete().await()
            } catch (_: Exception) {
                softDeleteComment(docRef)
            }
        }
        }
    }

    suspend fun deleteReview(review: MangaReview) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        require(profile.uid == review.authorUid) { context.getString(R.string.community_error_author_delete) }
        val reviewRef = firestore.collection("community_manga").document(review.mangaId)
            .collection("reviews").document(review.id)
        // Same transactional-count contract as deleteComment (U-19).
        if (shouldSoftDeleteRoot(review.replyCount)) {
            // Retain the review document to preserve its replies thread.
            reviewRef.update(
                mapOf(
                    "title" to "",
                    "body" to "",
                    "isDeleted" to true,
                    "updatedAt" to System.currentTimeMillis()
                )
            ).await()
        } else {
            // v8 (#5): permanent removal when nothing references it. Also frees
            // the one-review-per-user slot for a fresh write (v8 #8). Same
            // PERMISSION_DENIED fallback as comments: a reply may have landed
            // after this snapshot was taken.
            try {
                reviewRef.delete().await()
            } catch (_: Exception) {
                reviewRef.update(
                    mapOf(
                        "title" to "",
                        "body" to "",
                        "isDeleted" to true,
                        "updatedAt" to System.currentTimeMillis()
                    )
                ).await()
            }
        }
        }
    }

    suspend fun sendPageReaction(mangaId: String, chapterUrl: String, pageIndex: Int, emoji: String, normalizedX: Float, normalizedY: Float) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        require(emoji.trim().length <= 16) { context.getString(R.string.community_error_empty_content) }
        val reaction = ReaderReaction(
            id = UUID.randomUUID().toString(),
            mangaId = mangaId,
            chapterUrl = chapterUrl,
            pageIndex = pageIndex,
            emoji = emoji,
            authorUid = profile.uid,
            authorName = profile.displayName.ifBlank { profile.username },
            normalizedX = normalizedX.coerceIn(0f, 1f),
            normalizedY = normalizedY.coerceIn(0f, 1f)
        )
        firestore.collection("community_presence").document(threadId(mangaId, chapterUrl))
            .collection("reactions").document(reaction.id)
            .set(reaction.toMap())
            .await()
        }
    }

    suspend fun sendChatMessage(roomId: String, text: String) {
        nonCancellableTimed {
        // Chat is named-users-only. Checking BEFORE currentProfileOrThrow() matters:
        // that helper silently provisions an anonymous session, which the RTDB rules
        // now reject — guests must get a sign-in error, not a provisioned identity.
        val currentUser = sessionManager.currentUser()
        if (currentUser == null || currentUser.isAnonymous) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val profile = requireNamedProfile()
        val trimmed = text.trim()
        require(trimmed.isNotBlank()) { context.getString(R.string.community_error_empty_message) }
        require(trimmed.length <= 500) { context.getString(R.string.community_error_banned_content) }
        validateModeration(trimmed)
        val ref = realtimeDb.getReference("chatRooms").child(roomId).child("messages").push()
        val message = CommunityChatMessage(
            id = ref.key ?: UUID.randomUUID().toString(),
            roomId = roomId,
            authorUid = profile.uid,
            authorName = profile.displayName.ifBlank { profile.username },
            authorBadge = profile.badgeLabel,
            text = trimmed,
            createdAt = System.currentTimeMillis()
        )
        ref.setValue(message.toMap()).await()
        }
    }

    suspend fun reportComment(comment: CommunityComment, reason: String) {
        reportContent(
            targetId = comment.id,
            targetType = "comment",
            mangaId = comment.mangaId,
            chapterUrl = comment.chapterUrl,
            reportedUid = comment.authorUid,
            reason = reason
        )
    }

    suspend fun reportReview(review: MangaReview, reason: String) {
        reportContent(
            targetId = review.id,
            targetType = "review",
            mangaId = review.mangaId,
            chapterUrl = null,
            reportedUid = review.authorUid,
            reason = reason
        )
    }

    suspend fun likeComment(commentId: String, mangaId: String): com.exapps.mangaworld.domain.model.VoteOutcome {
        return voteOnContent(targetType = "comment", mangaId = mangaId, targetId = commentId, vote = 1)
    }

    suspend fun dislikeComment(commentId: String, mangaId: String): com.exapps.mangaworld.domain.model.VoteOutcome {
        return voteOnContent(targetType = "comment", mangaId = mangaId, targetId = commentId, vote = -1)
    }

    suspend fun likeReview(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome {
        return voteOnContent(targetType = "review", mangaId = mangaId, targetId = reviewId, vote = 1)
    }

    suspend fun dislikeReview(mangaId: String, reviewId: String): com.exapps.mangaworld.domain.model.VoteOutcome {
        return voteOnContent(targetType = "review", mangaId = mangaId, targetId = reviewId, vote = -1)
    }

    suspend fun setReaderPresence(mangaId: String, chapterUrl: String, active: Boolean) {
        nonCancellableTimed {
        val profile = requireNamedProfile()
        val memberDoc = firestore.collection("community_presence").document(threadId(mangaId, chapterUrl))
            .collection("members").document(profile.uid)
        if (active) {
            memberDoc.set(
                mapOf(
                    "uid" to profile.uid,
                    "username" to profile.username,
                    "updatedAt" to System.currentTimeMillis()
                )
            ).await()
        } else {
            memberDoc.delete().await()
        }
        }
    }

    suspend fun markNotificationRead(notificationId: String) {
        nonCancellableTimed {
        val uid = sessionManager.currentUserId() ?: return@nonCancellableTimed
        firestore.collection("users").document(uid)
            .collection("notifications").document(notificationId)
            .update("read", true)
            .await()
        }
    }

    suspend fun markNotificationsRead(ids: List<String>) {
        nonCancellableTimed {
        val uid = sessionManager.currentUserId() ?: return@nonCancellableTimed
        // WriteBatch chunks — one round-trip per 400 instead of one per item.
        ids.chunked(400).forEach { chunk ->
            val batch = firestore.batch()
            chunk.forEach { id ->
                batch.update(
                    firestore.collection("users").document(uid)
                        .collection("notifications").document(id),
                    mapOf("read" to true)
                )
            }
            batch.commit().await()
        }
        }
    }

    suspend fun followUser(targetUid: String) {
        val uid = sessionManager.currentUserId() ?: return
        require(uid != targetUid) { context.getString(R.string.community_error_self_follow) }
        // Named users only (RA-2): the rules reject anonymous relationship
        // writes; fail here with a sign-in message instead of a bare denial.
        if (sessionManager.currentUser()?.isAnonymous != false) {
            error(context.getString(R.string.community_error_sign_in))
        }
        val myProfile = getCurrentProfile()
        val targetProfile = getCurrentProfileForUid(targetUid)
        val followedAt = System.currentTimeMillis()
        val data1 = hashMapOf<String, Any?>(
            "uid" to targetUid, "username" to (targetProfile?.username ?: ""), "followedAt" to followedAt
        )
        val data2 = hashMapOf<String, Any?>(
            "uid" to uid, "username" to (myProfile?.username ?: ""), "followedAt" to followedAt
        )
        firestore.runBatch { batch ->
            batch.set(firestore.collection("relationships").document(uid).collection("following").document(targetUid), data1)
            batch.set(firestore.collection("relationships").document(targetUid).collection("followers").document(uid), data2)
        }.await()
        // FOLLOW notification is fanned out server-side (Admin SDK bypasses the
        // owner-only users/{uid}/notifications rule). Best-effort.
        notifyFollow(targetUid)
    }

    suspend fun unfollowUser(targetUid: String) {
        val uid = sessionManager.currentUserId() ?: return
        if (sessionManager.currentUser()?.isAnonymous != false) {
            error(context.getString(R.string.community_error_sign_in))
        }
        firestore.runBatch { batch ->
            batch.delete(firestore.collection("relationships").document(uid).collection("following").document(targetUid))
            batch.delete(firestore.collection("relationships").document(targetUid).collection("followers").document(uid))
        }.await()
    }

    suspend fun blockUser(uid: String) {
        settingsRepository.addMutedUser(uid)
    }

    suspend fun unblockUser(uid: String) {
        settingsRepository.removeMutedUser(uid)
    }
}
