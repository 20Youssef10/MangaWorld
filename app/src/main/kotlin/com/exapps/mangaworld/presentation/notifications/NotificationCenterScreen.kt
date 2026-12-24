package com.exapps.mangaworld.presentation.notifications

import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.presentation.community.MentionText
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import kotlinx.coroutines.launch

/** Unified notification item — covers both community and local notifications. */
data class UnifiedNotification(
    val id: String,
    val title: String,
    val body: String,
    val type: String,           // "community", "chapter_update", "suggestion", "reminder"
    val mangaId: String? = null,
    /** FOLLOW notifications route to this uid's public profile (mangaId blank). */
    val targetUid: String? = null,
    val read: Boolean = false,
    val timestamp: Long = 0L,
    val icon: String = "notifications"  // icon key for display
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationCenterScreen(
    onBack: () -> Unit,
    onNotificationClick: (UnifiedNotification) -> Unit,
    onOpenProfile: (String) -> Unit = {},
    viewModel: NotificationCenterViewModel = hiltViewModel()
) {
    val items by viewModel.notifications.collectAsStateWithLifecycle()
    val unreadOnly by viewModel.unreadOnly.collectAsStateWithLifecycle()
    val unreadCount by viewModel.unreadCount.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val unknownUserPrompt = stringResource(R.string.community_mention_unknown)
    fun openMention(username: String) {
        scope.launch {
            val uid = viewModel.resolveMention(username)
            if (uid != null) onOpenProfile(uid)
            else snackbar.showSnackbar(unknownUserPrompt)
        }
    }

    Scaffold(
        containerColor = MangaColors.Background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.notification_center), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                actions = {
                    if (unreadCount > 0) {
                        TextButton(onClick = viewModel::markAllRead) {
                            Text(stringResource(R.string.read_all), color = MangaColors.Cyan, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Filter chips
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !unreadOnly,
                    onClick = { if (unreadOnly) viewModel.toggleUnreadOnly() },
                    label = { Text(stringResource(R.string.browse_all)) },
                    shape = RoundedCornerShape(MangaCorner.pill)
                )
                FilterChip(
                    selected = unreadOnly,
                    onClick = { if (!unreadOnly) viewModel.toggleUnreadOnly() },
                    label = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.unread))
                            if (unreadCount > 0) {
                                Spacer(Modifier.width(4.dp))
                                Box(
                                    Modifier.size(18.dp).clip(CircleShape).background(MangaColors.Primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("$unreadCount", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    },
                    shape = RoundedCornerShape(MangaCorner.pill)
                )
            }

            if (items.isEmpty()) {
                // Empty state
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Filled.NotificationsOff,
                            null,
                            modifier = Modifier.size(64.dp),
                            tint = MangaColors.Muted.copy(alpha = 0.4f)
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            if (unreadOnly) stringResource(R.string.no_unread_notifications) else stringResource(R.string.no_notifications),
                            color = MangaColors.Muted,
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(items, key = { it.id }) { item ->
                        NotificationCard(
                            notification = item,
                            onClick = {
                                viewModel.markRead(item.id)
                                onNotificationClick(item)
                            },
                            onMentionClick = { openMention(it) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationCard(
    notification: UnifiedNotification,
    onClick: () -> Unit,
    onMentionClick: ((String) -> Unit)? = null
) {
    val typeIcon = when (notification.type) {
        "reply" -> Icons.Filled.Reply
        "mention" -> Icons.Filled.AlternateEmail
        "reaction" -> Icons.Filled.Star
        "thread" -> Icons.Filled.Forum
        "chat" -> Icons.Filled.Chat
        "follow" -> Icons.Filled.PersonAdd
        "system" -> Icons.Filled.Info
        "chapter_update" -> Icons.Filled.NewReleases
        "suggestion" -> Icons.Filled.AutoAwesome
        "reminder" -> Icons.Filled.Timer
        // v8 (#11): FCM pushes are now logged in the centre.
        "push" -> Icons.Filled.NotificationsActive
        else -> Icons.Filled.Notifications
    }

    val typeColor = when (notification.type) {
        "reply", "mention", "follow", "reaction", "thread", "chat" -> MangaColors.Cyan
        "chapter_update", "suggestion", "push" -> MangaColors.PrimaryLight
        "system", "reminder" -> MangaColors.Muted
        else -> MangaColors.Muted
    }

    val typeLabel = when (notification.type) {
        "reply" -> stringResource(R.string.community_reply)
        "mention" -> stringResource(R.string.notif_type_mention)
        "reaction" -> stringResource(R.string.notif_type_reaction)
        "thread" -> stringResource(R.string.discussion_alt)
        "chat" -> stringResource(R.string.conversation)
        "follow" -> stringResource(R.string.follow)
        "system" -> stringResource(R.string.alert)
        "chapter_update" -> stringResource(R.string.home_latest)
        "suggestion" -> stringResource(R.string.more_suggestions)
        "reminder" -> stringResource(R.string.notif_type_reminder)
        "push" -> stringResource(R.string.push_notification_type)
        else -> stringResource(R.string.notifications)
    }

    // v8 glass: unread entries keep the purple glow accent; read ones go neutral.
    if (notification.read) {
        Card(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
            shape = RoundedCornerShape(MangaCorner.xl),
            colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
        ) {
            NotificationCardRow(notification, typeIcon, typeColor, typeLabel, onMentionClick)
        }
    } else {
        com.exapps.mangaworld.presentation.components.GlassCard(
            modifier = Modifier.fillMaxWidth(),
            glowColors = listOf(MangaColors.PrimaryLight, MangaColors.PrimaryLight),
            glowIntensity = 0.5f
        ) {
            Box(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
                NotificationCardRow(notification, typeIcon, typeColor, typeLabel, onMentionClick)
            }
        }
    }
}

@Composable
private fun NotificationCardRow(
    notification: UnifiedNotification,
    typeIcon: androidx.compose.ui.graphics.vector.ImageVector,
    typeColor: Color,
    typeLabel: String,
    onMentionClick: ((String) -> Unit)? = null
) {
    Row(
        Modifier.padding(14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Type icon
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(typeColor.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(typeIcon, null, tint = typeColor, modifier = Modifier.size(18.dp))
        }

        // Content
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    notification.title,
                    color = MangaColors.OnSurface,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (!notification.read) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(MangaColors.Primary))
                }
            }
            MentionText(
                text = notification.body,
                color = MangaColors.OnSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                onMentionClick = onMentionClick
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.background(typeColor.copy(alpha = 0.1f), RoundedCornerShape(MangaCorner.xs))
                        .padding(horizontal = 6.dp, vertical = Spacing.xs)
                ) {
                    Text(typeLabel, color = typeColor, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp)
                }
            }
        }
    }
}
