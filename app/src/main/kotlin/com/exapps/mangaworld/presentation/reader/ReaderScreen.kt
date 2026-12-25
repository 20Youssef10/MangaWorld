package com.exapps.mangaworld.presentation.reader
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.compose.ui.res.stringResource

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import coil3.compose.AsyncImage
import coil3.imageLoader
import com.exapps.mangaworld.core.data.ReaderImageRequest
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.presentation.components.*
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.webview.WebViewSolverActivity

/**
 * Volume-key paging distance in webtoon mode, as a fraction of the viewport
 * height. 0.95 keeps a thin overlap strip so the eye never loses its place
 * when the old bottom lands at the top.
 */
private const val VIEWPORT_SCROLL_FRACTION = 0.95f

/**
 * UI-20: `LocalContext` may be a ContextWrapper (themed/activity wrappers), so
 * a direct `as? Activity` silently yields null and disables the window flags
 * keyed off the activity (secure, keep-screen-on, brightness). Walk
 * `baseContext` until an Activity is found.
 */
private fun android.content.Context.findActivity(): Activity? {
    var context: android.content.Context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return context as? Activity
}

@Composable
fun ReaderScreen(
    source: com.exapps.mangaworld.core.source.plugins.SourceId,
    mangaId: String,
    chapterUrl: String,
    onBack: () -> Unit,
    communityEnabled: Boolean,
    isSignedIn: Boolean,
    onOpenCommunity: () -> Unit,
    startPage: Int = 0,
    viewModel: ReaderViewModel = hiltViewModel()
) {
    LaunchedEffect(chapterUrl, mangaId, source, startPage) { viewModel.loadChapter(chapterUrl, mangaId, source, startPage) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val activity = ctx.findActivity()
    val readerView = androidx.compose.ui.platform.LocalView.current
    val genericErrorMessage = stringResource(R.string.error_generic)

    // Foldable posture (AND-04): track HALF_OPENED hinges so tabletop posture
    // can keep pages off the hinge (see the ReaderContent wrap below).
    // suspendRunCatching rethrows CancellationException; any other failure
    // leaves foldingFeature null (unconstrained) — never block reading.
    var foldingFeature by remember { mutableStateOf<androidx.window.layout.FoldingFeature?>(null) }
    LaunchedEffect(ctx) {
        suspendRunCatching {
            androidx.window.layout.WindowInfoTracker.getOrCreate(ctx)
                .windowLayoutInfo(ctx)
                .collect { info ->
                    foldingFeature = info.displayFeatures
                        .filterIsInstance<androidx.window.layout.FoldingFeature>()
                        .firstOrNull { it.state == androidx.window.layout.FoldingFeature.State.HALF_OPENED }
                }
        }
    }
    // Tabletop only: a HALF_OPENED horizontal hinge caps page content at the
    // hinge top (upright top panel). Book posture (vertical hinge) is
    // intentionally a no-op — the dual-page gutter aligns with the vertical
    // hinge — and non-foldables never emit a feature, so behaviour there is
    // byte-identical to before. Overlays stay unconstrained (see wrap below).
    val tabletopHingeTopDp = foldingFeature
        ?.takeIf { it.orientation == androidx.window.layout.FoldingFeature.Orientation.HORIZONTAL }
        ?.bounds?.top?.takeIf { it > 0 }
        ?.let { with(LocalDensity.current) { it.toDp() } }

    // Immersive reading (design audit): hide the system bars while the reader
    // controls are hidden — WindowInsets.systemBars collapses to zero, so the
    // screen's systemBarsPadding() follows automatically and pages go
    // edge-to-edge. Bars return with the controls, and always on dispose.
    DisposableEffect(activity, readerView) {
        val window = activity?.window
        window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, readerView).systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onDispose {
            if (window != null) {
                androidx.core.view.WindowCompat.getInsetsController(window, readerView)
                    .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    LaunchedEffect(activity, readerView, state.showControls) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, readerView)
        if (state.showControls) {
            controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    // Announce page changes to TalkBack users (per-chapter position). The
    // formatted counter is resolved in composition so the effect only speaks it.
    val pageCounterText = stringResource(R.string.reader_page_counter, "${state.pageInChapter + 1}", "${state.chapterPageCount}")
    LaunchedEffect(state.pageInChapter, state.chapterPageCount, state.chapterUrl) {
        if (state.pageInChapter >= 0 && state.chapterPageCount > 0) {
            // Debounce: this effect restarts on every page change, so the
            // delay cancels transient announcements during rapid swipes and
            // only the settled page is spoken.
            kotlinx.coroutines.delay(300L)
            readerView.announceForAccessibility(pageCounterText)
        }
    }
    var noteDialog by rememberSaveable { mutableStateOf(false) }
    var noteText by rememberSaveable { mutableStateOf("") }
    var annotationsSheetOpen by rememberSaveable { mutableStateOf(false) }
    var commentsSheetOpen by rememberSaveable { mutableStateOf(false) }
    var settingsSheetOpen by rememberSaveable { mutableStateOf(false) }
    var commentText by rememberSaveable { mutableStateOf("") }
    var commentSpoiler by rememberSaveable { mutableStateOf(false) }
    // UI-14: clear the composer only on a successful post — the ViewModel
    // transitions posting=true (error cleared) → posting=false, with the
    // error set in the same copy on failure. Keying on both fields means a
    // failure keeps the draft (and its error stays displayed); a success
    // (posting falls with error still null) clears it exactly once.
    var wasCommentPosting by remember { mutableStateOf(false) }
    LaunchedEffect(state.chapterCommentPosting, state.chapterCommentError) {
        if (wasCommentPosting && !state.chapterCommentPosting && state.chapterCommentError == null) {
            commentText = ""
            commentSpoiler = false
        }
        wasCommentPosting = state.chapterCommentPosting
    }
    var showSavePageDialog by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }

    // UI-17: session ticker follows the lifecycle (VM-03) and focus is
    // re-requested on resume — volume-key paging dies if focus is lost to
    // the solver activity or a sheet and never regained.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel, focusRequester) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> viewModel.onPauseSession()
                Lifecycle.Event.ON_RESUME -> {
                    // Wave 2 resume recovery: restart a latched/absent chapter
                    // load (no-op when pages are already loaded).
                    viewModel.ensureChapterLoaded()
                    viewModel.onResumeSession()
                    runCatching { focusRequester.requestFocus() }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // UI-17: any overlay dismissal path (sheet swipe/back, dialog buttons)
    // funnels through this transition back to the focused reader surface.
    val overlayOpen = annotationsSheetOpen || commentsSheetOpen || settingsSheetOpen ||
        noteDialog || showSavePageDialog
    var wasOverlayOpen by remember { mutableStateOf(false) }
    LaunchedEffect(overlayOpen) {
        if (wasOverlayOpen && !overlayOpen) {
            runCatching { focusRequester.requestFocus() }
        }
        wasOverlayOpen = overlayOpen
    }

    val solverLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val cookies = result.data?.getStringExtra(WebViewSolverActivity.RESULT_COOKIES).orEmpty()
            val domain  = result.data?.getStringExtra(WebViewSolverActivity.EXTRA_DOMAIN).orEmpty()
            if (cookies.isNotBlank() && domain.isNotBlank()) {
                com.exapps.mangaworld.core.util.CookieCache.put(domain, cookies)
                viewModel.onCloudflareSolved(domain, cookies)
            } else {
                viewModel.loadChapter(chapterUrl, mangaId, source, startPage)
            }
        }
        // UI-17: returning from the solver activity can drop focus.
        runCatching { focusRequester.requestFocus() }
    }

    // FE-10: legacy WRITE_EXTERNAL_STORAGE (≤API 28 page-save) is requested
    // lazily here, at the save site — never at launch. On grant, save proceeds.
    val writeStorageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.saveCurrentPage()
    }
    fun savePageOrRequestWrite() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            writeStorageLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            viewModel.saveCurrentPage()
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .systemBarsPadding()
            .displayCutoutPadding()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (state.volumeButtonPageTurn &&
                    (event.type == KeyEventType.KeyDown || event.type == KeyEventType.KeyUp)
                ) {
                    val keyCode = event.nativeKeyEvent.keyCode
                    if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                        if (event.type == KeyEventType.KeyDown) {
                            // Webtoon/vertical: volume pages by SCREENFUL (viewport
                            // scroll) instead of jumping whole pages — the collector
                            // in WebtoonReader performs the scroll; pager modes keep
                            // the classic prev/next page turn.
                            val isWebtoon = state.readerMode == ReaderMode.VERTICAL_SCROLL ||
                                state.readerMode == ReaderMode.WEBTOON
                            when (keyCode) {
                                KeyEvent.KEYCODE_VOLUME_UP -> {
                                    if (isWebtoon) viewModel.requestViewportScroll(-1)
                                    else {
                                        val prev = (state.currentPage - 1).coerceAtLeast(0)
                                        if (prev != state.currentPage) viewModel.onPageChanged(prev)
                                    }
                                }
                                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                                    if (isWebtoon) viewModel.requestViewportScroll(1)
                                    else {
                                        val next = (state.currentPage + 1).coerceAtMost(maxOf(0, state.totalPages - 1))
                                        if (next != state.currentPage) viewModel.onPageChanged(next)
                                    }
                                }
                                else -> Unit
                            }
                        }
                        // Consume press AND release so the system volume UI
                        // doesn't appear (or chime on release) while paging.
                        true
                    } else false
                } else false
            }
    ) {
        // Volume keys only reach onPreviewKeyEvent when something is focused.
        LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }
        DisposableEffect(state.secureReaderEnabled, activity) {
            val window = activity?.window
            if (state.secureReaderEnabled) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            onDispose {
                if (state.secureReaderEnabled) {
                    window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }

        // Keep-screen-on must be applied AND cleared with the reader, or the flag
        // leaks to the rest of the app.
        DisposableEffect(state.keepScreenOn, activity) {
            val window = activity?.window
            if (state.keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }

        // Brightness override: capture the previous value once and restore it on
        // dispose so leaving the reader never leaves the app dimmed.
        val previousBrightness = remember(activity) { activity?.window?.attributes?.screenBrightness }
        // UI-12: capture/restore is scoped to the activity only — keying the
        // disposable on brightness tore down and restored the window value on
        // every slider increment (visible flicker while dragging).
        DisposableEffect(activity) {
            onDispose {
                val owner = activity ?: return@onDispose
                val attrs = owner.window.attributes
                attrs.screenBrightness = previousBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                owner.window.attributes = attrs
            }
        }
        LaunchedEffect(state.brightness, activity) {
            val act = activity ?: return@LaunchedEffect
            val attributes = act.window.attributes
            attributes.screenBrightness = state.brightness.coerceIn(0.05f, 1f)
            act.window.attributes = attributes
        }

        when {
            state.isLoading -> ReaderLoading()
            state.error != null -> {
                // Announce error to TalkBack users
                LaunchedEffect(state.error) {
                    readerView.announceForAccessibility(genericErrorMessage)
                }
                // U-36: branch on the sealed type, never on message text.
                when (val loadError = state.error) {
                    is ReaderLoadError.Cloudflare -> ReaderCloudflareError(
                        domain = loadError.domain,
                        onBack = onBack,
                        onSolve = {
                            solverLauncher.launch(
                                Intent(ctx, WebViewSolverActivity::class.java)
                                    .putExtra(WebViewSolverActivity.EXTRA_URL, loadError.url)
                                    .putExtra(WebViewSolverActivity.EXTRA_DOMAIN, loadError.domain)
                            )
                        }
                    )
                    is ReaderLoadError.Failure -> ReaderError(loadError.message, onBack)
                    null -> Unit
                }
            }
            state.pages.isEmpty() -> ReaderError(stringResource(R.string.no_pages), onBack)
                else -> {
                    val hapticsNow = rememberUpdatedState(state.hapticsEnabled)
                    // Tabletop posture only: constrain page content to the
                    // upright top panel (above the horizontal hinge) so pages
                    // never cross it; ReaderContent sizes to this Box, and the
                    // webtoon list scrolls within the panel. The top/bottom
                    // control overlays below stay outside this Box and remain
                    // full-screen — the bottom bar then sits over the flat
                    // bottom panel, the standard tabletop layout. Book posture
                    // (vertical hinge) is intentionally unconstrained.
                    if (tabletopHingeTopDp != null) {
                        Box(
                            Modifier.fillMaxWidth().height(tabletopHingeTopDp)
                        ) {
                            ReaderContent(
                                state = state,
                                // Updated-state read: stable across recompositions.
                                onPageChanged = viewModel::onPageChanged,
                                onVisibleRangeChanged = viewModel::onVisibleRangeChanged, // Stable reference: routing lives in the VM (snapshot read),
                                // so brightness/page-spacing churn no longer recomposes pages.
                                onTap = remember(viewModel) {
                                    { x, y ->
                                        viewModel.onReaderTap(x, y)
                                        if (hapticsNow.value) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                },
                                onLongPress = { showSavePageDialog = true },
                                fitMode = state.fitMode,
                                // Stable VM flow reference — collecting it causes no recompositions.
                                viewportNudges = viewModel.viewportNudges
                            )
                        }
                    } else {
                        ReaderContent(
                            state = state,
                            // Updated-state read: stable across recompositions.
                            onPageChanged = viewModel::onPageChanged,
                            onVisibleRangeChanged = viewModel::onVisibleRangeChanged, // Stable reference: routing lives in the VM (snapshot read),
                            // so brightness/page-spacing churn no longer recomposes pages.
                            onTap = remember(viewModel) {
                                { x, y ->
                                    viewModel.onReaderTap(x, y)
                                    if (hapticsNow.value) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            },
                            onLongPress = { showSavePageDialog = true },
                            fitMode = state.fitMode,
                            // Stable VM flow reference — collecting it causes no recompositions.
                            viewportNudges = viewModel.viewportNudges
                        )
                    }
                }
        }

        // Top bar
        AnimatedVisibility(
            visible = state.showControls,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            ReaderTopBar(
                // Per-chapter counter (Kotatsu): never a combined total across
                // chained chapters.
                currentPage = state.pageInChapter + 1,
                totalPages = maxOf(1, state.chapterPageCount),
                chapterLabel = state.chapterNumber?.let { num ->
                    val n = if (num == num.toInt().toFloat()) num.toInt().toString() else num.toString()
                    if (state.chapterTitle.isNullOrBlank()) stringResource(R.string.fmt_059, n)
                    else stringResource(R.string.fmt_055, n, state.chapterTitle!!)
                },
                onBack = onBack,
                onRetryDownload = viewModel::retryCurrentChapterDownload,
                // Typed failure signal — display strings must never drive behavior.
                canRetry = state.lastDownloadFailed,
                onOpenSettings = { settingsSheetOpen = true },
                liveReaders = state.liveReaders,
                showLiveReaders = state.showLiveReadersOverlay,
                hasPreviousChapter = state.prevChapterUrl != null,
                hasNextChapter = state.nextChapterUrl != null,
                onPreviousChapter = viewModel::openPreviousChapter,
                onNextChapter = viewModel::openNextChapter
            )
        }

        // Audit 10.6: one-time reading-direction suggestion. Tied to the
        // chrome (showControls) like the top/bottom bars; occupies only the
        // card's bounds below the top bar, so page taps outside still land.
        AnimatedVisibility(
            visible = state.showControls && state.modeSuggestion != null,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier.align(Alignment.TopCenter)
                .padding(top = 72.dp, start = 16.dp, end = 16.dp)
        ) {
            state.modeSuggestion?.let { suggestion ->
                NeonGlassPanel(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    cornerRadius = 16.dp
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(
                            text = stringResource(R.string.reader_mode_suggest_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MangaColors.OnSurface
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(
                                if (suggestion == ReaderMode.VERTICAL_SCROLL) R.string.reader_mode_suggest_webtoon
                                else R.string.reader_mode_suggest_manga
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MangaColors.OnSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { viewModel.dismissModeSuggestion() }) {
                                Text(stringResource(R.string.dismiss))
                            }
                            Button(onClick = { viewModel.applyModeSuggestion() }) {
                                Text(stringResource(R.string.apply))
                            }
                        }
                    }
                }
            }
        }

        // Bottom bar
        AnimatedVisibility(
            visible = state.showControls && state.pages.isNotEmpty(),
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            ReaderBottomBar(
                // Per-chapter slider seeks inside the current chapter only.
                currentPage = state.pageInChapter,
                totalPages = maxOf(1, state.chapterPageCount),
                showPageNumber = state.showPageNumber,
                onPageSelected = viewModel::seekToPageInChapter,
                commentCount = if (communityEnabled) state.chapterComments.size else null,
                onOpenComments = { commentsSheetOpen = true }
            )
        }

        state.downloadMessage?.let { msg ->
            Text(
                text = msg,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 70.dp)
                    .background(Color(0x88000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        if (state.showReactionOverlay && state.currentPageReactions.isNotEmpty()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                state.currentPageReactions.take(8).forEach { reaction ->
                    Text(
                        reaction.emoji,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset(x = maxWidth * reaction.normalizedX - 12.dp, y = maxHeight * reaction.normalizedY - 20.dp)
                            .background(Color(0x88000000), RoundedCornerShape(14.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = state.showControls && (state.showLiveReadersOverlay || state.showReactionOverlay),
            modifier = Modifier.align(Alignment.CenterStart),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Column(
                modifier = Modifier
                    .padding(start = 10.dp)
                    .background(Color(0x88000000), RoundedCornerShape(18.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (state.showLiveReadersOverlay) {
                    Text(stringResource(R.string.fmt_041, state.liveReaders), color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
                // Guests: reactions are writes — hidden like the comments composer below.
                if (state.showReactionOverlay && isSignedIn) {
                    listOf("🔥", "😂", "😱", "❤️").forEach { emoji ->
                        val reactionLabel = stringResource(R.string.reader_reaction, emoji)
                        TextButton(onClick = { viewModel.sendReaction(emoji) }) {
                            Text(
                                emoji,
                                modifier = Modifier.semantics { contentDescription = reactionLabel }
                            )
                        }
                    }
                }
            }
        }

        if (noteDialog) {
            AlertDialog(
                onDismissRequest = { noteDialog = false },
                title = { Text(stringResource(R.string.fmt_079, state.pageInChapter + 1)) },
                text = {
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = MangaColors.OnSurface,
                            unfocusedTextColor = MangaColors.OnSurface
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.saveCurrentPageNote(noteText)
                        noteDialog = false
                    }) { Text(stringResource(R.string.save)) }
                },
                dismissButton = {
                    TextButton(onClick = { noteDialog = false }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }

        if (showSavePageDialog) {
            AlertDialog(
                onDismissRequest = { showSavePageDialog = false },
                title = { Text(stringResource(R.string.reader_save_page)) },
                text = { Text(stringResource(R.string.fmt_080, state.pageInChapter + 1)) },
                confirmButton = {
                    TextButton(onClick = {
                        savePageOrRequestWrite()
                        showSavePageDialog = false
                    }) { Text(stringResource(R.string.save)) }
                },
                dismissButton = {
                    TextButton(onClick = { showSavePageDialog = false }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }

        if (annotationsSheetOpen) {
            GlassBottomSheet(onDismissRequest = { annotationsSheetOpen = false }) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(stringResource(R.string.bookmarks_and_notes), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    // Annotations are stored per chapter — only list pages of the
                    // CURRENT chapter, with per-chapter display numbers.
                    val currentRange = state.chapterRanges.firstOrNull { it.chapterUrl == state.chapterUrl }
                    val annotatedPages = state.pages.mapNotNull { page ->
                        val range = currentRange ?: return@mapNotNull null
                        if (page.index !in range.startIndex until range.endIndexExclusive) return@mapNotNull null
                        val inChapter = page.index - range.startIndex
                        if (inChapter in state.bookmarkedPages || !state.pageNotes[inChapter].isNullOrBlank()) inChapter else null
                    }
                    if (annotatedPages.isEmpty()) {
                        Text(stringResource(R.string.str_358), color = MangaColors.Muted)
                    } else {
                        annotatedPages.forEach { inChapter ->
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
                            ) {
                                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                    Text(
                                        // Own formatted resource instead of concatenating a literal suffix.
                                        text = if (inChapter in state.bookmarkedPages)
                                            stringResource(R.string.reader_page_bookmarked, inChapter + 1)
                                        else stringResource(R.string.fmt_052, inChapter + 1),
                                        color = MangaColors.OnSurface,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    state.pageNotes[inChapter]?.takeIf { it.isNotBlank() }?.let { note ->
                                        Spacer(Modifier.height(4.dp))
                                        Text(note, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (communityEnabled && commentsSheetOpen) {
            GlassBottomSheet(onDismissRequest = { commentsSheetOpen = false }) {
                ReaderCommentsSheet(
                    comments = state.chapterComments,
                    collapseSpoilersByDefault = state.spoilerCollapseDefault,
                    // Guests read-only: composer hidden, sign-in hint shown instead (H6).
                    isSignedIn = isSignedIn,
                    commentText = commentText,
                    onCommentTextChange = { commentText = it },
                    spoiler = commentSpoiler,
                    onSpoilerChange = { commentSpoiler = it },
                    errorMessage = state.chapterCommentError,
                    commentPosting = state.chapterCommentPosting,
                    onSend = {
                        // UI-14: never clear optimistically — the draft is kept
                        // on failure and cleared by the posting-transition
                        // effect above only on success.
                        viewModel.postReaderComment(commentText, commentSpoiler)
                    },
                    onOpenCommunity = {
                        commentsSheetOpen = false
                        onOpenCommunity()
                    }
                )
            }
        }

        if (settingsSheetOpen) {
            GlassBottomSheet(onDismissRequest = { settingsSheetOpen = false }) {
                ReaderSettingsSheet(
                    state = state,
                    onModeChange = viewModel::setReaderMode,
                    onFitModeChange = viewModel::setFitMode,
                    onFilterChange = viewModel::setImageFilter,
                    onBrightnessChange = viewModel::setBrightness,
                    onIncognitoChange = viewModel::setIncognito,
                    onAutoNextChange = viewModel::setAutoOpenNextChapter,
                    onLiveReadersChange = viewModel::setShowLiveReadersOverlay,
                    onReactionsChange = viewModel::setShowReactionOverlay,
                    onDualPageChange = viewModel::setDualPageLandscape,
                    onWebtoonStitchChange = viewModel::setWebtoonAutoStitch,
                    onKeepScreenOnChange = viewModel::setKeepScreenOn,
                    onHapticsChange = viewModel::setHaptics,
                    onSmartPrefetchChange = viewModel::setSmartPrefetch,
                    onPageSpacingChange = viewModel::setPageSpacing,
                    onVolumeButtonChange = viewModel::setVolumeButton,
                    onDoubleTapZoomChange = viewModel::setDoubleTapZoom,
                    onTapActionsChange = viewModel::setTapActions,
                    onShowPageNumberChange = viewModel::setShowPageNumber,
                    onDownload = { viewModel.downloadCurrentChapter() },
                    onCancelDownload = { viewModel.cancelDownload() },
                    onToggleBookmark = { viewModel.toggleBookmarkCurrentPage() },
                    onEditNote = {
                        noteText = state.pageNotes[state.pageInChapter].orEmpty()
                        settingsSheetOpen = false
                        noteDialog = true
                    },
                    onBrowseAnnotations = { settingsSheetOpen = false; annotationsSheetOpen = true },
                    communityEnabled = communityEnabled,
                    onOpenComments = { settingsSheetOpen = false; commentsSheetOpen = true }
                )
            }
        }
    }

    LaunchedEffect(state.pageInChapter, state.chapterPageCount, state.hapticsEnabled, state.chapterUrl) {
        if (state.hapticsEnabled && state.chapterPageCount > 0 && state.pageInChapter == state.chapterPageCount - 1) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
}

// ─── Reader Content ───────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReaderContent(
    state: ReaderUiState,
    onPageChanged: (Int) -> Unit,
    onVisibleRangeChanged: (Int, Int) -> Unit,
    onTap: (Float, Float) -> Unit,
    onLongPress: () -> Unit = {},
    fitMode: ReaderFitMode,
    viewportNudges: Flow<Int>
) {
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp
    // key(loadId): scroll/pager state is per chapter LOAD. Without this,
    // opening another chapter reuses the previous chapter's scroll offset or
    // pager page (then "corrects" with a visible jump). Appends never bump
    // loadId, so continuous scroll is preserved mid-chain.
    key(state.loadId) {
    when (state.readerMode) {
            ReaderMode.VERTICAL_SCROLL, ReaderMode.WEBTOON ->
                WebtoonReader(
                    pages = state.pages,
                    initialPage = state.currentPage,
                    imageFilter = state.imageFilter,
                    // Continuous scroll requires width-fit: the pager's fitMode
                    // does not apply here (override at this call site, not
                    // inside MangaPageImage).
                    fitMode = ReaderFitMode.FIT_WIDTH,
                    autoStitch = state.webtoonAutoStitch,
                    onTap = onTap,
                    onLongPress = onLongPress,
                    onPageChanged = onPageChanged,
                    onVisibleRangeChanged = onVisibleRangeChanged,
                    pageSpacing = state.pageSpacing,
                    currentPage = state.currentPage,
                    chapterRanges = state.chapterRanges,
                    doubleTapZoomEnabled = state.doubleTapZoom,
                    viewportNudges = viewportNudges
                )
        ReaderMode.HORIZONTAL_RTL ->
            if (state.dualPageLandscape && isLandscape) {
                DualPageReader(
                    pages = state.pages,
                    rtl = true,
                    initialPage = state.currentPage,
                    currentPage = state.currentPage,
                    imageFilter = state.imageFilter,
                    fitMode = fitMode,
                    onPageChanged = onPageChanged,
                    onTap = onTap,
                    onLongPress = onLongPress,
                    pageSpacing = state.pageSpacing,
                    chapterRanges = state.chapterRanges,
                    doubleTapZoomEnabled = state.doubleTapZoom
                )
            } else {
                HorizontalReader(pages = state.pages, rtl = true,
                    initialPage = state.currentPage, currentPage = state.currentPage,
                    imageFilter = state.imageFilter, fitMode = fitMode, onPageChanged = onPageChanged, onTap = onTap, onLongPress = onLongPress,
                    chapterRanges = state.chapterRanges,
                    doubleTapZoomEnabled = state.doubleTapZoom)
            }
        ReaderMode.HORIZONTAL_LTR ->
            if (state.dualPageLandscape && isLandscape) {
                DualPageReader(
                    pages = state.pages,
                    rtl = false,
                    initialPage = state.currentPage,
                    currentPage = state.currentPage,
                    imageFilter = state.imageFilter,
                    fitMode = fitMode,
                    onPageChanged = onPageChanged,
                    onTap = onTap,
                    onLongPress = onLongPress,
                    pageSpacing = state.pageSpacing,
                    chapterRanges = state.chapterRanges,
                    doubleTapZoomEnabled = state.doubleTapZoom
                )
            } else {
                HorizontalReader(pages = state.pages, rtl = false,
                    initialPage = state.currentPage, currentPage = state.currentPage,
                    imageFilter = state.imageFilter, fitMode = fitMode, onPageChanged = onPageChanged, onTap = onTap, onLongPress = onLongPress,
                    chapterRanges = state.chapterRanges,
                    doubleTapZoomEnabled = state.doubleTapZoom)
            }
    }
    }
}

// ─── Shared zoomable page (all modes) ─────────────────────────────────────────
// Single source of truth for double-tap + pinch. Uses `transformable` with
// canPan gated on zoom so un-zoomed drags bubble to the parent pager/list
// (horizontal swipe was previously swallowed by an always-on
// detectTransformGestures, breaking page turns).

@Composable
private fun ZoomableMangaPage(
    page: ChapterPage,
    imageFilter: ReaderImageFilter,
    fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    doubleTapZoomEnabled: Boolean,
    onTap: (Float, Float) -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    displayNumber: Int = page.index + 1
) {
    var scale by remember(page.url) { mutableFloatStateOf(1f) }
    var offset by remember(page.url) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    // UI-08: pan bounds derive from the measured page size, not fixed pixels
    // that are wrong on most screens and for most fit modes.
    var measuredSize by remember(page.url) { mutableStateOf(IntSize.Zero) }
    val transformState = androidx.compose.foundation.gestures.rememberTransformableState { zoomChange, panChange, _ ->
        val newScale = (scale * zoomChange).coerceIn(1f, 5f)
        offset = if (newScale > 1f) {
            val maxX = measuredSize.width * (newScale - 1f) / 2f
            val maxY = measuredSize.height * (newScale - 1f) / 2f
            androidx.compose.ui.geometry.Offset(
                (offset.x + panChange.x).coerceIn(-maxX, maxX),
                (offset.y + panChange.y).coerceIn(-maxY, maxY)
            )
        } else androidx.compose.ui.geometry.Offset.Zero
        scale = newScale
    }
    Box(
        modifier = modifier
            .onSizeChanged { measuredSize = it }
            .clipToBounds()
            .transformable(
                state = transformState,
                canPan = { scale > 1f },
                lockRotationOnZoomPan = true
            )
            .pointerInput(doubleTapZoomEnabled) {
                detectTapGestures(
                    onLongPress = { _ -> onLongPress() },
                    onTap = { tapOffset ->
                        val nx = if (size.width == 0) 0.5f else tapOffset.x / size.width.toFloat()
                        val ny = if (size.height == 0) 0.5f else tapOffset.y / size.height.toFloat()
                        onTap(nx, ny)
                    },
                    onDoubleTap = { tapOffset ->
                        if (doubleTapZoomEnabled) {
                            if (scale > 1f) {
                                scale = 1f
                                offset = androidx.compose.ui.geometry.Offset.Zero
                            } else {
                                // UI-08: zoom around the tapped point (clamped
                                // to the new pan bounds), not the centre.
                                val newScale = 2f
                                val bounds = measuredSize
                                val maxX = bounds.width * (newScale - 1f) / 2f
                                val maxY = bounds.height * (newScale - 1f) / 2f
                                offset = androidx.compose.ui.geometry.Offset(
                                    (-(tapOffset.x - bounds.width / 2f) * (newScale - 1f))
                                        .coerceIn(-maxX, maxX),
                                    (-(tapOffset.y - bounds.height / 2f) * (newScale - 1f))
                                        .coerceIn(-maxY, maxY)
                                )
                                scale = newScale
                            }
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        MangaPageImage(
            page = page,
            imageFilter = imageFilter,
            fitMode = fitMode,
            displayNumber = displayNumber,
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        )
    }
}

// ─── Webtoon/Vertical Reader ──────────────────────────────────────────────────

@Composable
private fun WebtoonReader(
    pages: List<ChapterPage>,
    initialPage: Int = 0,
    imageFilter: ReaderImageFilter,
    fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    autoStitch: Boolean,
    onTap: (Float, Float) -> Unit,
    onLongPress: () -> Unit = {},
    onPageChanged: (Int) -> Unit,
    onVisibleRangeChanged: (Int, Int) -> Unit = { first, _ -> onPageChanged(first) },
    pageSpacing: Int = 0,
    currentPage: Int = 0,
    chapterRanges: List<ReaderChapterRange> = emptyList(),
    doubleTapZoomEnabled: Boolean = true,
    viewportNudges: Flow<Int> = emptyFlow()
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialPage.coerceIn(0, maxOf(0, pages.size - 1))
    )

    // Kotatsu-style center tracking: the middle of the visible range owns the
    // reading position (firstVisible alone never reaches a short last page).
    // v9.5.8 (review 2026-11-07): the previous version keyed on pages.size and
    // reported as soon as any items were visible. On a slow load, unmeasured
    // items collapse (0-height) so the visible range is 0..3, centre=1, and
    // the first frame reports page 1 (2/N) and locks it in. Now we only
    // report once the layout has actually measured items (visibleItemsInfo
    // non-empty) — never from a collapsed transient layout.
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            if (info.visibleItemsInfo.isEmpty()) return@snapshotFlow null
            val first = listState.firstVisibleItemIndex
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: first
            first to last
        }
            .distinctUntilChanged()
            .collect { pair ->
                if (pair != null && pages.isNotEmpty()) {
                    val (first, last) = pair
                    onVisibleRangeChanged(
                        first.coerceIn(0, pages.size - 1),
                        last.coerceIn(0, pages.size - 1)
                    )
                }
            }
    }

    // Allow slider / volume / tap-zone code to scroll to a specific page.
    // Guard against feedback: only scroll when the target is outside the
    // whole visible range (continuous lists show 2+ items at once, and the
    // centre item that reports the position is neither first nor last).
    // Far jumps (bottom slider across dozens of pages) snap instantly —
    // animating through every intermediate page thrashed position writes and
    // took seconds to arrive.
    LaunchedEffect(currentPage, pages.size) {
        if (currentPage in pages.indices) {
            val first = listState.firstVisibleItemIndex
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
            if (currentPage !in first..last) {
                if (kotlin.math.abs(currentPage - first) > 3) {
                    listState.scrollToItem(currentPage)
                } else {
                    listState.animateScrollToItem(currentPage)
                }
            }
        }
    }

    // Volume-key paging: scroll by ~one screenful with a small overlap strip
    // so the eye never loses its place (bottom lands at top on forward, and
    // vice versa). collectLatest: a rapid second press retargets from the live
    // position instead of queueing stale glides. Position, counter, progress
    // and continuous-chapter appends reconcile through the live center
    // tracking above — no manual onPageChanged needed.
    LaunchedEffect(listState) {
        viewportNudges.collectLatest { direction ->
            val viewport = listState.layoutInfo.viewportSize.height
            if (viewport > 0 && direction != 0) {
                listState.animateScrollBy(direction * viewport * VIEWPORT_SCROLL_FRACTION)
            }
        }
    }

    // 0dp must mean 0 — the old `else -> 6.dp` re-introduced a gap even when
    // the user explicitly set spacing to zero.
    val spacing = if (autoStitch) 0.dp else pageSpacing.coerceAtLeast(0).dp

    // ChapterId → header index for continuous ranges after the first.
    val headerForIndex: Map<Int, ReaderChapterRange> = remember(chapterRanges) {
        chapterRanges.drop(1).associateBy { it.startIndex }
    }

    LazyColumn(
        state = listState,
        verticalArrangement = Arrangement.spacedBy(spacing),
        modifier = Modifier.fillMaxSize()
    ) {
        items(pages, key = { "${it.index}_${it.url}" }, contentType = { "page" }) { page ->
            Column(Modifier.fillMaxWidth()) {
                headerForIndex[page.index]?.let { range ->
                    NextChapterDivider(
                        chapterNumber = range.chapterNumber,
                        chapterTitle = range.chapterTitle
                    )
                }
                val range = chapterRanges.firstOrNull { page.index in it.startIndex until it.endIndexExclusive }
                ZoomableMangaPage(
                    page = page,
                    imageFilter = imageFilter,
                    fitMode = fitMode,
                    doubleTapZoomEnabled = doubleTapZoomEnabled,
                    onTap = onTap,
                    onLongPress = onLongPress,
                    displayNumber = if (range != null) page.index - range.startIndex + 1 else page.index + 1,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun NextChapterDivider(chapterNumber: Float?, chapterTitle: String?) {
    val num = chapterNumber?.let {
        if (it == it.toInt().toFloat()) it.toInt().toString() else it.toString()
    }
    val cleanTitle = chapterTitle?.takeIf { it.isNotBlank() }
    val label = when {
        num != null && cleanTitle != null -> stringResource(R.string.fmt_055, num, cleanTitle)
        num != null -> stringResource(R.string.fmt_059, num)
        cleanTitle != null -> cleanTitle
        else -> stringResource(R.string.reader_next)
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MangaColors.Primary.copy(alpha = 0.4f))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MangaColors.PrimaryLight, fontWeight = FontWeight.Bold)
        HorizontalDivider(Modifier.weight(1f), color = MangaColors.Primary.copy(alpha = 0.4f))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DualPageReader(
    pages: List<ChapterPage>,
    rtl: Boolean,
    initialPage: Int,
    currentPage: Int,
    imageFilter: ReaderImageFilter,
    fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    onPageChanged: (Int) -> Unit,
    onTap: (Float, Float) -> Unit,
    onLongPress: () -> Unit = {},
    pageSpacing: Int = 0,
    chapterRanges: List<ReaderChapterRange> = emptyList(),
    doubleTapZoomEnabled: Boolean = true
) {
    // UI-01+UI-07+UI-16: spreads come from the unreversed list; RTL is
    // expressed by reverseLayout plus an Rtl-provided spread Row (below),
    // so appends never shift indices and no snap-back effect is needed.
    val spreadPages = remember(pages) { pages.chunked(2) }
    // Spread index that contains the ViewModel's global currentPage.
    fun spreadForGlobal(global: Int): Int =
        (global.coerceAtLeast(0) / 2).coerceIn(0, maxOf(0, spreadPages.size - 1))
    val initialSpread = spreadForGlobal(initialPage)
    val pagerState = rememberPagerState(initialPage = initialSpread) { spreadPages.size }

    // Report only settled spread movement — never pages.size, which races
    // the pager during a continuous-scroll append. The spread's first page
    // is the logical position: global index settledPage * 2 unreversed.
    LaunchedEffect(pagerState.settledPage) {
        if (spreadPages.isEmpty()) return@LaunchedEffect
        val globalIndex = (pagerState.settledPage * 2).coerceIn(0, maxOf(0, pages.size - 1))
        onPageChanged(globalIndex)
    }

    // Volume / tap-zone / slider changes update currentPage without swiping —
    // animate the pager so the visible spread follows the ViewModel. Far jumps
    // snap instantly instead of gliding through every intermediate spread.
    LaunchedEffect(currentPage) {
        if (spreadPages.isEmpty()) return@LaunchedEffect
        val target = spreadForGlobal(currentPage.coerceIn(0, maxOf(0, pages.size - 1)))
        if (target != pagerState.currentPage) {
            suspendRunCatching {
                if (kotlin.math.abs(target - pagerState.currentPage) > 2) pagerState.scrollToPage(target)
                else pagerState.animateScrollToPage(target)
            }
        }
    }

    // 0dp must mean 0 — no hardcoded 2.dp gap.
    val gap = pageSpacing.coerceAtLeast(0).dp

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        HorizontalPager(
            state = pagerState,
            reverseLayout = rtl,
            modifier = Modifier.fillMaxSize()
        ) { spreadIndex ->
            // RTL: first page of the spread sits on the right.
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    spreadPages.getOrNull(spreadIndex)?.forEach { page ->
                        val range = chapterRanges.firstOrNull { page.index in it.startIndex until it.endIndexExclusive }
                        ZoomableMangaPage(
                            page = page,
                            imageFilter = imageFilter,
                            fitMode = fitMode,
                            doubleTapZoomEnabled = doubleTapZoomEnabled,
                            onTap = onTap,
                            onLongPress = onLongPress,
                            displayNumber = if (range != null) page.index - range.startIndex + 1 else page.index + 1,
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        )
                    }
                    if ((spreadPages.getOrNull(spreadIndex)?.size ?: 0) == 1) {
                        Box(Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
    }
}

// ─── Horizontal Pager Reader ──────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HorizontalReader(
    pages: List<ChapterPage>,
    rtl: Boolean,
    initialPage: Int,
    currentPage: Int = initialPage,
    imageFilter: ReaderImageFilter,
    fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    onPageChanged: (Int) -> Unit,
    onTap: (Float, Float) -> Unit,
    onLongPress: () -> Unit = {},
    chapterRanges: List<ReaderChapterRange> = emptyList(),
    doubleTapZoomEnabled: Boolean = true
) {
    // UI-01+UI-07: pages stay in reading order; RTL is expressed by the
    // pager's reverseLayout inside an LTR-forced container (see below), so
    // appends never shift indices and no snap-back effect is needed.
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, maxOf(0, pages.size - 1))
    ) { pages.size }

    // Report only settled pager movement — never pages.size, which races
    // the pager while a continuous-scroll append is in flight.
    LaunchedEffect(pagerState.settledPage) {
        if (pages.isNotEmpty()) {
            onPageChanged(pagerState.settledPage.coerceIn(0, pages.size - 1))
        }
    }

    // External page changes (volume keys, side taps, bottom slider) must move
    // the pager — previously onPageChanged only updated state, leaving the
    // visible page behind so volume appeared broken. Far jumps snap instantly.
    LaunchedEffect(currentPage) {
        if (pages.isEmpty()) return@LaunchedEffect
        val target = currentPage.coerceIn(0, pages.size - 1)
        if (target != pagerState.currentPage) {
            suspendRunCatching {
                if (kotlin.math.abs(target - pagerState.currentPage) > 2) pagerState.scrollToPage(target)
                else pagerState.animateScrollToPage(target)
            }
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        HorizontalPager(
            state = pagerState,
            reverseLayout = rtl,
            modifier = Modifier.fillMaxSize()
        ) { pageIndex ->
            val page = pages[pageIndex]
            val range = chapterRanges.firstOrNull { page.index in it.startIndex until it.endIndexExclusive }
            ZoomableMangaPage(
                page = page,
                imageFilter = imageFilter,
                fitMode = fitMode,
                doubleTapZoomEnabled = doubleTapZoomEnabled,
                onTap = onTap,
                onLongPress = onLongPress,
                displayNumber = if (range != null) page.index - range.startIndex + 1 else page.index + 1,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

// ─── Single Page Image ────────────────────────────────────────────────────────

// Process-lifetime aspect-ratio memory: webtoon items measure 0-height until
// their image arrives, so every page expanded late and shoved the whole list
// (reading position drifted while scrolling). Once a page's ratio is known it
// is reserved up-front via aspectRatio, making revisits and re-entries stable.
// First views still measure on arrival — strictly better than before, and the
// cache is capped so it cannot grow without bound.
private object PageAspectCache {
    private const val MAX_ENTRIES = 400
    private val map = LinkedHashMap<String, Float>(128, 0.75f, true)

    @Synchronized
    fun get(url: String): Float? = map[url]

    @Synchronized
    fun put(url: String, aspect: Float) {
        if (aspect.isFinite() && aspect > 0.1f && aspect < 5f) {
            map[url] = aspect
            if (map.size > MAX_ENTRIES) {
                val entries = map.entries.iterator()
                repeat(50) { if (entries.hasNext()) { entries.next(); entries.remove() } }
            }
        }
    }
}

@Composable
private fun MangaPageImage(
    page: ChapterPage,
    imageFilter: ReaderImageFilter,
    fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    modifier: Modifier = Modifier,
    displayNumber: Int = page.index + 1
) {
    val ctx = LocalContext.current
    // Keyed by URL: LazyColumn reuses item slots by index across chapters, so
    // unkeyed state leaked the previous chapter's loaded/error flags.
    val pageUrl = page.url
    var aspect by remember(pageUrl) { mutableStateOf(PageAspectCache.get(pageUrl)) }
    var isLoading by remember(pageUrl) { mutableStateOf(aspect == null) }
    var isError by remember(pageUrl) { mutableStateOf(false) }
    var retryCount by remember(pageUrl) { mutableIntStateOf(0) }
    // UI-16: the filter matrices are constants per enum entry — cache the
    // built ColorFilter instead of allocating one per page composition.
    val cachedColorFilter = remember(imageFilter) { imageFilter.toColorFilter() }
    // UI-19: capture the nullable aspect once so the modifier chain below
    // smart-casts a local instead of asserting `aspect!!` on delegated state.
    val knownAspect = aspect

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        key(retryCount) {
            AsyncImage(
                // U-26/U-27: shared builder with prefetch (decode-capped size,
                // hardware bitmaps except on the SMART_CROP path) — identical
                // cache-key inputs, so prefetch warms this exact request.
                model = ReaderImageRequest.pageRequest(
                    context = ctx,
                    page = page,
                    imageFilter = imageFilter,
                    trace = "reader_page",
                    crossfadeMs = 200,
                ),
                imageLoader = ctx.imageLoader,
                contentDescription = stringResource(R.string.accessibility_page, displayNumber),
                contentScale = when (fitMode) {
                    ReaderFitMode.FIT_WIDTH -> ContentScale.FillWidth
                    ReaderFitMode.FIT_HEIGHT -> ContentScale.FillHeight
                    ReaderFitMode.ORIGINAL -> ContentScale.None
                },
                // The aspect-ratio reservation only makes sense for width-fit:
                // FillHeight/None must not force a width-ratio box (pager pages
                // are already bounded by their fillMaxSize parent).
                modifier = Modifier.fillMaxWidth()
                    .then(if (fitMode == ReaderFitMode.FIT_WIDTH && knownAspect != null) Modifier.aspectRatio(knownAspect) else Modifier)
                    .then(if (knownAspect == null && isLoading) Modifier.heightIn(min = 240.dp) else Modifier),
                colorFilter = cachedColorFilter,
                onLoading = { isLoading = true; isError = false },
                onSuccess = { result ->
                    isLoading = false; isError = false
                    val w = result.result.image.width
                    val h = result.result.image.height
                    if (w > 0 && h > 0) {
                        val ratio = w.toFloat() / h.toFloat()
                        PageAspectCache.put(pageUrl, ratio)
                        aspect = ratio
                    }
                },
                onError = { isLoading = false; isError = true }
            )
        }
        if (isLoading) {
            CircularProgressIndicator(
                color = MangaColors.Primary,
                strokeWidth = 2.dp,
                modifier = Modifier.size(24.dp)
            )
        }
        if (isError) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp)
            ) {
                Icon(Icons.Filled.BrokenImage, null, tint = MangaColors.Muted, modifier = Modifier.size(40.dp))
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.fmt_076, displayNumber),
                    style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { isError = false; isLoading = true; retryCount++ }) {
                    Text(stringResource(R.string.retry), color = MangaColors.Cyan)
                }
            }
        }
    }
}

// ─── Top Bar ──────────────────────────────────────────────────────────────────

@Composable
private fun ReaderTopBar(
    currentPage: Int,
    totalPages: Int,
    chapterLabel: String? = null,
    onBack: () -> Unit,
    onRetryDownload: () -> Unit,
    canRetry: Boolean,
    onOpenSettings: () -> Unit,
    liveReaders: Int,
    showLiveReaders: Boolean,
    hasPreviousChapter: Boolean,
    hasNextChapter: Boolean,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit
) {
    Box(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
            .padding(horizontal = 8.dp, vertical = 8.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                // UI-11: only the numeric counter is forced LTR; the Arabic
                // chapter label and live-count inherit the ambient direction.
                androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(stringResource(R.string.reader_page_counter, "$currentPage", "$totalPages"),
                        style = MaterialTheme.typography.bodyMedium, color = Color.White)
                }
                chapterLabel?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
                if (showLiveReaders) {
                    Text(stringResource(R.string.reader_live_count, liveReaders), style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.75f))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPreviousChapter, enabled = hasPreviousChapter) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.reader_previous), tint = Color.White)
                }
                IconButton(onClick = onNextChapter, enabled = hasNextChapter) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.reader_next), tint = Color.White)
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.settings), tint = Color.White)
                }
                if (canRetry) {
                    IconButton(onClick = onRetryDownload) {
                        Icon(Icons.Filled.Refresh, stringResource(R.string.retry_short), tint = Color.White)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSettingsSheet(
    state: ReaderUiState,
    onModeChange: (ReaderMode) -> Unit,
    onFitModeChange: (ReaderFitMode) -> Unit,
    onFilterChange: (ReaderImageFilter) -> Unit,
    onBrightnessChange: (Float) -> Unit,
    onIncognitoChange: (Boolean) -> Unit,
    onAutoNextChange: (Boolean) -> Unit,
    onLiveReadersChange: (Boolean) -> Unit,
    onReactionsChange: (Boolean) -> Unit,
    onDualPageChange: (Boolean) -> Unit,
    onWebtoonStitchChange: (Boolean) -> Unit,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onHapticsChange: (Boolean) -> Unit,
    onSmartPrefetchChange: (Boolean) -> Unit,
    onPageSpacingChange: (Int) -> Unit,
    onVolumeButtonChange: (Boolean) -> Unit,
    onDoubleTapZoomChange: (Boolean) -> Unit,
    onTapActionsChange: (TapAction, TapAction, TapAction) -> Unit,
    onShowPageNumberChange: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onToggleBookmark: () -> Unit,
    onEditNote: () -> Unit,
    onBrowseAnnotations: () -> Unit,
    communityEnabled: Boolean,
    onOpenComments: () -> Unit
) {
    var expandedSection by rememberSaveable { mutableStateOf<String?>("actions") }
    val rtlHorizontal = state.readerMode == ReaderMode.HORIZONTAL_RTL

    Column(
        Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.reader_settings), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

        // Quick Actions
        SectionHeader(stringResource(R.string.quick_actions_alt), "actions", expandedSection, { expandedSection = it }) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionButton(
                    modifier = Modifier.weight(1f),
                    icon = if (state.pageInChapter in state.bookmarkedPages) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                    label = stringResource(R.string.bookmark),
                    onClick = onToggleBookmark
                )
                ActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.Download,
                    label = stringResource(R.string.download),
                    onClick = onDownload,
                    enabled = !state.downloadInProgress
                )
                if (state.downloadInProgress) {
                    ActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Filled.Close,
                        label = stringResource(R.string.cancel),
                        onClick = onCancelDownload,
                        tint = MangaColors.Error
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.EditNote,
                    label = stringResource(R.string.note),
                    onClick = onEditNote
                )
                ActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.FormatListBulleted,
                    label = stringResource(R.string.bookmarks),
                    onClick = onBrowseAnnotations
                )
                if (communityEnabled) {
                    ActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Filled.Forum,
                        label = stringResource(R.string.discussion),
                        onClick = onOpenComments
                    )
                }
            }
        }

        // Reading Mode Section
        // v8 (#2): SegmentedButtons crushed Arabic labels into vertical
        // one-character-per-line boxes. Scrollable glass chips keep every
        // label on one line and match the design system.
        // RD-03: mode, image filter, brightness and page spacing share one
        // accordion section (the former filter/brightness/spacing sections).
        SectionHeader(stringResource(R.string.reading_mode), "mode", expandedSection, { expandedSection = it }) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReaderMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.readerMode == mode,
                        onClick = { onModeChange(mode) },
                        label = { Text(stringResource(mode.labelRes), maxLines = 1) },
                        shape = RoundedCornerShape(100.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReaderImageFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = state.imageFilter == filter,
                        onClick = { onFilterChange(filter) },
                        label = { Text(stringResource(filter.labelRes), maxLines = 1) },
                        shape = RoundedCornerShape(100.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.reader_fit_mode), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ReaderFitMode.entries.forEach { fit ->
                        FilterChip(
                            selected = state.fitMode == fit,
                            onClick = { onFitModeChange(fit) },
                            label = { Text(stringResource(fit.labelRes), maxLines = 1) },
                            shape = RoundedCornerShape(100.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Slider(value = state.brightness, onValueChange = onBrightnessChange, valueRange = 0.05f..1f)
            Text(stringResource(R.string.reader_brightness_percent, (state.brightness * 100).toInt()), color = MangaColors.Muted)
            Spacer(Modifier.height(12.dp))
            Slider(
                value = state.pageSpacing.toFloat(),
                onValueChange = { onPageSpacingChange(it.toInt()) },
                valueRange = 0f..30f,
                steps = 6
            )
            Text(stringResource(R.string.reader_page_spacing_dp, state.pageSpacing), color = MangaColors.Muted)
        }

        // Reading Options
        // RD-03: reading, overlays and display switches share one accordion
        // section (the former overlays/display sections).
        SectionHeader(stringResource(R.string.reading_options), "reading", expandedSection, { expandedSection = it }) {
            SwitchRow(stringResource(R.string.incognito), state.incognitoMode, onIncognitoChange)
            SwitchRow(stringResource(R.string.auto_next_chapter_alt), state.autoOpenNextChapter, onAutoNextChange)
            SwitchRow(stringResource(R.string.keep_screen_on), state.keepScreenOn, onKeepScreenOnChange)
            SwitchRow(stringResource(R.string.show_page_number), state.showPageNumber, onShowPageNumberChange)
            SwitchRow(stringResource(R.string.smart_preload), state.smartPrefetchEnabled, onSmartPrefetchChange)
            SwitchRow(stringResource(R.string.show_reader_count), state.showLiveReadersOverlay, onLiveReadersChange)
            SwitchRow(stringResource(R.string.show_interactions), state.showReactionOverlay, onReactionsChange)
            SwitchRow(stringResource(R.string.str_445), state.dualPageLandscape, onDualPageChange)
            SwitchRow(stringResource(R.string.str_280), state.webtoonAutoStitch, onWebtoonStitchChange)
        }

        // Gestures
        SectionHeader(stringResource(R.string.reader_gestures), "gestures", expandedSection, { expandedSection = it }) {
            SwitchRow(stringResource(R.string.str_287), state.volumeButtonPageTurn, onVolumeButtonChange)
            SwitchRow(stringResource(R.string.double_tap_zoom), state.doubleTapZoom, onDoubleTapZoomChange)
            SwitchRow(stringResource(R.string.haptic_feedback), state.hapticsEnabled, onHapticsChange)
            // Horizontal-mode tap zones (persisted ReaderSettings.tap*). Labels
            // always describe the physical tap side, in fixed Left/Centre/Right
            // order in every mode; only the bound slots mirror in
            // HORIZONTAL_RTL, because ReaderViewModel.onReaderTap mirrors
            // dispatch there (physical left -> tapRightAction, physical right
            // -> tapLeftAction). So the row labelled Left edits the slot that
            // fires on a physical left tap in every mode. Centre unaffected.
            TapActionRow(
                label = stringResource(R.string.tap_zone_left),
                selected = if (rtlHorizontal) state.tapRightAction else state.tapLeftAction,
                onSelect = { action ->
                    if (rtlHorizontal) onTapActionsChange(state.tapLeftAction, action, state.tapMiddleAction)
                    else onTapActionsChange(action, state.tapRightAction, state.tapMiddleAction)
                }
            )
            TapActionRow(
                label = stringResource(R.string.tap_zone_center),
                selected = state.tapMiddleAction,
                onSelect = { onTapActionsChange(state.tapLeftAction, state.tapRightAction, it) }
            )
            TapActionRow(
                label = stringResource(R.string.tap_zone_right),
                selected = if (rtlHorizontal) state.tapLeftAction else state.tapRightAction,
                onSelect = { action ->
                    if (rtlHorizontal) onTapActionsChange(action, state.tapRightAction, state.tapMiddleAction)
                    else onTapActionsChange(state.tapLeftAction, action, state.tapMiddleAction)
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TapActionRow(
    label: String,
    selected: TapAction,
    onSelect: (TapAction) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TapAction.entries.forEach { action ->
                FilterChip(
                    selected = selected == action,
                    onClick = { onSelect(action) },
                    label = { Text(stringResource(action.labelRes), maxLines = 1) },
                    shape = RoundedCornerShape(100.dp)
                )
            }
        }
    }
}

@Composable
private fun ActionButton(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: androidx.compose.ui.graphics.Color = MangaColors.OnSurface
) {
    OutlinedButton(
        modifier = modifier,
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = tint
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun SectionHeader(
    title: String,
    sectionKey: String,
    expandedSection: String?,
    onToggle: (String) -> Unit,
    content: @Composable () -> Unit
) {
    val isExpanded = expandedSection == sectionKey

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onToggle(if (isExpanded) "" else sectionKey) },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, color = MangaColors.OnSurface, fontWeight = FontWeight.SemiBold)
                Icon(
                    if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MangaColors.Muted
                )
            }
            if (isExpanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    // Row-level toggleable semantics: one focus target, correct Role for TalkBack.
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = MangaColors.OnSurface)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ReaderCommentsSheet(
    comments: List<CommunityComment>,
    collapseSpoilersByDefault: Boolean,
    isSignedIn: Boolean,
    commentText: String,
    onCommentTextChange: (String) -> Unit,
    spoiler: Boolean,
    onSpoilerChange: (Boolean) -> Unit,
    errorMessage: String?,
    commentPosting: Boolean,
    onSend: () -> Unit,
    onOpenCommunity: () -> Unit
) {
    val expandedSpoilers = remember { mutableStateListOf<String>() }
    // UI-06: the header stays put and only the comment list scrolls; the
    // composer is pinned below the list (lifted above the IME) instead of
    // scrolling away under 20 comments or hiding behind the keyboard.
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.str_230), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            TextButton(onClick = onOpenCommunity) { Text(stringResource(R.string.str_327)) }
        }
        Column(
            // M-2: cap the list so the sheet wraps content instead of being
            // forced to full height by the weighted child; fill = false lets
            // heightIn actually shrink it (a filled weight is measured at the
            // exact remaining height, which would defeat the cap).
            Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (comments.isEmpty()) {
                Text(stringResource(R.string.str_363), color = MangaColors.Muted)
            } else {
                comments.takeLast(20).forEach { comment ->
                    Card(colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer), shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(comment.authorName, color = MangaColors.OnSurface, fontWeight = FontWeight.SemiBold)
                            if (comment.spoiler && collapseSpoilersByDefault && comment.id !in expandedSpoilers) {
                                TextButton(onClick = { expandedSpoilers.add(comment.id) }) { Text(stringResource(R.string.community_show_spoiler)) }
                            } else {
                                Text(comment.text, color = MangaColors.OnSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        if (isSignedIn) {
            Column(
                Modifier.fillMaxWidth().imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(value = commentText, onValueChange = onCommentTextChange, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.add_comment)) })
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = spoiler, onCheckedChange = onSpoilerChange)
                        Text(stringResource(R.string.community_spoiler))
                    }
                    // L-7: disabled while a post is in flight so a double-tap
                    // cannot double-post before recomposition lands.
                    Button(onClick = onSend, enabled = !commentPosting && commentText.isNotBlank()) { Text(stringResource(R.string.community_send)) }
                }
                errorMessage?.let { msg ->
                    Text(msg, color = MangaColors.Error, style = MaterialTheme.typography.bodySmall)
                }
            }
        } else {
            // Guests: composer hidden — Firestore rules would reject the write anyway.
            Text(
                stringResource(R.string.reader_sign_in_to_participate),
                color = MangaColors.Muted,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun ReaderImageFilter.toColorFilter(): ColorFilter? {
    val matrix = when (this) {
        ReaderImageFilter.NONE, ReaderImageFilter.SMART_CROP -> return null
        ReaderImageFilter.GRAYSCALE -> ColorMatrix().apply { setToSaturation(0f) }
        ReaderImageFilter.SEPIA -> ColorMatrix(floatArrayOf(
            0.393f, 0.769f, 0.189f, 0f, 0f,
            0.349f, 0.686f, 0.168f, 0f, 0f,
            0.272f, 0.534f, 0.131f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ))
        ReaderImageFilter.HIGH_CONTRAST -> ColorMatrix(floatArrayOf(
            1.4f, 0f, 0f, 0f, -20f,
            0f, 1.4f, 0f, 0f, -20f,
            0f, 0f, 1.4f, 0f, -20f,
            0f, 0f, 0f, 1f, 0f
        ))
        ReaderImageFilter.WARM_TINT -> ColorMatrix(floatArrayOf(
            1.1f, 0.1f, 0f, 0f, 10f,
            0f, 1.0f, 0f, 0f, 5f,
            0f, 0f, 0.9f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ))
        ReaderImageFilter.COOL_TINT -> ColorMatrix(floatArrayOf(
            0.9f, 0f, 0.1f, 0f, 0f,
            0f, 1.0f, 0.1f, 0f, 0f,
            0f, 0.1f, 1.1f, 0f, 10f,
            0f, 0f, 0f, 1f, 0f
        ))
        ReaderImageFilter.OLED_BLACK -> ColorMatrix(floatArrayOf(
            1.2f, 0f, 0f, 0f, -30f,
            0f, 1.2f, 0f, 0f, -30f,
            0f, 0f, 1.2f, 0f, -30f,
            0f, 0f, 0f, 1f, 0f
        ))
    }
    return ColorFilter.colorMatrix(matrix)
}

// ─── Bottom Bar ───────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderBottomBar(
    currentPage: Int,
    totalPages: Int,
    showPageNumber: Boolean,
    onPageSelected: (Int) -> Unit,
    commentCount: Int? = null,
    onOpenComments: (() -> Unit)? = null
) {
    if (totalPages == 0) return
    Column(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Slider(
            value = currentPage.toFloat(),
            onValueChange = { onPageSelected(it.toInt()) },
            valueRange = 0f..(totalPages - 1).toFloat(),
            steps = 0,
            colors = SliderDefaults.colors(
                thumbColor = MangaColors.Primary,
                activeTrackColor = MangaColors.Primary,
                inactiveTrackColor = Color(0x55FFFFFF)
            )
        )
        val commentsCount = commentCount
        val openComments = onOpenComments
        if (showPageNumber || (commentsCount != null && openComments != null)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showPageNumber) {
                    // UI-09: labels inherit the ambient direction so page 1
                    // sits at the same end as the slider thumb in RTL.
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${currentPage + 1}", style = MaterialTheme.typography.labelSmall, color = Color.White)
                        Text("$totalPages", style = MaterialTheme.typography.labelSmall, color = Color(0x88FFFFFF))
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (commentsCount != null && openComments != null) {
                    IconButton(onClick = openComments) {
                        BadgedBox(
                            badge = {
                                if (commentsCount > 0) {
                                    Badge(containerColor = MangaColors.Error) {
                                        Text(if (commentsCount > 99) "99+" else "$commentsCount")
                                    }
                                }
                            }
                        ) {
                            Icon(
                                Icons.Filled.Forum,
                                contentDescription = stringResource(R.string.discussion),
                                tint = Color.White
                            )
                        }
                    }
                }
            }
        }
    }
}

// ─── Loading / Error States ───────────────────────────────────────────────────

@Composable
internal fun ReaderLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = MangaColors.Primary, strokeWidth = 3.dp)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.loading_chapter),
                style = MaterialTheme.typography.bodyMedium, color = MangaColors.OnSurfaceVariant)
        }
    }
}

@Composable
private fun ReaderError(message: String, onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Icon(Icons.Filled.ErrorOutline, null, tint = MangaColors.Muted, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.str_333), style = MaterialTheme.typography.titleMedium, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(message, style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            OutlinedButton(onClick = onBack,
                border = androidx.compose.foundation.BorderStroke(1.dp, MangaColors.OutlineVariant),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.back))
            }
        }
    }
}

@Composable
private fun ReaderCloudflareError(domain: String, onBack: () -> Unit, onSolve: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Icon(Icons.Filled.Shield, null, tint = MangaColors.Muted, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.search_cloudflare_required), style = MaterialTheme.typography.titleMedium, color = Color.White)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.fmt_062, domain), style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
            Spacer(Modifier.height(18.dp))
            Button(onClick = onSolve) { Text(stringResource(R.string.str_326)) }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onBack) { Text(stringResource(R.string.back)) }
        }
    }
}
