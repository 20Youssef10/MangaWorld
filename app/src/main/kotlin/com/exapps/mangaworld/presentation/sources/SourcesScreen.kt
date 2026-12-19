package com.exapps.mangaworld.presentation.sources
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import coil3.compose.AsyncImage
import coil3.imageLoader
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import com.exapps.mangaworld.core.source.plugins.PluginRowState
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceUiEntry
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcesScreen(
    onBack: () -> Unit,
    onSourceClick: (sourceId: String) -> Unit = {},
    viewModel: SourcesViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var selectedSourceId by remember { mutableStateOf<String?>(null) }
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val heldDetails by viewModel.heldDetails.collectAsStateWithLifecycle()
    val busyId by viewModel.busyId.collectAsStateWithLifecycle()
    val syncing by viewModel.syncing.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    // One-shot result notices (approve / re-check outcomes). The raw notice is
    // collected into state and formatted in composition: a dynamic resId cannot
    // be hoisted as a fixed stringResource val ahead of the collect, and
    // stringResource is configuration-aware. The sequence number makes
    // consecutive identical notices re-show instead of being de-duplicated.
    var pendingNotice by remember { mutableStateOf<Pair<SourceNotice, Long>?>(null) }
    LaunchedEffect(Unit) {
        var seq = 0L
        viewModel.notice.collect { notice ->
            seq++
            pendingNotice = notice to seq
        }
    }
    val resources = LocalResources.current
    val pendingNoticeText = pendingNotice?.let { pending ->
        val notice = pending.first
        val reason = notice.reason?.takeIf { it.isNotBlank() }
        if (reason != null) {
            try {
                resources.getString(notice.resId, reason)
            } catch (_: Exception) {
                resources.getString(notice.resId)
            }
        } else {
            resources.getString(notice.resId)
        }
    }
    LaunchedEffect(pendingNotice) {
        val text = pendingNoticeText ?: return@LaunchedEffect
        suspendRunCatching { snackbar.showSnackbar(text) }
    }

    Scaffold(
        containerColor = MangaColors.Background,
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = MangaColors.Surface,
                    contentColor = MangaColors.OnSurface
                )
            }
        },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.more_sources), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                // v9.1.1: the on-demand sync lane finally has a trigger —
                // without it only the 24h worker could fetch new sources.
                actions = {
                    IconButton(
                        onClick = { viewModel.checkForUpdates() },
                        enabled = !syncing
                    ) {
                        Icon(
                            Icons.Filled.Refresh,
                            stringResource(R.string.plugin_check_updates),
                            tint = MangaColors.OnSurface
                        )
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
                .padding(horizontal = Spacing.lg)
        ) {
            // Section header
            Text(
                stringResource(R.string.arabic_sources),
                style = MaterialTheme.typography.titleMedium,
                color = MangaColors.OnSurface,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(vertical = Spacing.lg)
            )

            // Hint
            Text(
                stringResource(R.string.long_press_source_settings),
                style = MaterialTheme.typography.bodySmall,
                color = MangaColors.Muted,
                modifier = Modifier.padding(bottom = Spacing.md)
            )

            // Unified grid for ALL sources
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 104.dp),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(entries, key = { it.id }) { source ->
                    SourceGridCard(
                        source = source,
                        isEnabled = state.enabledSources[source.id] != false,
                        onClick = { onSourceClick(source.id) },
                        onLongClick = { selectedSourceId = source.id }
                    )
                }
            }
        }
    }

    // Source Settings Bottom Sheet
    selectedSourceId?.let { sourceId ->
        entries.firstOrNull { it.id == sourceId }?.let { source ->
            SourceSettingsSheet(
                source = source,
                baseUrl = viewModel.baseUrlFor(sourceId),
                isEnabled = state.enabledSources[sourceId] != false,
                isNotificationEnabled = state.notificationStates[sourceId] != false,
                onToggleEnabled = { enabled -> viewModel.toggleSource(sourceId, enabled) },
                onToggleNotification = { enabled -> viewModel.toggleSourceNotification(sourceId, enabled) },
                onClearCookies = { viewModel.clearCookies(sourceId) },
                onDismiss = { selectedSourceId = null },
                detail = heldDetails[sourceId],
                busy = busyId == sourceId,
                onApprove = { viewModel.approve(sourceId) },
                onRecheck = { viewModel.recheck(sourceId) },
                // v9.2.4: unresolvable rows recover through a sweep, which
                // re-downloads the payload and re-registers the runner.
                onResync = { viewModel.checkForUpdates() }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SourceGridCard(
    source: SourceUiEntry,
    isEnabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val sourceColor = getSourceColor(source)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.85f)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        colors = CardDefaults.cardColors(containerColor = MangaColors.Surface),
        shape = RoundedCornerShape(MangaCorner.xxxl)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(Spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Real site logo. A failed Coil load must fall through to the
            // drawable/letter branches below — AsyncImage alone draws
            // nothing on error, which blanked the tile whenever the
            // manifest logo URL 404'd (the Dec 2026 promotion window).
            var logoFailed by remember(source.logoUrl) { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(MangaCorner.xl))
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                sourceColor.copy(alpha = 0.15f),
                                MangaColors.SurfaceContainer
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (source.logoUrl != null && !logoFailed) {
                    // Logo-as-data (slice 4): Coil loads the manifest logo on
                    // the shared client; on error the state flips to the
                    // drawable/letter fallback below. Host-gate NOT widened.
                    AsyncImage(
                        model = source.logoUrl,
                        imageLoader = LocalContext.current.imageLoader,
                        contentDescription = source.name,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(MangaCorner.md))
                            .then(if (!isEnabled) Modifier.background(Color.Black.copy(alpha = 0.3f)) else Modifier),
                        contentScale = ContentScale.Fit,
                        onState = { state ->
                            if (state is coil3.compose.AsyncImagePainter.State.Error) logoFailed = true
                        }
                    )
                } else if (source.logoRes != 0) {
                    Image(
                        painter = painterResource(id = source.logoRes),
                        contentDescription = source.name,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(MangaCorner.md))
                            .then(if (!isEnabled) Modifier.background(Color.Black.copy(alpha = 0.3f)) else Modifier),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text(
                        text = source.name.take(2),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = sourceColor
                    )
                }
            }

            // Source name
            Text(
                text = source.name,
                style = MaterialTheme.typography.labelSmall,
                color = if (isEnabled) MangaColors.OnSurface else MangaColors.Muted,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(vertical = Spacing.sm)
            )

            // Domain hint (descriptor-derived display host)
            Text(
                text = source.hostHint.take(18),
                style = MaterialTheme.typography.labelSmall,
                color = MangaColors.Muted,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // CF badge if protected
            if (source.requiresVerification) {
                Text(
                    "CF",
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Yellow,
                    fontWeight = FontWeight.Bold
                )
            } else {
                Spacer(Modifier.height(10.dp))
            }

            // Disabled badge
            if (!isEnabled) {
                Text(
                    stringResource(R.string.disabled_alt),
                    style = MaterialTheme.typography.labelSmall,
                    color = semanticColors().statusError,
                    fontWeight = FontWeight.Bold
                )
            }

            // Consent posture badge (v9.1.0): held/quarantined rows explain why
            // they don't serve; details + actions live in the settings sheet.
            when (source.rowState) {
                PluginRowState.HELD -> Text(
                    stringResource(R.string.plugin_needs_approval),
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Yellow,
                    fontWeight = FontWeight.Bold
                )
                PluginRowState.QUARANTINED -> Text(
                    stringResource(R.string.plugin_quarantined),
                    style = MaterialTheme.typography.labelSmall,
                    color = semanticColors().statusError,
                    fontWeight = FontWeight.Bold
                )
                // v9.2.4: verified bytes the registry could not resume. The row
                // stays visible with a reason instead of vanishing everywhere.
                PluginRowState.UNRESOLVED -> Text(
                    stringResource(R.string.plugin_unresolved),
                    style = MaterialTheme.typography.labelSmall,
                    color = semanticColors().statusError,
                    fontWeight = FontWeight.Bold
                )
                // v9.3.0 (audit O-16/B12): marker records that used to render no
                // row anywhere — "declined by this app version", "revived,
                // awaiting opt-in", and "kill-switch revoked".
                PluginRowState.INCOMPATIBLE -> Text(
                    stringResource(R.string.plugin_incompatible),
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Muted,
                    fontWeight = FontWeight.Bold
                )
                PluginRowState.AVAILABLE -> Text(
                    stringResource(R.string.plugin_available),
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.Cyan,
                    fontWeight = FontWeight.Bold
                )
                PluginRowState.REVOKED -> Text(
                    stringResource(R.string.plugin_revoked),
                    style = MaterialTheme.typography.labelSmall,
                    color = semanticColors().statusError,
                    fontWeight = FontWeight.Bold
                )
                PluginRowState.SERVING -> Unit
            }
        }
    }
}

// @Composable since the accent engine: MangaColors accents are composable
// getters over LocalAccentColors. Sole caller (SourceGridCard) is composable.
@Composable
private fun getSourceColor(source: SourceUiEntry): Color = when (source.engine) {
    SourceEngine.MADARA -> MangaColors.Pink
    SourceEngine.MANGAREADER -> MangaColors.Cyan
    SourceEngine.ASTRO -> MangaColors.Primary
    SourceEngine.API -> MangaColors.Green
    SourceEngine.CUSTOM -> MangaColors.Yellow
    SourceEngine.SCRIPT -> MangaColors.Orange
    // Train A slice 2: compile completion for the new WASM engine value;
    // a distinct design token is a UI-slice decision, not this change.
    SourceEngine.WASM -> MangaColors.Primary
}
