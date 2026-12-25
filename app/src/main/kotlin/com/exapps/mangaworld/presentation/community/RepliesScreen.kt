package com.exapps.mangaworld.presentation.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Reply
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.R
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.CommunityComment
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.model.MangaReview
import com.exapps.mangaworld.presentation.components.GlassCard
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors

import kotlinx.coroutines.launch

@Immutable
data class ReplyRecipient(
    val id: String,
    val authorUid: String,
    val username: String,
    val displayName: String
)

@Immutable
data class RepliesUiState(
    val root: CommunityTarget? = null,
    val replies: List<CommunityComment> = emptyList(),
    val replyTo: ReplyRecipient? = null,
    val profile: CommunityProfile? = null,
    val appSettings: AppSettings = AppSettings(),
    val error: String? = null,
    /** A reply send is in flight — composer locks + shows progress. */
    val isSending: Boolean = false,
    /** Last successful reply send (ms epoch) — composer clears on change. */
    val lastReplySentAt: Long? = null,
    /** This client's vote per target id (1 / -1) — drives button highlight. */
    val myVotes: Map<String, Int> = emptyMap(),
    /** Targets with a vote request in flight — their buttons lock. */
    val votesInFlight: Set<String> = emptySet()
)

/** Local overlay of a reply/edit until the authoritative snapshot lands (v8 #6). */
@Immutable
data class PendingReplyEdit(val text: String, val spoiler: Boolean, val at: Long)

/** Optimistic overlay for an edited root REVIEW (same bug class as comments). */
@Immutable
data class PendingRootReviewEdit(val title: String, val body: String, val rating: Int, val at: Long)

@Composable
fun CommunityRepliesScreen(
    isSignedIn: Boolean,
    onBack: () -> Unit,
    onOpenProfile: (String) -> Unit,
    viewModel: RepliesViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val expandedSpoilers = remember { mutableStateListOf<String>() }
    var replyText by rememberSaveable { mutableStateOf("") }
    var spoiler by rememberSaveable { mutableStateOf(false) }
    // Clear-on-success: the draft survives until the write lands.
    androidx.compose.runtime.LaunchedEffect(state.lastReplySentAt) {
        if (state.lastReplySentAt != null) {
            replyText = ""
            spoiler = false
        }
    }
    var commentEditor by remember { mutableStateOf<CommunityComment?>(null) }
    var reviewEditor by remember { mutableStateOf<MangaReview?>(null) }
    var reportTarget by remember { mutableStateOf<CommunityTarget?>(null) }
    var deleteTarget by remember { mutableStateOf<CommunityTarget?>(null) }

    // Guest gating: rules would reject these writes — guests get a sign-in
    // prompt snackbar instead of silent no-ops (A-18).
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val guestPrompt = stringResource(R.string.community_error_sign_in)
    fun promptGuest() { scope.launch { snackbar.showSnackbar(guestPrompt) } }
    val gatedLike: (String) -> Unit = { id -> if (isSignedIn) viewModel.likeComment(id) else promptGuest() }
    val gatedDislike: (String) -> Unit = { id -> if (isSignedIn) viewModel.dislikeComment(id) else promptGuest() }
    val gatedMute: (String) -> Unit = { uid -> if (isSignedIn) viewModel.muteUser(uid) else promptGuest() }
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
    val gatedLikeReview: (MangaReview) -> Unit = { review -> if (isSignedIn) viewModel.likeReview(review) else promptGuest() }
    val gatedDislikeReview: (MangaReview) -> Unit = { review -> if (isSignedIn) viewModel.dislikeReview(review) else promptGuest() }

    Scaffold(
        containerColor = MangaColors.Background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.community_replies), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        // Same IME pattern as CommunityScreen: Scaffold padding carries no
        // IME inset under edge-to-edge, so consume it once and lift the
        // pinned composer (via the shared CommunityComposer) above Gboard.
        Column(modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                state.root?.let { root ->
                    item("thread_root") {
                        when (root) {
                            is CommunityTarget.Comment -> CommunityCommentCard(
                                comment = root.value,
                                isAuthor = state.profile?.uid == root.value.authorUid,
                                spoilerDefault = state.appSettings.spoilerCollapseDefault,
                                isSpoilerRevealed = root.value.id in expandedSpoilers,
                                onRevealSpoiler = { expandedSpoilers += root.value.id },
                                onOpenReplies = { viewModel.selectReplyTarget() },
                                onEdit = { commentEditor = root.value },
                                onDelete = { deleteTarget = root },
                                onReport = { gatedReport(root) },
                                onMute = { gatedMute(root.value.authorUid) },
                                onProfileClick = { onOpenProfile(root.value.authorUid) },
                                onLike = { gatedLike(root.value.id) },
                                onDislike = { gatedDislike(root.value.id) },
                                myVote = state.myVotes[root.value.id],
                                votesEnabled = root.value.id !in state.votesInFlight,
                                onMentionClick = gatedMention
                            )

                            is CommunityTarget.Review -> CommunityReviewCard(
                                review = root.value,
                                isAuthor = state.profile?.uid == root.value.authorUid,
                                onProfileClick = { onOpenProfile(root.value.authorUid) },
                                onOpenReplies = { viewModel.selectReplyTarget() },
                                onEdit = { reviewEditor = root.value },
                                onDelete = { deleteTarget = root },
                                onReport = { gatedReport(root) },
                                onMute = { gatedMute(root.value.authorUid) },
                                onLike = { gatedLikeReview(root.value) },
                                onDislike = { gatedDislikeReview(root.value) },
                                myVote = state.myVotes[root.value.id],
                                votesEnabled = root.value.id !in state.votesInFlight,
                                onMentionClick = gatedMention
                            )
                        }
                    }
                }
                item("replies_header") {
                    Text(
                        stringResource(R.string.community_replies),
                        color = MangaColors.PrimaryLight,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = Spacing.md)
                    )
                }
                if (state.replies.isEmpty()) {
                    item("empty_replies") {
                        Box(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.huge), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.community_no_replies), color = MangaColors.Muted)
                        }
                    }
                }
                items(state.replies, key = CommunityComment::id) { reply ->
                    CommunityCommentCard(
                        comment = reply,
                        isAuthor = state.profile?.uid == reply.authorUid,
                        spoilerDefault = state.appSettings.spoilerCollapseDefault,
                        isSpoilerRevealed = reply.id in expandedSpoilers,
                        onRevealSpoiler = { expandedSpoilers += reply.id },
                        // The same comments icon retargets the flat composer instead of creating a nested reply.
                        onOpenReplies = { viewModel.selectReplyTarget() },
                        onEdit = { commentEditor = reply },
                        onDelete = { deleteTarget = CommunityTarget.Comment(reply) },
                        onReport = { gatedReport(CommunityTarget.Comment(reply)) },
                        onMute = { gatedMute(reply.authorUid) },
                        onProfileClick = { onOpenProfile(reply.authorUid) },
                        onLike = { gatedLike(reply.id) },
                        onDislike = { gatedDislike(reply.id) },
                        myVote = state.myVotes[reply.id],
                        votesEnabled = reply.id !in state.votesInFlight,
                        onMentionClick = gatedMention
                    )
                }
            }
            if (isSignedIn) {
                state.replyTo?.let { recipient ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl),
                        shape = RoundedCornerShape(MangaCorner.xl),
                        colors = CardDefaults.cardColors(containerColor = MangaColors.Cyan.copy(alpha = 0.10f))
                    ) {
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Reply, null, tint = MangaColors.Cyan)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                stringResource(R.string.community_reply_to, recipient.username.ifBlank { recipient.displayName }),
                                color = MangaColors.Cyan,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { viewModel.selectReplyTarget() }, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = MangaColors.Muted)
                            }
                        }
                    }
                }
                CommunityComposer(
                    value = replyText,
                    spoiler = spoiler,
                    placeholder = stringResource(R.string.community_reply_hint),
                    onValueChange = { replyText = it },
                    onSpoilerChange = { spoiler = it },
                    onSend = { viewModel.postReply(replyText.trim(), spoiler) },
                    sending = state.isSending
                )
            } else {
                // A-18: guests see why there is no composer (chat parity).
                Text(
                    stringResource(R.string.reader_sign_in_to_participate),
                    color = MangaColors.Muted,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.lg)
                )
            }
            state.error?.let { message ->
                // Prominent action banner (v8 #6) — replaces the invisible bottom caption.
                GlassCard(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.md),
                    glowColors = listOf(MangaColors.Error, MangaColors.Error),
                    glowIntensity = 0.5f
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp),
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
    reviewEditor?.let { review ->
        ReviewEditorDialog(
            existing = review,
            onDismiss = { reviewEditor = null },
            onSave = { rating, title, body ->
                viewModel.upsertReview(rating, title, body)
                reviewEditor = null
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

