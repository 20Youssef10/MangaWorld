package com.exapps.mangaworld.presentation.community

import android.content.Context
import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.firebase.filterMutedComments
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.model.CommunityReplyTarget
import com.exapps.mangaworld.domain.model.MangaReview
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import javax.inject.Inject

/** U-18: NonCancellable writes bounded by a 30s deadline. */
private fun CoroutineScope.launchNonCancellableTimed(block: suspend () -> Unit): Job =
    launch(NonCancellable) { withTimeout(30_000L) { block() } }

@Immutable
private data class ReplyPending(
    val echoes: List<CommunityComment> = emptyList(),
    val edits: Map<String, PendingReplyEdit> = emptyMap(),
    val reviewEdits: Map<String, PendingRootReviewEdit> = emptyMap(),
    val sendingReplies: Int = 0,
    val lastReplySentAt: Long? = null,
    /** Optimistic vote overlays by target id (shared semantics with CommunityScreen). */
    val voteEchoes: Map<String, VoteEcho> = emptyMap(),
    /** This client's vote by target id (1 / -1); absent = none. */
    val myVotes: Map<String, Int> = emptyMap(),
    /** Targets with a vote request in flight — buttons lock. */
    val voteInFlight: Set<String> = emptySet(),
    /** Last accepted tap per target (ms epoch) — 300ms double-tap guard. */
    val lastVoteTapMs: Map<String, Long> = emptyMap()
)

private fun CommunityTarget.toRecipient(): ReplyRecipient = when (this) {
    is CommunityTarget.Comment -> value.toRecipient()
    is CommunityTarget.Review -> ReplyRecipient(
        id = value.id,
        authorUid = value.authorUid,
        username = value.authorUsername,
        displayName = value.authorName
    )
}

private fun CommunityComment.toRecipient(): ReplyRecipient = ReplyRecipient(
    id = id,
    authorUid = authorUid,
    username = authorUsername,
    displayName = authorName
)

/**
 * Legacy data may contain recursively-parented comments. The UI flattens that old tree into one
 * dedicated replies feed, while new replies always point directly to the root and remain flat.
 */
private fun flattenLegacyAndFlatReplies(
    comments: List<CommunityComment>,
    rootId: String
): List<CommunityComment> {
    val childrenByParent = comments.groupBy { it.parentId }
    val visited = mutableSetOf<String>()
    val result = mutableListOf<CommunityComment>()

    fun visit(parentId: String) {
        childrenByParent[parentId].orEmpty()
            .sortedBy(CommunityComment::createdAt)
            .forEach { child ->
                if (visited.add(child.id)) {
                    result += child
                    visit(child.id)
                }
            }
    }
    visit(rootId)
    return result
}

@HiltViewModel
class RepliesViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val communityRepository: CommunityRepository,
    private val settingsRepository: SettingsRepository
) : ViewModel() {
    // U-36: null-safe defaulting (see CommunityScreen) — missing nav args
    // degrade via the flows' catch blocks instead of crashing restore.
    private val mangaId: String = savedStateHandle["mangaId"] ?: ""
    private val slug: String = savedStateHandle["slug"] ?: ""
    private val sourceId: String = savedStateHandle["sourceId"] ?: ""
    private val rootId: String = savedStateHandle["rootId"] ?: ""
    private val reviewId: String? = savedStateHandle.get<String>("reviewId")?.takeIf { it.isNotBlank() }
    private val chapterUrl: String? = decodeCommunityRouteArgument(savedStateHandle.get<String>("chapterUrl"))
    private val selectedRecipientId = MutableStateFlow<String?>(null)
    private val error = MutableStateFlow<String?>(null)
    private val pending = MutableStateFlow(ReplyPending())

    private val commentsFlow: Flow<List<CommunityComment>> = (if (chapterUrl == null) {
        communityRepository.observeMangaComments(mangaId)
    } else {
        communityRepository.observeChapterComments(mangaId, chapterUrl)
    }).catch {
        error.value = context.getString(R.string.community_error_generic_action)
        emit(emptyList())
    }
    private val reviewsFlow: Flow<List<MangaReview>> =
        (if (reviewId == null) flowOf(emptyList()) else communityRepository.observeReviews(mangaId))
            .catch {
                error.value = context.getString(R.string.community_error_generic_action)
                emit(emptyList())
            }
    private val profileFlow: Flow<CommunityProfile?> = flow {
        emit(suspendRunCatching { communityRepository.getCurrentProfile() }.getOrNull())
    }

    val state: StateFlow<RepliesUiState> = combine(
        combine(commentsFlow, reviewsFlow, profileFlow, settingsRepository.getAppSettings()) { comments, reviews, profile, settings ->
            ReplyData(comments, reviews, profile, settings)
        },
        combine(selectedRecipientId, error, pending) { selectedId, currentError, pd ->
            ReplyBits(selectedId, currentError, pd)
        }
    ) { data, bits ->
        val now = System.currentTimeMillis()
        // Vote echoes overlay counters as server + delta until the snapshot
        // lands the expected counts (Issue 2). Declared before root so the
        // thread root card gets the same overlay as replies.
        fun applyVoteEcho(id: String, likes: Int, dislikes: Int): Pair<Int, Int> {
            val echo = bits.pending.voteEchoes[id]
                ?.takeIf { now - it.at < ECHO_TTL_MS && (likes != it.expectedLikes || dislikes != it.expectedDislikes) }
                ?: return likes to dislikes
            // Clamped for display (see CommunityScreen): a clamped row can't
            // prove anything in reconcile and defers to the one-shot fetch.
            return maxOf(0, likes + echo.dLikes) to maxOf(0, dislikes + echo.dDislikes)
        }
        val root = if (reviewId == null) {
            data.comments.firstOrNull { it.id == rootId }?.let {
                val (likes, dislikes) = applyVoteEcho(it.id, it.likes, it.dislikes)
                CommunityTarget.Comment(it.copy(likes = likes, dislikes = dislikes))
            }
        } else {
            data.reviews.firstOrNull { it.id == reviewId }?.let { review ->
                // Pending edit overlay: edited content renders immediately
                // instead of waiting for the snapshot round-trip.
                val edited = bits.pending.reviewEdits[review.id]
                    ?.takeIf { review.updatedAt < it.at - EDIT_LANDED_TOLERANCE_MS }
                    ?.let { review.copy(title = it.title, body = it.body, rating = it.rating) }
                    ?: review
                val (likes, dislikes) = applyVoteEcho(edited.id, edited.likes, edited.dislikes)
                CommunityTarget.Review(edited.copy(likes = likes, dislikes = dislikes))
            }
        }
        // Optimistic overlays (v8 #6): apply pending edits, then append echoes that
        // the snapshot has not reflected yet.
        val liveReplies = flattenLegacyAndFlatReplies(
            if (reviewId == null) data.comments
            else data.comments.filter { it.reviewId == reviewId },
            rootId
        ).map { c ->
            val edited = bits.pending.edits[c.id]
                ?.takeIf { (c.editedAt ?: 0L) < it.at - EDIT_LANDED_TOLERANCE_MS }
                ?.let { c.copy(text = it.text, spoiler = it.spoiler) }
                ?: c
            val (likes, dislikes) = applyVoteEcho(c.id, edited.likes, edited.dislikes)
            edited.copy(likes = likes, dislikes = dislikes)
        }
        val echoed = bits.pending.echoes.filter { echo ->
            now - echo.createdAt < ECHO_TTL_MS &&
                liveReplies.none { it.authorUid == echo.authorUid && it.text == echo.text && !it.isDeleted }
        }
        val replies = filterMutedComments(liveReplies + echoed, data.settings.mutedUserIds)
            .sortedBy { it.createdAt }
        val rootRecipient = root?.toRecipient()
        val recipients = listOfNotNull(rootRecipient) + replies.map(CommunityComment::toRecipient)
        RepliesUiState(
            root = root,
            replies = replies,
            replyTo = recipients.firstOrNull { it.id == bits.selectedId } ?: rootRecipient,
            profile = data.profile,
            appSettings = data.settings,
            error = bits.currentError,
            isSending = bits.pending.sendingReplies > 0,
            lastReplySentAt = bits.pending.lastReplySentAt,
            myVotes = bits.pending.myVotes,
            votesInFlight = bits.pending.voteInFlight
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RepliesUiState())

    fun selectReplyTarget() {
        // New replies always default to the root author. Users can explicitly target someone
        // else by typing @username in the composer. (Parameter removed — it was ignored.)
        selectedRecipientId.value = null
    }

    /** Resolves an @mention to a uid for profile navigation. Null when unknown/offline. */
    suspend fun resolveMention(username: String): String? =
        suspendRunCatching { communityRepository.getUidForUsername(username) }.getOrNull()

    fun postReply(text: String, spoiler: Boolean) {
        val rootRecipient = state.value.root?.toRecipient()
        val profile = state.value.profile
        // No silent skip: report exactly why nothing was sent.
        if (rootRecipient == null || profile == null || text.isBlank()) {
            if (profile == null) error.value = context.getString(R.string.community_error_sign_in)
            else if (rootRecipient == null) error.value = context.getString(R.string.community_error_generic_action)
            return
        }
        val mentionsUser = USER_MENTION.containsMatchIn(text)
        val replyTarget = CommunityReplyTarget(
            parentId = rootId.takeIf { reviewId == null },
            reviewId = reviewId,
            replyToUid = rootRecipient.authorUid.takeIf { !mentionsUser },
            replyToUsername = rootRecipient.username.takeIf { !mentionsUser && it.isNotBlank() }
        )
        var echo: CommunityComment? = null
        launchAction(R.string.community_error_post, trackSending = true) {
            echo = CommunityComment(
                id = "pending_${java.util.UUID.randomUUID()}",
                mangaId = mangaId,
                chapterUrl = chapterUrl,
                slug = slug,
                sourceId = sourceId,
                parentId = replyTarget.parentId,
                threadRootId = replyTarget.parentId,
                reviewId = reviewId,
                replyToUid = replyTarget.replyToUid,
                replyToUsername = replyTarget.replyToUsername,
                authorUid = profile.uid,
                authorName = profile.displayName.ifBlank { profile.username },
                authorUsername = profile.username,
                authorAvatarUrl = profile.avatarUrl,
                text = text.trim(),
                spoiler = spoiler,
                createdAt = System.currentTimeMillis()
            )
            pending.update { it.copy(echoes = it.echoes + echo!!) }
            try {
                if (chapterUrl == null) {
                    communityRepository.postMangaComment(mangaId, slug, sourceId, text, spoiler, replyTarget)
                } else {
                    communityRepository.postChapterComment(mangaId, slug, sourceId, chapterUrl, text, spoiler, replyTarget)
                }
                selectedRecipientId.value = null
                pending.update { it.copy(lastReplySentAt = System.currentTimeMillis()) }
            } catch (t: Throwable) {
                echo?.let { e -> pending.update { it.copy(echoes = it.echoes - e) } }
                throw t
            }
        }
    }

    fun updateComment(comment: CommunityComment, text: String, spoiler: Boolean) = launchAction(R.string.community_error_post) {
        val at = System.currentTimeMillis()
        pending.update { it.copy(edits = it.edits + (comment.id to PendingReplyEdit(text.trim(), spoiler, at))) }
        try {
            communityRepository.updateComment(comment, text, spoiler)
        } catch (t: Throwable) {
            pending.update { it.copy(edits = it.edits - comment.id) }
            throw t
        }
    }

    fun deleteComment(comment: CommunityComment) = launchAction(R.string.community_error_generic_action) {
        communityRepository.deleteComment(comment)
        pending.update { it.copy(echoes = it.echoes.filterNot { e -> e.id == comment.id }) }
    }

    fun deleteReview(review: MangaReview) = launchAction(R.string.community_error_generic_action) {
        communityRepository.deleteReview(review)
        pending.update { s -> s.copy(reviewEdits = s.reviewEdits - review.id) }
    }

    fun upsertReview(rating: Int, title: String, body: String) = launchAction(R.string.str_338) {
        // Editing the root review overlays immediately; creates rely on the
        // snapshot (one review per user per manga — doc id = uid server-side).
        if (reviewId != null) {
            val at = System.currentTimeMillis()
            pending.update {
                it.copy(
                    reviewEdits = it.reviewEdits + (reviewId to PendingRootReviewEdit(title.trim(), body.trim(), rating.coerceIn(1, 5), at))
                )
            }
        }
        try {
            communityRepository.upsertReview(mangaId, slug, sourceId, rating, title, body)
        } catch (t: Throwable) {
            if (reviewId != null) {
                pending.update { s -> s.copy(reviewEdits = s.reviewEdits - reviewId) }
            }
            throw t
        }
    }

    fun dismissError() {
        error.value = null
    }

    fun report(target: CommunityTarget, reason: String) = launchAction(R.string.community_error_report) {
        when (target) {
            is CommunityTarget.Comment -> communityRepository.reportComment(target.value, reason)
            is CommunityTarget.Review -> communityRepository.reportReview(target.value, reason)
        }
    }

    fun muteUser(uid: String) = viewModelScope.launch {
        val muted = settingsRepository.getAppSettings().first().mutedUserIds
        settingsRepository.setMutedUserIds(muted + uid)
    }

    fun likeComment(commentId: String) = castCommentVote(commentId, 1)

    fun dislikeComment(commentId: String) = castCommentVote(commentId, -1)

    fun likeReview(review: MangaReview) = castReviewVote(review, 1)

    fun dislikeReview(review: MangaReview) = castReviewVote(review, -1)

    /**
     * Optimistic vote pipeline, mirroring CommunityViewModel (Issue 2):
     * instant echo + highlight, in-flight lock + 300ms dedupe, authoritative
     * reconcile on response, 2s snapshot-confirm with targeted re-fetch.
     */
    private fun castCommentVote(commentId: String, tappedVote: Int) {
        val now = System.currentTimeMillis()
        val snapshot = pending.value
        if (commentId in snapshot.voteInFlight) return
        if (now - (snapshot.lastVoteTapMs[commentId] ?: 0L) < VOTE_TAP_DEBOUNCE_MS) return
        val server = state.value.replies.firstOrNull { it.id == commentId }
            ?: (state.value.root as? CommunityTarget.Comment)?.value?.takeIf { it.id == commentId }
            ?: return
        castVote(
            targetId = commentId,
            tappedVote = tappedVote,
            serverCounts = server.likes to server.dislikes,
            priorMyVote = snapshot.myVotes[commentId],
            post = { v ->
                if (v == 1) communityRepository.likeComment(commentId, mangaId)
                else communityRepository.dislikeComment(commentId, mangaId)
            },
            serverCountsNow = {
                state.value.replies.firstOrNull { it.id == commentId }?.let { it.likes to it.dislikes }
                    ?: (state.value.root as? CommunityTarget.Comment)?.value
                        ?.takeIf { it.id == commentId }?.let { it.likes to it.dislikes }
            },
            fetch = { communityRepository.fetchCommentVote(commentId)?.let { it.likes to it.dislikes } }
        )
    }

    private fun castReviewVote(review: MangaReview, tappedVote: Int) {
        val now = System.currentTimeMillis()
        val snapshot = pending.value
        if (review.id in snapshot.voteInFlight) return
        if (now - (snapshot.lastVoteTapMs[review.id] ?: 0L) < VOTE_TAP_DEBOUNCE_MS) return
        castVote(
            targetId = review.id,
            tappedVote = tappedVote,
            serverCounts = review.likes to review.dislikes,
            priorMyVote = snapshot.myVotes[review.id],
            post = { v -> if (v == 1) communityRepository.likeReview(review.mangaId, review.id) else communityRepository.dislikeReview(review.mangaId, review.id) },
            serverCountsNow = {
                (state.value.root as? CommunityTarget.Review)?.value
                    ?.takeIf { it.id == review.id }?.let { it.likes to it.dislikes }
            },
            fetch = { communityRepository.fetchReviewVote(review.mangaId, review.id)?.let { it.likes to it.dislikes } }
        )
    }

    private fun castVote(
        targetId: String,
        tappedVote: Int,
        serverCounts: Pair<Int, Int>,
        priorMyVote: Int?,
        post: suspend (Int) -> com.exapps.mangaworld.domain.model.VoteOutcome,
        serverCountsNow: () -> Pair<Int, Int>?,
        fetch: suspend () -> Pair<Int, Int>?
    ) {
        val now = System.currentTimeMillis()
        val chained = pending.value.voteEchoes[targetId]
        val echo = computeVoteEcho(
            targetId = targetId,
            tappedVote = tappedVote,
            previousMyVote = chained?.myVote ?: priorMyVote,
            baseLikes = chained?.expectedLikes ?: serverCounts.first,
            baseDislikes = chained?.expectedDislikes ?: serverCounts.second,
            at = now
        )
        pending.update {
            it.copy(
                voteEchoes = it.voteEchoes + (targetId to echo),
                myVotes = if (echo.myVote == null) it.myVotes - targetId else it.myVotes + (targetId to echo.myVote),
                voteInFlight = it.voteInFlight + targetId,
                lastVoteTapMs = it.lastVoteTapMs + (targetId to now)
            )
        }
        launchAction(R.string.community_error_vote) {
            val outcome = try {
                post(tappedVote)
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                pending.update {
                    it.copy(
                        voteEchoes = it.voteEchoes - targetId,
                        myVotes = if (priorMyVote == null) it.myVotes - targetId else it.myVotes + (targetId to priorMyVote),
                        voteInFlight = it.voteInFlight - targetId
                    )
                }
                throw throwable
            }
            pending.update {
                it.copy(
                    voteEchoes = it.voteEchoes + (targetId to echo.copy(
                        myVote = outcome.myVote,
                        expectedLikes = outcome.likes,
                        expectedDislikes = outcome.dislikes,
                        at = System.currentTimeMillis()
                    )),
                    myVotes = if (outcome.myVote == null) it.myVotes - targetId else it.myVotes + (targetId to outcome.myVote),
                    voteInFlight = it.voteInFlight - targetId
                )
            }
            confirmVoteEcho(targetId, serverCountsNow, fetch)
        }
    }

    private suspend fun confirmVoteEcho(
        targetId: String,
        serverCountsNow: () -> Pair<Int, Int>?,
        fetch: suspend () -> Pair<Int, Int>?
    ) {
        kotlinx.coroutines.delay(VOTE_CONFIRM_DELAY_MS)
        val echo = pending.value.voteEchoes[targetId] ?: return
        // Displayed counts already include our own overlay: recover the raw
        // server position by subtracting the echo delta (see CommunityScreen).
        // A clamped row proves nothing and defers to the fetch.
        val dLikes = echo.expectedLikes - echo.baseLikes
        val dDislikes = echo.expectedDislikes - echo.baseDislikes
        val live = serverCountsNow()
        val clamped = live != null &&
            ((live.first == 0 && dLikes < 0) || (live.second == 0 && dDislikes < 0))
        if (live != null && !clamped) {
            val raw = (live.first - dLikes) to (live.second - dDislikes)
            if (raw.first == echo.expectedLikes && raw.second == echo.expectedDislikes) {
                pending.update { cur ->
                    if (cur.voteEchoes[targetId]?.at != echo.at) return@update cur
                    cur.copy(voteEchoes = cur.voteEchoes - targetId)
                }
                return
            }
            if (raw.first != echo.baseLikes || raw.second != echo.baseDislikes) {
                pending.update { cur ->
                    if (cur.voteEchoes[targetId]?.at != echo.at) return@update cur
                    cur.copy(
                        voteEchoes = cur.voteEchoes + (targetId to echo.copy(
                            baseLikes = raw.first,
                            baseDislikes = raw.second,
                            expectedLikes = raw.first + dLikes,
                            expectedDislikes = raw.second + dDislikes,
                            at = System.currentTimeMillis()
                        ))
                    )
                }
                return
            }
        }
        val fresh = suspendRunCatching { fetch() }.getOrNull() ?: return
        pending.update { cur ->
            val current = cur.voteEchoes[targetId]
            if (current?.at != echo.at) return@update cur
            if (fresh.first == current.expectedLikes && fresh.second == current.expectedDislikes) {
                cur.copy(voteEchoes = cur.voteEchoes + (targetId to current.copy(at = System.currentTimeMillis())))
            } else {
                cur.copy(voteEchoes = cur.voteEchoes - targetId)
            }
        }
    }

    private fun launchAction(fallbackRes: Int, trackSending: Boolean = false, block: suspend () -> Unit) {
        // NonCancellable: navigation away must not abort an in-flight write
        // the UI already confirmed.
        viewModelScope.launchNonCancellableTimed {
            if (trackSending) pending.update { it.copy(sendingReplies = it.sendingReplies + 1) }
            try {
                block()
                error.value = null
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                error.value = throwable.message ?: context.getString(fallbackRes)
            } finally {
                if (trackSending) pending.update { it.copy(sendingReplies = (it.sendingReplies - 1).coerceAtLeast(0)) }
            }
        }
    }

    private data class ReplyData(
        val comments: List<CommunityComment>,
        val reviews: List<MangaReview>,
        val profile: CommunityProfile?,
        val settings: AppSettings
    )

    private data class ReplyBits(
        val selectedId: String?,
        val currentError: String?,
        val pending: ReplyPending
    )

    private companion object {
        val USER_MENTION = Regex("@([A-Za-z0-9_]{3,30})")
        const val ECHO_TTL_MS = 10_000L
        const val EDIT_LANDED_TOLERANCE_MS = 2_000L
    }
}
