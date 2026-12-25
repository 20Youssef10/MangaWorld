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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import javax.inject.Inject

/** U-18: NonCancellable writes bounded by a 30s deadline. */
private fun CoroutineScope.launchNonCancellableTimed(block: suspend () -> Unit): Job =
    launch(NonCancellable) { withTimeout(30_000L) { block() } }

@Immutable
private data class PendingUi(
    val commentEchoes: List<CommunityComment> = emptyList(),
    val reviewEchoes: List<MangaReview> = emptyList(),
    val edits: Map<String, PendingEdit> = emptyMap(),
    val reviewEdits: Map<String, PendingReviewEdit> = emptyMap(),
    val sendingComments: Int = 0,
    val lastCommentSentAt: Long? = null,
    /** Optimistic vote overlays by target id (comment or review id). */
    val voteEchoes: Map<String, VoteEcho> = emptyMap(),
    /** This client's vote by target id (1 / -1); absent = none. Survives snapshots. */
    val myVotes: Map<String, Int> = emptyMap(),
    /** Targets with a vote request in flight — buttons lock (rec-3). */
    val voteInFlight: Set<String> = emptySet(),
    /** Last accepted tap per target (ms epoch) — 300ms accidental-double-tap guard. */
    val lastVoteTapMs: Map<String, Long> = emptyMap()
)

@Immutable
private data class UiBits(
    val tab: CommunityTab,
    val error: String?,
    val title: String,
    val pending: PendingUi
)

private data class CommunityData(
    val comments: List<CommunityComment>,
    val reviews: List<MangaReview>,
    val profile: CommunityProfile?,
    val settings: AppSettings
)

@HiltViewModel
class CommunityViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val communityRepository: CommunityRepository,
    private val settingsRepository: SettingsRepository,
    private val mangaCacheDao: com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
) : ViewModel() {
    // U-36: null-safe defaulting — a missing nav arg (process-death restore
    // races) must degrade to an empty id handled by the flows' catch blocks,
    // not crash the VM construction with IllegalStateException.
    private val mangaId: String = savedStateHandle["mangaId"] ?: ""
    private val slug: String = savedStateHandle["slug"] ?: ""
    private val sourceId: String = savedStateHandle["sourceId"] ?: ""
    private val chapterUrl: String? = decodeCommunityRouteArgument(savedStateHandle.get<String>("chapterUrl"))
    private val focusCommentId: String? = savedStateHandle.get<String>("commentId")?.takeIf { it.isNotBlank() }

    private val tab = MutableStateFlow(if (chapterUrl == null) CommunityTab.REVIEWS else CommunityTab.COMMENTS)
    private val error = MutableStateFlow<String?>(null)
    private val pending = MutableStateFlow(PendingUi())
    // Freeze guard: every upstream below is failure-isolated. A throwing or
    // never-emitting source used to kill/starve the combine, leaving the
    // screen on its initial state forever — bare community_title, dead tabs,
    // empty lists. Now each source falls back and the error banner explains.
    private val mangaTitle = flow {
        emit(suspendRunCatching { mangaCacheDao.get(mangaId)?.title ?: slug }.getOrDefault(slug))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, slug)
    private val commentsFlow: Flow<List<CommunityComment>> = (if (chapterUrl == null) {
        communityRepository.observeMangaComments(mangaId)
    } else {
        communityRepository.observeChapterComments(mangaId, chapterUrl)
    }).catch {
        error.value = context.getString(R.string.community_error_generic_action)
        emit(emptyList())
    }
    private val reviewsFlow: Flow<List<MangaReview>> =
        (if (chapterUrl == null) communityRepository.observeReviews(mangaId) else flowOf(emptyList()))
            .catch {
                error.value = context.getString(R.string.community_error_generic_action)
                emit(emptyList())
            }
    private val profileFlow: Flow<CommunityProfile?> = flow {
        // Wave 2 (H3): emit null FIRST so the 4-way combine unblocks on the
        // first frame instead of starving on this leg (cold restore: session
        // re-establish + Firestore get had no timeout and no rescue). The
        // resolved profile patches in when it lands; composer gating already
        // handles a null profile. 30s matches launchNonCancellableTimed
        // above and FirebaseCommunityRepository's deadline.
        emit(null)
        emit(
            suspendRunCatching {
                withTimeoutOrNull(30_000L) { communityRepository.getCurrentProfile() }
            }.getOrNull()
        )
    }

    val state: StateFlow<CommunityUiState> = combine(
        combine(commentsFlow, reviewsFlow, profileFlow, settingsRepository.getAppSettings()) { comments, reviews, profile, settings ->
            CommunityData(comments, reviews, profile, settings)
        },
        combine(tab, error, mangaTitle, pending) { selectedTab, currentError, title, pd ->
            UiBits(selectedTab, currentError, title, pd)
        }
    ) { data, bits ->
        val mutedUserIds = data.settings.mutedUserIds
        val now = System.currentTimeMillis()
        // Optimistic overlays (v8 #6): echoes vanish once the snapshot carries the
        // real item; pending edits yield as soon as editedAt reflects the change.
        // Vote echoes (Issue 2): counters render as server + delta while the
        // echo is fresh and the snapshot hasn't landed the expected counts.
        val voteEchoes = bits.pending.voteEchoes
        fun applyVoteEcho(id: String, likes: Int, dislikes: Int): Pair<Int, Int> {
            val echo = voteEchoes[id]
                ?.takeIf { now - it.at < ECHO_TTL_MS && (likes != it.expectedLikes || dislikes != it.expectedDislikes) }
                ?: return likes to dislikes
            // Clamped for display; the confirm step recovers raw server counts
            // clamp-aware (a clamped row can't prove anything — it defers to
            // the one-shot fetch instead of misreading the match).
            return maxOf(0, likes + echo.dLikes) to maxOf(0, dislikes + echo.dDislikes)
        }
        val liveComments = data.comments.map { c ->
            val edited = bits.pending.edits[c.id]
                ?.takeIf { (c.editedAt ?: 0L) < it.at - EDIT_LANDED_TOLERANCE_MS }
                ?.let { c.copy(text = it.text, spoiler = it.spoiler) }
                ?: c
            val (likes, dislikes) = applyVoteEcho(c.id, edited.likes, edited.dislikes)
            edited.copy(likes = likes, dislikes = dislikes)
        }
        val echoedComments = bits.pending.commentEchoes.filter { echo ->
            now - echo.createdAt < ECHO_TTL_MS &&
                data.comments.none { it.authorUid == echo.authorUid && it.text == echo.text && !it.isDeleted }
        }
        val editedReviews = data.reviews.map { r ->
            val edited = bits.pending.reviewEdits[r.id]
                ?.takeIf { r.updatedAt < it.at - EDIT_LANDED_TOLERANCE_MS }
                ?.let { r.copy(title = it.title, body = it.body, rating = it.rating) }
                ?: r
            val (likes, dislikes) = applyVoteEcho(r.id, edited.likes, edited.dislikes)
            edited.copy(likes = likes, dislikes = dislikes)
        }
        val echoedReviews = bits.pending.reviewEchoes.filter { echo ->
            now - echo.updatedAt < ECHO_TTL_MS &&
                data.reviews.none { it.authorUid == echo.authorUid && it.title == echo.title && !it.isDeleted }
        }
        // Deduplicate reviews by ID: editedReviews (server + pending edits) takes priority
        // over echoedReviews (optimistic new reviews). This prevents duplicate keys when
        // a review is edited and the optimistic echo still exists locally.
        val allReviews = (editedReviews + echoedReviews)
            .filter { it.authorUid !in mutedUserIds }
            .distinctBy { it.id }
        CommunityUiState(
            title = if (chapterUrl == null) context.getString(R.string.fmt_068, bits.title) else context.getString(R.string.community_discussion),
            // The main screen intentionally contains roots only. Replies belong to their own stack screen.
            comments = (filterMutedComments(liveComments, mutedUserIds) + echoedComments)
                .filter { it.parentId == null && it.reviewId == null },
            reviews = allReviews,
            profile = data.profile,
            appSettings = data.settings,
            tab = bits.tab,
            chapterMode = chapterUrl != null,
            focusCommentId = focusCommentId,
            error = bits.error,
            isLoading = false,
            isSending = bits.pending.sendingComments > 0,
            lastCommentSentAt = bits.pending.lastCommentSentAt,
            myVotes = bits.pending.myVotes,
            votesInFlight = bits.pending.voteInFlight
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        CommunityUiState(
            title = if (chapterUrl == null) context.getString(R.string.community_title) else context.getString(R.string.community_discussion),
            chapterMode = chapterUrl != null,
            // Wave 2: honest loading until the first combine emission settles
            // (was: bare title + fake-empty lists that read as "no comments").
            isLoading = true
        )
    )

    fun setTab(value: CommunityTab) {
        tab.value = value
    }

    /** Resolves an @mention to a uid for profile navigation. Null when unknown/offline. */
    suspend fun resolveMention(username: String): String? =
        suspendRunCatching { communityRepository.getUidForUsername(username) }.getOrNull()

    fun postComment(text: String, spoiler: Boolean) {
        val profile = state.value.profile
        // No silent skip: a missing profile (session still resolving) used to
        // swallow the tap while the composer cleared itself — the "vanished
        // comment" report. Surface it instead.
        if (profile == null || text.isBlank()) {
            if (profile == null) error.value = context.getString(R.string.community_error_sign_in)
            return
        }
        var echo: CommunityComment? = null
        launchCommunityAction(R.string.community_error_post, trackSending = true) {
            echo = CommunityComment(
                id = "pending_${java.util.UUID.randomUUID()}",
                mangaId = mangaId,
                chapterUrl = chapterUrl,
                slug = slug,
                sourceId = sourceId,
                authorUid = profile.uid,
                authorName = profile.displayName.ifBlank { profile.username },
                authorUsername = profile.username,
                authorAvatarUrl = profile.avatarUrl,
                text = text.trim(),
                spoiler = spoiler,
                createdAt = System.currentTimeMillis()
            )
            pending.update { it.copy(commentEchoes = it.commentEchoes + echo!!) }
            try {
                if (chapterUrl == null) {
                    communityRepository.postMangaComment(mangaId, slug, sourceId, text, spoiler)
                } else {
                    communityRepository.postChapterComment(mangaId, slug, sourceId, chapterUrl, text, spoiler)
                }
                // Clear-on-success signal — the composer wipes its draft only
                // once the write actually landed (see LaunchedEffect below).
                pending.update { it.copy(lastCommentSentAt = System.currentTimeMillis()) }
            } catch (t: Throwable) {
                echo?.let { e -> pending.update { it.copy(commentEchoes = it.commentEchoes - e) } }
                throw t
            }
        }
    }

    fun upsertReview(rating: Int, title: String, body: String) {
        val profile = state.value.profile
        // One review per user per manga: an existing (non-deleted) review is
        // EDITED in place (same doc id = uid), never duplicated.
        val existing = state.value.reviews.firstOrNull { it.authorUid == profile?.uid && !it.isDeleted }
        var reviewEcho: MangaReview? = null
        launchCommunityAction(R.string.str_338) {
            if (profile != null) {
                val at = System.currentTimeMillis()
                if (existing != null) {
                    // Edit path: overlay via reviewEdits so the new content
                    // renders IMMEDIATELY. (Echoes are shadowed by distinctBy
                    // and only appear after the snapshot lands — the reported
                    // "edit invisible until tab switch" bug.)
                    pending.update {
                        it.copy(
                            reviewEdits = it.reviewEdits + (existing.id to PendingReviewEdit(title.trim(), body.trim(), rating.coerceIn(1, 5), at))
                        )
                    }
                } else {
                    reviewEcho = MangaReview(
                        id = "pending_review_${java.util.UUID.randomUUID()}",
                        mangaId = mangaId,
                        authorUid = profile.uid,
                        authorName = profile.displayName.ifBlank { profile.username },
                        authorUsername = profile.username,
                        authorAvatarUrl = profile.avatarUrl,
                        rating = rating.coerceIn(1, 5),
                        title = title.trim(),
                        body = body.trim(),
                        updatedAt = at,
                        isDeleted = false
                    )
                    pending.update {
                        it.copy(
                            reviewEchoes = it.reviewEchoes.filterNot { e -> e.authorUid == profile.uid } + reviewEcho!!
                        )
                    }
                }
            }
            try {
                communityRepository.upsertReview(mangaId, slug, sourceId, rating, title, body)
            } catch (t: Throwable) {
                if (existing != null) {
                    pending.update { s -> s.copy(reviewEdits = s.reviewEdits - existing.id) }
                }
                reviewEcho?.let { e -> pending.update { s -> s.copy(reviewEchoes = s.reviewEchoes - e) } }
                throw t
            }
        }
    }

    fun updateComment(comment: CommunityComment, text: String, spoiler: Boolean) =
        launchCommunityAction(R.string.community_error_post) {
            val at = System.currentTimeMillis()
            pending.update { it.copy(edits = it.edits + (comment.id to PendingEdit(text.trim(), spoiler, at))) }
            try {
                communityRepository.updateComment(comment, text, spoiler)
            } catch (t: Throwable) {
                pending.update { it.copy(edits = it.edits - comment.id) }
                throw t
            }
        }

    fun deleteComment(comment: CommunityComment) = launchCommunityAction(R.string.community_error_generic_action) {
        communityRepository.deleteComment(comment)
        // Instant local removal; the snapshot confirms either way.
        pending.update { it.copy(commentEchoes = it.commentEchoes.filterNot { e -> e.id == comment.id }) }
    }

    fun deleteReview(review: MangaReview) = launchCommunityAction(R.string.community_error_generic_action) {
        communityRepository.deleteReview(review)
        pending.update { s ->
            s.copy(
                reviewEchoes = s.reviewEchoes.filterNot { e -> e.id == review.id },
                reviewEdits = s.reviewEdits - review.id
            )
        }
    }

    fun report(target: CommunityTarget, reason: String) = launchCommunityAction(R.string.community_error_report) {
        when (target) {
            is CommunityTarget.Comment -> communityRepository.reportComment(target.value, reason)
            is CommunityTarget.Review -> communityRepository.reportReview(target.value, reason)
        }
    }

    fun muteUser(uid: String) = viewModelScope.launch {
        val current = settingsRepository.getAppSettings().first().mutedUserIds
        settingsRepository.setMutedUserIds(current + uid)
    }

    fun likeComment(commentId: String) = castCommentVote(commentId, 1)

    fun dislikeComment(commentId: String) = castCommentVote(commentId, -1)

    fun likeReview(review: MangaReview) = castReviewVote(review, 1)

    fun dislikeReview(review: MangaReview) = castReviewVote(review, -1)

    /**
     * Optimistic vote pipeline (Issue 2): instant echo + highlight on tap,
     * in-flight lock + 300ms dedupe against blind-toggle flip-flop (rec-3),
     * authoritative reconcile on response (rec-2), 2s snapshot-confirm with a
     * targeted one-shot re-fetch for stalled Watch streams (rec-4).
     */
    private fun castCommentVote(commentId: String, tappedVote: Int) {
        val now = System.currentTimeMillis()
        val snapshot = pending.value
        if (commentId in snapshot.voteInFlight) return
        if (now - (snapshot.lastVoteTapMs[commentId] ?: 0L) < VOTE_TAP_DEBOUNCE_MS) return
        val server = state.value.comments.firstOrNull { it.id == commentId } ?: return
        castVote(
            targetId = commentId,
            tappedVote = tappedVote,
            serverCounts = server.likes to server.dislikes,
            priorMyVote = snapshot.myVotes[commentId],
            post = { v ->
                // The screen-level manga id disambiguates legacy duplicate
                // comment ids server-side (VC-5); reviews carry their own.
                if (v == 1) communityRepository.likeComment(commentId, mangaId)
                else communityRepository.dislikeComment(commentId, mangaId)
            },
            serverCountsNow = {
                state.value.comments.firstOrNull { it.id == commentId }?.let { it.likes to it.dislikes }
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
                state.value.reviews.firstOrNull { it.id == review.id }?.let { it.likes to it.dislikes }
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
        launchCommunityAction(R.string.community_error_vote) {
            val outcome = try {
                post(tappedVote)
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                // Failed write must not leave a lying echo/highlight behind.
                pending.update {
                    it.copy(
                        voteEchoes = it.voteEchoes - targetId,
                        myVotes = if (priorMyVote == null) it.myVotes - targetId else it.myVotes + (targetId to priorMyVote),
                        voteInFlight = it.voteInFlight - targetId
                    )
                }
                throw throwable
            }
            // Authoritative reconcile: the response carries the true counts.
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

    /**
     * Belt-and-braces reconcile (rec-4): 2s after the write, the snapshot
     * should carry the expected counts. The displayed counts already include
     * our own overlay, so the raw server position is recovered by subtracting
     * the echo delta — comparing display counts directly would trivially
     * match and wrongly evict every echo (the count would visibly revert).
     * A clamped row (0 with a negative delta) proves nothing either way and
     * defers to the fetch instead of misreading the match.
     * - raw == expected → landed → evict.
     * - raw == base → snapshot stale → one-shot fetch: match extends the
     *   echo (slow Watch), anything else evicts.
     * - otherwise concurrent voters moved the snapshot → rebase the echo so
     *   our delta keeps applying on fresh truth.
     * Every mutation is generation-guarded (echo.at): a newer tap owns the
     * row and this stale check must not touch it. Never throws.
     */
    private suspend fun confirmVoteEcho(
        targetId: String,
        serverCountsNow: () -> Pair<Int, Int>?,
        fetch: suspend () -> Pair<Int, Int>?
    ) {
        kotlinx.coroutines.delay(VOTE_CONFIRM_DELAY_MS)
        val echo = pending.value.voteEchoes[targetId] ?: return
        val dLikes = echo.expectedLikes - echo.baseLikes
        val dDislikes = echo.expectedDislikes - echo.baseDislikes
        val live = serverCountsNow()
        // Clamp fog: a displayed 0 with a negative delta could hide any raw
        // value in [0, -delta] — unreadable, so skip straight to the fetch.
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

    fun dismissError() {
        error.value = null
    }

    private companion object {
        /** Optimistic echo lifetime before the snapshot is assumed authoritative. */
        const val ECHO_TTL_MS = 10_000L
        /** editedAt within this window of the local write counts as "landed". */
        const val EDIT_LANDED_TOLERANCE_MS = 2_000L
    }

    private fun launchCommunityAction(fallbackRes: Int, trackSending: Boolean = false, block: suspend () -> Unit) {
        // NonCancellable: navigation away (or process-lifecycle churn) must
        // not abort an in-flight community write the UI already confirmed.
        // The repository layer is NonCancellable too — this covers the VM
        // overlay bookkeeping around it.
        viewModelScope.launchNonCancellableTimed {
            if (trackSending) pending.update { it.copy(sendingComments = it.sendingComments + 1) }
            try {
                block()
                error.value = null
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                error.value = context.getString(fallbackRes)
            } finally {
                if (trackSending) pending.update { it.copy(sendingComments = (it.sendingComments - 1).coerceAtLeast(0)) }
            }
        }
    }
}
