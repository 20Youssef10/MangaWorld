package com.exapps.mangaworld.presentation.community
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.domain.model.CommunityChatMessage
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.LocalizedText
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import kotlinx.coroutines.launch

@Composable
fun CommunityChatScreen(
    onBack: () -> Unit,
    isSignedIn: Boolean = true,
    onOpenProfile: (String) -> Unit = {},
    viewModel: CommunityChatViewModel = hiltViewModel()
) {
    val signInRequiredMessage = stringResource(R.string.community_error_sign_in)
    val mentionUnknownMessage = stringResource(R.string.community_mention_unknown)
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val lastSentAt by viewModel.lastSentAt.collectAsStateWithLifecycle()
    var message by rememberSaveable { mutableStateOf("") }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Clear-on-success: the draft survives until the write lands.
    LaunchedEffect(lastSentAt) {
        if (lastSentAt != null) message = ""
    }
    LaunchedEffect(error) {
        if (error != null) {
            scope.launch {
                snackbar.showSnackbar(error!!)
                viewModel.dismissError()
            }
        }
    }

    Box(Modifier.fillMaxSize().background(MangaColors.Background)) {
        Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(Spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.accessibility_back), tint = MangaColors.OnSurface) }
            Text(viewModel.title, style = MaterialTheme.typography.titleLarge, color = MangaColors.OnSurface, fontWeight = FontWeight.Bold)
            Spacer(Modifier.padding(0.dp))
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = Spacing.xl), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages, key = { it.id }) { msg ->
                ChatBubble(
                    message = msg,
                    onProfileClick = { onOpenProfile(msg.authorUid) },
                    onMentionClick = { name ->
                        scope.launch {
                            if (!isSignedIn) {
                                snackbar.showSnackbar(signInRequiredMessage)
                            } else {
                                val uid = viewModel.resolveMention(name)
                                if (uid != null) onOpenProfile(uid)
                                else snackbar.showSnackbar(
                                    mentionUnknownMessage
                                )
                            }
                        }
                    }
                )
            }
        }
        // Bottom container lifts above the IME (and clears the nav bar when
        // the keyboard is closed) — no Scaffold here to supply insets.
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (suggestions.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(suggestions) { suggestion ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                message = suggestion
                                viewModel.onSuggestionSelected(suggestion)
                            },
                            label = { Text(suggestion) }
                        )
                    }
                }
            }
            // Guests: composer hidden — RTDB rules would reject the write anyway.
            if (isSignedIn) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = message, onValueChange = { message = it }, modifier = Modifier.weight(1f), label = { Text(stringResource(R.string.type_message)) })
                    IconButton(onClick = { if (message.isNotBlank()) viewModel.send(message) }) {
                        Icon(Icons.Filled.Send, contentDescription = stringResource(R.string.cd_send_message), tint = MangaColors.Cyan)
                    }
                }
            } else {
                Text(
                    stringResource(R.string.reader_sign_in_to_participate),
                    color = MangaColors.Muted,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        }
        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun ChatBubble(
    message: CommunityChatMessage,
    onProfileClick: () -> Unit,
    onMentionClick: ((String) -> Unit)? = null
) {
    Card(colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer), shape = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.xxxl)) {
        Column(Modifier.fillMaxWidth().padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LocalizedText(
                message.authorName,
                color = MangaColors.OnSurface,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable(onClick = onProfileClick)
            )
            Text(message.authorBadge, color = MangaColors.Cyan, style = MaterialTheme.typography.labelSmall)
            MentionText(
                text = message.text,
                color = MangaColors.OnSurfaceVariant,
                onMentionClick = onMentionClick
            )
        }
    }
}
