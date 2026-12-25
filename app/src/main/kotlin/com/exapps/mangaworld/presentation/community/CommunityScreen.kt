package com.exapps.mangaworld.presentation.community

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.exapps.mangaworld.R
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.model.MangaReview
import com.exapps.mangaworld.presentation.components.AppTabs
import com.exapps.mangaworld.presentation.components.GlassCard
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors

import kotlinx.coroutines.launch

enum class CommunityTab { COMMENTS, REVIEWS }

sealed interface CommunityTarget {
    val authorUid: String
    val previewText: String

    data class Comment(val value: CommunityComment) : CommunityTarget {
        override val authorUid: String = value.authorUid
        override val previewText: String = value.text
    }

    data class Review(val value: MangaReview) : CommunityTarget {
        override val authorUid: String = value.authorUid
        override val previewText: String = value.title.ifBlank { value.body }
    }
}

@Immutable
data class CommunityUiState(
    val title: String = "",
    val comments: List<CommunityComment> = emptyList(),
    val reviews: List<MangaReview> = emptyList(),
    val profile: CommunityProfile? = null,
    val appSettings: AppSettings = AppSettings(),
    val tab: CommunityTab = CommunityTab.COMMENTS,
    val chapterMode: Boolean = false,
    val focusCommentId: String? = null,
    val error: String? = null,
    /** Wave 2: true until the first combined emission settles — renders an honest loading state instead of fake-empty lists. */
    val isLoading: Boolean = false,
    /** A comment send is in flight — composer locks + shows progress. */
    val isSending: Boolean = false,
    /** Last successful comment send (ms epoch) — composer clears on change. */
    val lastCommentSentAt: Long? = null,
    /** This client's vote per target id (1 / -1) — drives button highlight. */
    val myVotes: Map<String, Int> = emptyMap(),
    /** Targets with a vote request in flight — their buttons lock. */
    val votesInFlight: Set<String> = emptySet()
)

/** Local overlay of a mutation until the authoritative Firestore snapshot lands (v8 #6). */
@Immutable
data class PendingEdit(val text: String, val spoiler: Boolean, val at: Long)

/**
 * Optimistic vote overlay until the authoritative snapshot lands (Issue 2).
 * Client mirror of the server toggle (`vote-transition.ts`): repeat retracts,
 * opposite switches, fresh adds. Counts render as server + delta so later
 * snapshot movement (other voters) stays correct under the overlay; the echo
 * evicts once the snapshot carries the expected counts or the TTL lapses.
 */
@Immutable
internal data class VoteEcho(
    val targetId: String,
    /** 1 / -1 / null(retracted). Drives the button highlight. */
    val myVote: Int?,
    val baseLikes: Int,
    val baseDislikes: Int,
    val expectedLikes: Int,
    val expectedDislikes: Int,
    val at: Long
) {
    val dLikes: Int get() = expectedLikes - baseLikes
    val dDislikes: Int get() = expectedDislikes - baseDislikes
}

/** Vote tap debounce + post-vote snapshot-confirm windows. */
internal const val VOTE_TAP_DEBOUNCE_MS = 300L
internal const val VOTE_CONFIRM_DELAY_MS = 2_000L

/**
 * Pure client-side vote transition. [baseLikes]/[baseDislikes] must come from
 * the chained echo when one exists, else the server snapshot — never a stale
 * mix, or chained taps drift off by one.
 */
internal fun computeVoteEcho(
    targetId: String,
    tappedVote: Int,
    previousMyVote: Int?,
    baseLikes: Int,
    baseDislikes: Int,
    at: Long = System.currentTimeMillis()
): VoteEcho {
    require(tappedVote == 1 || tappedVote == -1)
    if (previousMyVote == tappedVote) {
        return if (tappedVote == 1) {
            VoteEcho(targetId, null, baseLikes, baseDislikes, maxOf(0, baseLikes - 1), baseDislikes, at)
        } else {
            VoteEcho(targetId, null, baseLikes, baseDislikes, baseLikes, maxOf(0, baseDislikes - 1), at)
        }
    }
    var likes = baseLikes
    var dislikes = baseDislikes
    if (previousMyVote == 1) likes = maxOf(0, likes - 1)
    if (previousMyVote == -1) dislikes = maxOf(0, dislikes - 1)
    if (tappedVote == 1) likes += 1 else dislikes += 1
    return VoteEcho(targetId, tappedVote, baseLikes, baseDislikes, likes, dislikes, at)
}

@Immutable
data class PendingReviewEdit(val title: String, val body: String, val rating: Int, val at: Long)

@Composable
fun CommunityScreen(
    isSignedIn: Boolean,
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenProfile: (String) -> Unit,
    onOpenReplies: (rootId: String, reviewId: String?, chapterUrl: String?) -> Unit,
    viewModel: CommunityViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val expandedSpoilers = remember { mutableStateListOf<String>() }
    // Survive config-change/process-death so half-written comments aren't lost.
    var commentText by rememberSaveable { mutableStateOf("") }
    var spoiler by rememberSaveable { mutableStateOf(false) }
    var commentEditor by remember { mutableStateOf<CommunityComment?>(null) }
    var reviewEditor by remember { mutableStateOf<MangaReview?>(null) }
    var showReviewEditor by rememberSaveable { mutableStateOf(false) }
    var reportTarget by remember { mutableStateOf<CommunityTarget?>(null) }
    var deleteTarget by remember { mutableStateOf<CommunityTarget?>(null) }

    // Gate interaction callbacks for guests: rules would reject the writes, so
    // guests get a sign-in prompt snackbar instead of silent no-ops (A-18).
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val guestPrompt = stringResource(R.string.community_error_sign_in)
    fun promptGuest() { scope.launch { snackbar.showSnackbar(guestPrompt) } }
    val gatedLike: (String) -> Unit = { id -> if (isSignedIn) viewModel.likeComment(id) else promptGuest() }
    val gatedDislike: (String) -> Unit = { id -> if (isSignedIn) viewModel.dislikeComment(id) else promptGuest() }
    val gatedMute: (String) -> Unit = { uid -> if (isSignedIn) viewModel.muteUser(uid) else promptGuest() }
    val gatedLikeReview: (MangaReview) -> Unit = { review -> if (isSignedIn) viewModel.likeReview(review) else promptGuest() }
    val gatedDislikeReview: (MangaReview) -> Unit = { review -> if (isSignedIn) viewModel.dislikeReview(review) else promptGuest() }
    val gatedReport: (CommunityTarget) -> Unit = { target ->
        if (isSignedIn) reportTarget = target else promptGuest()
    }
    val unknownUserPrompt = stringResource(R.string.community_mention_unknown)
    val gatedMention: (String) -> Unit = { name ->
        if (isSignedIn) {
            scope.launch {
                val uid = viewModel.resolveMention(name)
                if (uid != null) onOpenProfile(uid)
                else snackbar.showSnackbar(unknownUserPrompt)
            }
        } else promptGuest()
    }

    // Scroll once to the focused comment; later like/vote mutations must not
    // yank scroll position back (S-review).
    var hasScrolledToFocus by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(state.comments, state.focusCommentId) {
        val target = state.focusCommentId ?: return@LaunchedEffect
        if (hasScrolledToFocus) return@LaunchedEffect
        val index = state.comments.indexOfFirst { it.id == target }
        if (index >= 0) {
            listState.animateScrollToItem(index)
            hasScrolledToFocus = true
        }
    }

    Scaffold(
        containerColor = MangaColors.Background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(state.title, color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                // v8 (#4): the unlabeled chat icon sat in the RTL "top-left" slot and
                // was constantly mistaken for a second comments button. Chat moved to
                // a labeled chip in the tab row below.
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        // consumeWindowInsets+imePadding: Scaffold padding carries no IME inset
        // (edge-to-edge/target 35+), so without this the pinned composer sits
        // under the keyboard — same pattern as ReaderCommentsSheet.
        Column(modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            CommunityTabs(
                selected = state.tab,
                chapterMode = state.chapterMode,
                onTabSelected = viewModel::setTab,
                onOpenChat = onOpenChat
            )
            if (state.isLoading) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.CircularProgressIndicator(color = MangaColors.Cyan)
                }
            } else when (state.tab) {
                CommunityTab.COMMENTS -> CommentsContent(
                    comments = state.comments,
                    listState = listState,
                    currentUserId = state.profile?.uid,
                    spoilerDefault = state.appSettings.spoilerCollapseDefault,
                    expandedSpoilers = expandedSpoilers,
                    myVotes = state.myVotes,
                    votesInFlight = state.votesInFlight,
                    onProfileClick = onOpenProfile,
                    onOpenReplies = { comment -> onOpenReplies(comment.id, null, comment.chapterUrl) },
                    onEdit = { commentEditor = it },
                    onDelete = { deleteTarget = CommunityTarget.Comment(it) },
                    onReport = { gatedReport(CommunityTarget.Comment(it)) },
                    onMute = gatedMute,
                    onLike = gatedLike,
                    onDislike = gatedDislike,
                    onMentionClick = gatedMention
                )

                CommunityTab.REVIEWS -> ReviewsContent(
                    reviews = state.reviews,
                    currentUserId = state.profile?.uid,
                    myVotes = state.myVotes,
                    votesInFlight = state.votesInFlight,                    onAddReview = if (isSignedIn) {
                        {
                        reviewEditor = null
                        showReviewEditor = true
                        }
                    } else {
                        // A-18: guests get the sign-in prompt instead of a
                        // missing affordance.
                        { promptGuest() }
                    },
                    onProfileClick = onOpenProfile,
                    onOpenReplies = { review -> onOpenReplies(review.id, review.id, null) },
                    onEdit = {
                        reviewEditor = it
                        showReviewEditor = true
                    },
                    onDelete = { deleteTarget = CommunityTarget.Review(it) },
                    onReport = { gatedReport(CommunityTarget.Review(it)) },
                    onMute = gatedMute,
                    onLike = gatedLikeReview,
                    onDislike = gatedDislikeReview,
                    onMentionClick = gatedMention
                )
            }
            if (state.tab == CommunityTab.COMMENTS && isSignedIn) {
                // Clear-on-success: the draft survives until the write lands,
                // so a failure keeps the text for retry instead of eating it.
                androidx.compose.runtime.LaunchedEffect(state.lastCommentSentAt) {
                    if (state.lastCommentSentAt != null) {
                        commentText = ""
                        spoiler = false
                    }
                }
                CommunityComposer(
                    value = commentText,
                    spoiler = spoiler,
                    placeholder = stringResource(R.string.community_add_comment),
                    onValueChange = { commentText = it },
                    onSpoilerChange = { spoiler = it },
                    onSend = { viewModel.postComment(commentText.trim(), spoiler) },
                    sending = state.isSending
                )
            } else if (state.tab == CommunityTab.COMMENTS) {
                // A-18: guests see why there is no composer (chat parity).
                Text(
                    stringResource(R.string.reader_sign_in_to_participate),
                    color = MangaColors.Muted,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.lg)
                )
            }
            state.error?.let { message ->
                // Prominent action banner — the old bottom-aligned caption was
                // invisible in practice, which read as "nothing happened" (v8 #6).
                GlassCard(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.md),
                    glowColors = listOf(MangaColors.Error, MangaColors.Error),
                    glowIntensity = 0.5f
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Close, null, tint = MangaColors.Error, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            message,
                            color = semanticColors().statusError,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = viewModel::dismissError) {
                            Text(stringResource(R.string.dismiss), color = MangaColors.MutedLight)
                        }
                    }
                }
            }
        }
    }

    commentEditor?.let { comment ->
        CommentEditorDialog(
            initialText = comment.text,
            initialSpoiler = comment.spoiler,
            onDismiss = { commentEditor = null },
            onSave = { text, isSpoiler ->
                viewModel.updateComment(comment, text, isSpoiler)
                commentEditor = null
            }
        )
    }
    if (showReviewEditor) {
        ReviewEditorDialog(
            existing = reviewEditor,
            onDismiss = { showReviewEditor = false },
            onSave = { rating, title, body ->
                viewModel.upsertReview(rating, title, body)
                showReviewEditor = false
            }
        )
    }
    reportTarget?.let { target ->
        ReportContentDialog(
            target = target,
            onDismiss = { reportTarget = null },
            onReport = { reason ->
                viewModel.report(target, reason)
                reportTarget = null
            }
        )
    }
    deleteTarget?.let { target ->
        DeleteContentDialog(
            target = target,
            onDismiss = { deleteTarget = null },
            onDelete = {
                when (target) {
                    is CommunityTarget.Comment -> viewModel.deleteComment(target.value)
                    is CommunityTarget.Review -> viewModel.deleteReview(target.value)
                }
                deleteTarget = null
            }
        )
    }
}

@Composable
private fun CommunityTabs(
    selected: CommunityTab,
    chapterMode: Boolean,
    onTabSelected: (CommunityTab) -> Unit,
    onOpenChat: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.md),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // A11Y-06: real tab semantics (selectableGroup + Role.Tab) come from
        // AppTabs, mirroring the Library tabs. The chat chip below is
        // navigation, not a tab, so it stays outside the selectable group.
        AppTabs(
            labels = buildList {
                add(stringResource(R.string.comments))
                if (!chapterMode) add(stringResource(R.string.community_reviews))
            },
            selectedIndex = if (selected == CommunityTab.COMMENTS) 0 else 1,
            onSelect = { onTabSelected(if (it == 0) CommunityTab.COMMENTS else CommunityTab.REVIEWS) },
            modifier = Modifier.weight(1f)
        )
        // Labeled chat entry — text label prevents the old "duplicate comments
        // button" confusion (v8 #4). Same pill container as the AppTabs
        // siblings (12dp radius, SurfaceContainer, neutral unselected colours,
        // 48dp min height) so the row reads as one system; it is navigation,
        // not a tab, so it keeps Role.Button outside the selectable group.
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MangaColors.SurfaceContainer)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.live_chat), onClick = onOpenChat)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Chat, null, tint = MangaColors.MutedLight, modifier = Modifier.size(16.dp))
                Text(
                    stringResource(R.string.live_chat),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MangaColors.MutedLight
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CommentsContent(
    comments: List<CommunityComment>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    currentUserId: String?,
    spoilerDefault: Boolean,
    expandedSpoilers: MutableList<String>,
    myVotes: Map<String, Int> = emptyMap(),
    votesInFlight: Set<String> = emptySet(),
    onProfileClick: (String) -> Unit,
    onOpenReplies: (CommunityComment) -> Unit,
    onEdit: (CommunityComment) -> Unit,
    onDelete: (CommunityComment) -> Unit,
    onReport: (CommunityComment) -> Unit,
    onMute: (String) -> Unit,
    onLike: (String) -> Unit,
    onDislike: (String) -> Unit,
    onMentionClick: ((String) -> Unit)? = null
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (comments.isEmpty()) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.community_no_comments), color = MangaColors.Muted)
                }
            }
        }
        items(comments, key = CommunityComment::id) { comment ->
            CommunityCommentCard(
                comment = comment,
                isAuthor = currentUserId == comment.authorUid,
                spoilerDefault = spoilerDefault,
                isSpoilerRevealed = comment.id in expandedSpoilers,
                onRevealSpoiler = { expandedSpoilers += comment.id },
                onOpenReplies = { onOpenReplies(comment) },
                onEdit = { onEdit(comment) },
                onDelete = { onDelete(comment) },
                onReport = { onReport(comment) },
                onMute = { onMute(comment.authorUid) },
                onProfileClick = { onProfileClick(comment.authorUid) },
                onLike = { onLike(comment.id) },
                onDislike = { onDislike(comment.id) },
                myVote = myVotes[comment.id],
                votesEnabled = comment.id !in votesInFlight,
                onMentionClick = onMentionClick
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ReviewsContent(
    reviews: List<MangaReview>,
    currentUserId: String?,
    onAddReview: (() -> Unit)?,
    onProfileClick: (String) -> Unit,
    onOpenReplies: (MangaReview) -> Unit,
    onEdit: (MangaReview) -> Unit,
    onDelete: (MangaReview) -> Unit,
    onReport: (MangaReview) -> Unit,
    onMute: (String) -> Unit,
    onLike: (MangaReview) -> Unit,
    onDislike: (MangaReview) -> Unit,
    myVotes: Map<String, Int> = emptyMap(),
    votesInFlight: Set<String> = emptySet(),
    onMentionClick: ((String) -> Unit)? = null
) {
    LazyColumn(
        modifier = Modifier.weight(1f),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        onAddReview?.let { addReview ->
            item {
                Card(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = addReview),
                    shape = RoundedCornerShape(MangaCorner.xxl),
                    colors = CardDefaults.cardColors(containerColor = MangaColors.Cyan.copy(alpha = 0.10f))
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Add, null, tint = MangaColors.Cyan)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.community_add_review),
                            color = MangaColors.Cyan,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
        if (reviews.isEmpty()) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.community_no_reviews), color = MangaColors.Muted)
                }
            }
        }
        items(reviews, key = MangaReview::id) { review ->
            CommunityReviewCard(
                review = review,
                isAuthor = currentUserId == review.authorUid,
                onProfileClick = { onProfileClick(review.authorUid) },
                onOpenReplies = { onOpenReplies(review) },
                onEdit = { onEdit(review) },
                onDelete = { onDelete(review) },
                onReport = { onReport(review) },
                onMute = { onMute(review.authorUid) },
                onLike = { onLike(review) },
                onDislike = { onDislike(review) },
                myVote = myVotes[review.id],
                votesEnabled = review.id !in votesInFlight,
                onMentionClick = onMentionClick
            )
        }
    }
}

internal fun decodeCommunityRouteArgument(rawValue: String?): String? = rawValue
    ?.takeIf { it.isNotBlank() }
    ?.let { encoded -> runCatching { java.net.URLDecoder.decode(encoded, Charsets.UTF_8.name()) }.getOrDefault(encoded) }

@Composable
internal fun CommunityCommentCard(
    comment: CommunityComment,
    isAuthor: Boolean,
    spoilerDefault: Boolean,
    isSpoilerRevealed: Boolean,
    onRevealSpoiler: () -> Unit,
    onOpenReplies: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReport: () -> Unit,
    onMute: () -> Unit,
    onProfileClick: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    myVote: Int? = null,
    votesEnabled: Boolean = true,
    onMentionClick: ((String) -> Unit)? = null
) {
    var showOverflow by remember { mutableStateOf(false) }
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        glowColors = if (isAuthor) MangaColors.GradientPurpleCyan
                     else listOf(MangaColors.OutlineVariant, MangaColors.OutlineVariant),
        glowIntensity = 0.5f
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CommunityAuthorHeader(
                name = comment.authorName,
                badge = comment.authorBadge,
                avatarUrl = comment.authorAvatarUrl,
                isDeleted = comment.isDeleted,
                showOverflow = showOverflow,
                onProfileClick = onProfileClick,
                onOverflowClick = { showOverflow = true },
                onDismissOverflow = { showOverflow = false },
                isAuthor = isAuthor,
                onEdit = onEdit,
                onDelete = onDelete,
                onReport = onReport,
                onMute = onMute
            )
            if (comment.isDeleted) {
                Text(stringResource(R.string.community_deleted_content), color = MangaColors.Muted, style = MaterialTheme.typography.bodyMedium)
            } else if (comment.spoiler && spoilerDefault && !isSpoilerRevealed) {
                OutlinedButton(onClick = onRevealSpoiler, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Visibility, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.community_show_spoiler))
                }
            } else {
                MentionText(
                    text = comment.text,
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    onMentionClick = onMentionClick
                )
            }
            CommunityReactionRow(
                likes = comment.likes,
                dislikes = comment.dislikes,
                replyCount = comment.replyCount,
                myVote = myVote,
                votesEnabled = votesEnabled,
                onLike = onLike,
                onDislike = onDislike,
                onOpenReplies = onOpenReplies
            )
        }
    }
}

@Composable
internal fun CommunityReviewCard(
    review: MangaReview,
    isAuthor: Boolean,
    onProfileClick: () -> Unit,
    onOpenReplies: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReport: () -> Unit,
    onMute: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    myVote: Int? = null,
    votesEnabled: Boolean = true,
    onMentionClick: ((String) -> Unit)? = null
) {
    var showOverflow by remember { mutableStateOf(false) }
    GlassCard(modifier = Modifier.fillMaxWidth(), glowIntensity = 0.5f) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CommunityAuthorHeader(
                name = review.authorName,
                badge = review.authorBadge,
                avatarUrl = review.authorAvatarUrl,
                isDeleted = review.isDeleted,
                showOverflow = showOverflow,
                onProfileClick = onProfileClick,
                onOverflowClick = { showOverflow = true },
                onDismissOverflow = { showOverflow = false },
                isAuthor = isAuthor,
                onEdit = onEdit,
                onDelete = onDelete,
                onReport = onReport,
                onMute = onMute,
                leadingBadge = {
                    Text(
                        stringResource(R.string.community_rating_format, review.rating),
                        color = MangaColors.Yellow,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
            )
            if (review.isDeleted) {
                Text(stringResource(R.string.community_deleted_content), color = MangaColors.Muted, style = MaterialTheme.typography.bodyMedium)
            } else {
                if (review.title.isNotBlank()) {
                    MentionText(
                        review.title,
                        color = MangaColors.OnSurface,
                        fontWeight = FontWeight.SemiBold,
                        onMentionClick = onMentionClick
                    )
                }
                if (review.body.isNotBlank()) {
                    MentionText(
                        review.body,
                        color = MangaColors.OnSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        onMentionClick = onMentionClick
                    )
                }
            }
            CommunityReactionRow(
                likes = review.likes,
                dislikes = review.dislikes,
                replyCount = review.replyCount,
                myVote = myVote,
                votesEnabled = votesEnabled,
                onLike = onLike,
                onDislike = onDislike,
                onOpenReplies = onOpenReplies
            )
        }
    }
}

@Composable
private fun CommunityAuthorHeader(
    name: String,
    badge: String,
    avatarUrl: String?,
    isDeleted: Boolean,
    showOverflow: Boolean,
    onProfileClick: () -> Unit,
    onOverflowClick: () -> Unit,
    onDismissOverflow: () -> Unit,
    isAuthor: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReport: () -> Unit,
    onMute: () -> Unit,
    leadingBadge: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Avatar opens the profile too — previously only the name did.
            Box(modifier = Modifier.clickable(enabled = !isDeleted, onClick = onProfileClick)) {
                CommunityAvatar(name, avatarUrl)
            }
            Column(modifier = Modifier.clickable(enabled = !isDeleted, onClick = onProfileClick)) {
                Text(name, color = MangaColors.OnSurface, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    leadingBadge?.invoke()
                    Text(badge, color = MangaColors.Cyan, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (!isDeleted) {
            Box {
                IconButton(onClick = onOverflowClick, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.options), tint = MangaColors.Muted)
                }
                DropdownMenu(expanded = showOverflow, onDismissRequest = onDismissOverflow) {
                    if (isAuthor) {
                        Text(
                            stringResource(R.string.edit),
                            modifier = Modifier.padding(horizontal = Spacing.xl, vertical = Spacing.lg).clickable {
                                onEdit()
                                onDismissOverflow()
                            }
                        )
                        Text(
                            stringResource(R.string.delete),
                            color = semanticColors().statusError,
                            modifier = Modifier.padding(horizontal = Spacing.xl, vertical = Spacing.lg).clickable {
                                onDelete()
                                onDismissOverflow()
                            }
                        )
                    } else {
                        Text(
                            stringResource(R.string.community_report),
                            color = MangaColors.Yellow,
                            modifier = Modifier.padding(horizontal = Spacing.xl, vertical = Spacing.lg).clickable {
                                onReport()
                                onDismissOverflow()
                            }
                        )
                        Text(
                            stringResource(R.string.community_mute),
                            color = MangaColors.Muted,
                            modifier = Modifier.padding(horizontal = Spacing.xl, vertical = Spacing.lg).clickable {
                                onMute()
                                onDismissOverflow()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommunityAvatar(name: String, avatarUrl: String?) {
    if (!avatarUrl.isNullOrBlank()) {
        AsyncImage(
            model = avatarUrl,
            contentDescription = null,
            modifier = Modifier.size(36.dp).clip(CircleShape)
        )
    } else {
        Box(
            modifier = Modifier.size(36.dp).clip(CircleShape).background(MangaColors.Primary.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Text(name.take(1), color = MangaColors.PrimaryLight, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CommunityReactionRow(
    likes: Int,
    dislikes: Int,
    replyCount: Int,
    myVote: Int? = null,
    votesEnabled: Boolean = true,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    onOpenReplies: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onLike, enabled = votesEnabled, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.ThumbUp, stringResource(R.string.community_like), tint = if (myVote == 1) MangaColors.Cyan else MangaColors.Muted, modifier = Modifier.size(18.dp))
        }
        Text(maxOf(0, likes).toString(), color = if (myVote == 1) MangaColors.Cyan else MangaColors.Muted, style = MaterialTheme.typography.labelSmall)
        IconButton(onClick = onDislike, enabled = votesEnabled, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.ThumbDown, stringResource(R.string.community_dislike), tint = if (myVote == -1) MangaColors.Cyan else MangaColors.Muted, modifier = Modifier.size(18.dp))
        }
        Text(maxOf(0, dislikes).toString(), color = if (myVote == -1) MangaColors.Cyan else MangaColors.Muted, style = MaterialTheme.typography.labelSmall)
        IconButton(onClick = onOpenReplies, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.Forum, stringResource(R.string.community_view_replies), tint = MangaColors.PrimaryLight, modifier = Modifier.size(18.dp))
        }
        if (replyCount > 0) {
            Text(stringResource(R.string.fmt_025, replyCount), color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
internal fun CommunityComposer(
    value: String,
    spoiler: Boolean,
    placeholder: String,
    onValueChange: (String) -> Unit,
    onSpoilerChange: (Boolean) -> Unit,
    onSend: () -> Unit,
    sending: Boolean = false
) {
    Card(
        // imePadding here covers every call site (this screen + Replies):
        // when a parent already consumed the IME insets this adds nothing.
        modifier = Modifier.fillMaxWidth().imePadding().padding(horizontal = Spacing.xl, vertical = Spacing.md),
        shape = RoundedCornerShape(MangaCorner.xxl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text(placeholder) },
                shape = RoundedCornerShape(MangaCorner.lg),
                maxLines = 4,
                enabled = !sending
            )
            IconButton(onClick = { onSpoilerChange(!spoiler) }, modifier = Modifier.size(48.dp), enabled = !sending) {
                Icon(
                    if (spoiler) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                    stringResource(R.string.community_spoiler),
                    tint = if (spoiler) MangaColors.Yellow else MangaColors.Muted
                )
            }
            if (sending) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(48.dp).padding(Spacing.lg),
                    color = MangaColors.Cyan,
                    strokeWidth = 3.dp
                )
            } else {
                IconButton(onClick = onSend, enabled = value.isNotBlank(), modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.Send, stringResource(R.string.community_send), tint = MangaColors.Cyan)
                }
            }
        }
    }
}

@Composable
internal fun CommentEditorDialog(
    initialText: String,
    initialSpoiler: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, Boolean) -> Unit
) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    var spoiler by remember(initialSpoiler) { mutableStateOf(initialSpoiler) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MangaColors.Surface,
        title = { Text(stringResource(R.string.community_edit_comment), color = MangaColors.OnSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.community_add_comment)) },
                    minLines = 3,
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
                FilterChip(
                    selected = spoiler,
                    onClick = { spoiler = !spoiler },
                    label = { Text(stringResource(R.string.community_spoiler)) }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(text.trim(), spoiler) },
                enabled = text.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan)
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
internal fun ReviewEditorDialog(
    existing: MangaReview?,
    onDismiss: () -> Unit,
    onSave: (Int, String, String) -> Unit
) {
    var title by remember(existing?.id) { mutableStateOf(existing?.title.orEmpty()) }
    var body by remember(existing?.id) { mutableStateOf(existing?.body.orEmpty()) }
    var rating by remember(existing?.id) { mutableStateOf(existing?.rating ?: 5) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MangaColors.Surface,
        title = {
            Text(
                stringResource(if (existing == null) R.string.community_add_review else R.string.community_edit_review),
                color = MangaColors.OnSurface
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.community_review_title_hint)) },
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.review_details)) },
                    minLines = 4,
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
                Text(stringResource(R.string.rating), color = MangaColors.OnSurface, style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..5).forEach { star ->
                        FilterChip(
                            selected = rating == star,
                            onClick = { rating = star },
                            label = { Text(star.toString()) },
                            shape = RoundedCornerShape(MangaCorner.md)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(rating, title.trim(), body.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan)
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
internal fun ReportContentDialog(
    target: CommunityTarget,
    onDismiss: () -> Unit,
    onReport: (String) -> Unit
) {
    var reason by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MangaColors.Surface,
        title = { Text(stringResource(R.string.community_report_title), color = MangaColors.OnSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.previewText, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.community_report_reason)) },
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onReport(reason.trim()) },
                enabled = reason.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Error)
            ) { Text(stringResource(R.string.community_send)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
internal fun DeleteContentDialog(
    target: CommunityTarget,
    onDismiss: () -> Unit,
    onDelete: () -> Unit
) {
    val title = when (target) {
        is CommunityTarget.Comment -> stringResource(R.string.community_delete_comment)
        is CommunityTarget.Review -> stringResource(R.string.community_delete_review)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MangaColors.Surface,
        title = { Text(title, color = MangaColors.OnSurface) },
        text = { Text(stringResource(R.string.community_delete_content_confirm), color = MangaColors.OnSurfaceVariant) },
        confirmButton = {
            TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = MangaColors.Error)) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}
