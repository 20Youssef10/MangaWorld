package com.exapps.mangaworld.presentation.navigation

import android.content.Context
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.*
import androidx.navigation.compose.*
import androidx.compose.runtime.remember
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.exapps.mangaworld.presentation.browse.BrowseScreen
import com.exapps.mangaworld.presentation.cloud.CloudSyncScreen
import com.exapps.mangaworld.presentation.community.CommunityChatScreen
import com.exapps.mangaworld.presentation.community.ModerationDashboardScreen
import com.exapps.mangaworld.presentation.community.CommunityRepliesScreen
import com.exapps.mangaworld.presentation.community.CommunityScreen
import com.exapps.mangaworld.presentation.detail.MangaDetailScreen
import com.exapps.mangaworld.presentation.detail.DetailShimmer
import com.exapps.mangaworld.presentation.reader.ReaderLoading
import com.exapps.mangaworld.presentation.diagnostics.DiagnosticsScreen
import com.exapps.mangaworld.presentation.downloads.DownloadsScreen
import com.exapps.mangaworld.presentation.home.HomeScreen
import com.exapps.mangaworld.presentation.library.LibraryScreen
import com.exapps.mangaworld.presentation.latest.LatestUpdatesScreen
import com.exapps.mangaworld.presentation.localstorage.LocalStorageScreen
import com.exapps.mangaworld.presentation.notifications.NotificationCenterScreen
import com.exapps.mangaworld.presentation.profile.PublicProfileScreen
import com.exapps.mangaworld.presentation.profile.UserProfileScreen
import com.exapps.mangaworld.presentation.profile.UserListsScreen
import com.exapps.mangaworld.presentation.reader.ReaderScreen
import com.exapps.mangaworld.presentation.reader.slugOf
import com.exapps.mangaworld.presentation.theme.Anim
import com.exapps.mangaworld.presentation.search.SearchScreen
import com.exapps.mangaworld.presentation.settings.SettingsScreen
import com.exapps.mangaworld.presentation.stats.ReadingStatsScreen
import com.exapps.mangaworld.presentation.collections.CollectionsScreen
import com.exapps.mangaworld.presentation.goals.GoalsScreen
import com.exapps.mangaworld.presentation.more.MoreScreen
import com.exapps.mangaworld.presentation.sources.SourcesScreen
import com.exapps.mangaworld.presentation.sources.SourceBrowseScreen
import com.exapps.mangaworld.presentation.localstorage.LocalMangaDetailScreen
import com.exapps.mangaworld.presentation.localstorage.ImportMangaScreen
import com.exapps.mangaworld.presentation.suggestions.SuggestionsScreen
import com.exapps.mangaworld.presentation.auth.login.LoginScreen
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.rememberCoroutineScope
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.exapps.mangaworld.presentation.auth.getGoogleIdToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

sealed class Screen(val route: String) {
    object Home        : Screen("home")
    object Browse      : Screen("browse")
    object Search      : Screen("search") {
        fun createRoute(query: String = ""): String =
            if (query.isBlank()) "search"
            else "search?query=${java.net.URLEncoder.encode(query, "UTF-8")}"
    }
    object Library     : Screen("library")
    object Settings    : Screen("settings")
    object ProfileSettings : Screen("profile_settings")
    object Diagnostics : Screen("diagnostics")
    object CloudSync : Screen("cloud_sync")
    object Profile : Screen("profile")
    object Notifications : Screen("notifications")
    object CommunityChat : Screen("community_chat?roomId={roomId}&title={title}") {
        fun createRoute(roomId: String, title: String): String =
            "community_chat?roomId=${java.net.URLEncoder.encode(roomId, "UTF-8")}&title=${java.net.URLEncoder.encode(title, "UTF-8")}"
    }
    object UserLists : Screen("user_lists")
    object PublicProfile : Screen("public_profile/{userId}") {
        fun createRoute(userId: String) = "public_profile/$userId"
    }
    object ModerationDashboard : Screen("moderation_dashboard")
    object Downloads   : Screen("downloads")
    object LocalStorage: Screen("local_storage")
    object LatestUpdates : Screen("latest_updates")
    object ReadingStats : Screen("reading_stats")
    object Collections : Screen("collections/{collectionId}") {
        fun createRoute(collectionId: String = "") = "collections/$collectionId"
    }
    object CollectionDetail : Screen("collection_detail/{collectionId}") {
        fun createRoute(collectionId: String) = "collection_detail/$collectionId"
    }
    object Goals : Screen("goals")
    object More : Screen("more")
    object Sources : Screen("sources")
    object SourceBrowse : Screen("source_browse/{sourceId}") {
        fun createRoute(sourceId: String) = "source_browse/$sourceId"
    }
    object LocalMangaDetail : Screen("local_manga_detail/{mangaId}") {
        fun createRoute(mangaId: String) = "local_manga_detail/$mangaId"
    }
    object ImportManga : Screen("import_manga")
    object Suggestions : Screen("suggestions")
    object Login : Screen("login")
    object SignUp : Screen("signup")
    object ForgotPassword : Screen("forgot_password")
    object Community : Screen("community/{sourceId}/{mangaId}/{slug}?chapterUrl={chapterUrl}&commentId={commentId}") {
        fun createRoute(sourceId: String, mangaId: String, slug: String, chapterUrl: String? = null, commentId: String? = null): String {
            val encoded = chapterUrl?.let { java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            val encodedComment = commentId?.let { java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            return "community/$sourceId/$mangaId/$slug?chapterUrl=$encoded&commentId=$encodedComment"
        }
    }
    object CommunityReplies : Screen("community_replies/{sourceId}/{mangaId}/{slug}/{rootId}?chapterUrl={chapterUrl}&reviewId={reviewId}") {
        fun createRoute(
            sourceId: String,
            mangaId: String,
            slug: String,
            rootId: String,
            chapterUrl: String? = null,
            reviewId: String? = null
        ): String {
            val encodedChapterUrl = chapterUrl?.let { java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            val encodedReviewId = reviewId?.let { java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            return "community_replies/$sourceId/$mangaId/$slug/$rootId?chapterUrl=$encodedChapterUrl&reviewId=$encodedReviewId"
        }
    }
    object Detail : Screen("detail/{sourceId}/{slug}") {
        fun createRoute(sourceId: String, slug: String) = "detail/$sourceId/$slug"
    }
    object Reader : Screen("reader/{sourceId}/{mangaId}/{chapterUrl}") {
        fun createRoute(sourceId: String, mangaId: String, chapterUrl: String) =
            "reader/$sourceId/$mangaId/${java.net.URLEncoder.encode(chapterUrl, "UTF-8")}"
    }
    object ReaderDeepLink : Screen("reader_deep_link?sourceId={sourceId}&mangaId={mangaId}&chapterUrl={chapterUrl}")
}

val bottomNavItems: List<Triple<Screen, Int, ImageVector>> = listOf(
    Triple(Screen.Home,         R.string.home,     Icons.Filled.Home),
    Triple(Screen.Browse,       R.string.browse,         Icons.Filled.GridView),
    Triple(Screen.Search,       R.string.search,          Icons.Filled.Search),
    Triple(Screen.Library,      R.string.library_section_title,      Icons.Filled.BookmarkBorder),
    Triple(Screen.More,         R.string.more_title,       Icons.Filled.MoreHoriz),
)

/**
 * UI-15/VM-04: a malformed percent escape in the exported reader deep link
 * (`%ZZ`, trailing `%`) throws IllegalArgumentException from URLDecoder
 * during composition — before any host trust check can run. Return null
 * instead so callers can bail out safely. Non-suspend: plain try/catch.
 */
private fun decodeChapterUrlOrNull(raw: String?): String? =
    try {
        java.net.URLDecoder.decode(raw ?: "", "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }

@Composable
fun MangaNavGraph(
    navController: NavHostController,
    setFacebookCallbackManager: (com.facebook.CallbackManager) -> Unit,
    isSignedIn: Boolean
) {
    // FE-01: hoisted for the notification-click route below, which must
    // resolve a stored mangaId's KNOWN source prefix (registry ∪ legacy
    // set) instead of splitting on the first underscore — a source id may
    // legally contain `_`, and first-underscore splitting truncates its slug.
    val sourceRegistry = rememberSourceRegistry()
    NavHost(
        navController = navController,
        startDestination = Screen.Home.route,
        enterTransition  = { fadeIn(tween(Anim.screenEnter)) + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(Anim.screenEnter)) },
        exitTransition   = { fadeOut(tween(Anim.screenExit)) + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Start, tween(Anim.screenExit)) },
        popEnterTransition  = { fadeIn(tween(Anim.screenEnter)) + slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(Anim.screenEnter)) },
        popExitTransition   = { fadeOut(tween(Anim.screenExit)) + slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, tween(Anim.screenExit)) }
    ) {
        composable(
            route = Screen.Home.route,
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://screen/home" })
        ) {
            HomeScreen(
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) },
                onSeeAllLatest = { navController.navigate(Screen.LatestUpdates.route) },
                onReadChapter = { src, mangaId, chapterUrl ->
                    navController.navigate(Screen.Reader.createRoute(src, mangaId, chapterUrl))
                },
                onOpenProfile = { navController.navigate(Screen.Profile.route) },
                onOpenNotifications = { navController.navigate(Screen.Notifications.route) },
                onOpenSearch = { navController.navigate(Screen.Search.route) }
            )
        }
        composable(Screen.Browse.route) {
            BrowseScreen(
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) }
            )
        }
        composable(
            // Screen.Search.route stays the bare "search" so every existing
            // navigate(Screen.Search.route) caller (bottom bar, Home) resolves
            // to this destination with the query arg at its default; the
            // pattern form is what carries an optional seeded query.
            route = "search?query={query}",
            arguments = listOf(
                navArgument("query") { type = NavType.StringType; defaultValue = "" }
            ),
            deepLinks = listOf(
                navDeepLink { uriPattern = "mangaworld://screen/search" },
                navDeepLink { uriPattern = "mangaworld://screen/search?query={query}" }
            )
        ) {
            SearchScreen(
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) }
            )
        }
        composable(Screen.Library.route) {
            LibraryScreen(
                // Imported history entries carry sourceId "imported"/"local" —
                // they open the local detail screen, never an online source.
                onMangaClick = { src, slug ->
                    if (BuiltinSourceIds.isLocal(src)) {
                        navController.navigate(Screen.LocalMangaDetail.createRoute(slug))
                    } else {
                        navController.navigate(Screen.Detail.createRoute(src, slug))
                    }
                },
                onBrowseClick = { navController.navigate(Screen.Browse.route) }
            )
        }
        composable(Screen.Profile.route) {
            UserProfileScreen(
                onOpenCloudSync = { navController.navigate(Screen.CloudSync.route) },
                onOpenDiagnostics = { navController.navigate(Screen.Diagnostics.route) },
                onOpenNotifications = { navController.navigate(Screen.Notifications.route) },
                onOpenLists = { navController.navigate(Screen.UserLists.route) },
                onOpenModeration = { navController.navigate(Screen.ModerationDashboard.route) },
                onOpenReadingStats = { navController.navigate(Screen.ReadingStats.route) },
                onOpenProfileSettings = { navController.navigate(Screen.ProfileSettings.route) },
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) },
                onBack = { navController.popBackStack() },
                isSignedIn = isSignedIn
            )
        }
        composable(Screen.UserLists.route) {
            UserListsScreen(
                onBack = { navController.popBackStack() },
                onItemClick = { sourceId, slug -> navController.navigate(Screen.Detail.createRoute(sourceId, slug)) }
            )
        }
        composable(
            Screen.PublicProfile.route,
            arguments = listOf(navArgument("userId") { type = NavType.StringType }),
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://screen/profile/{userId}" })
        ) {
            PublicProfileScreen(
                onBack = { navController.popBackStack() },
                onItemClick = { sourceId, slug -> navController.navigate(Screen.Detail.createRoute(sourceId, slug)) }
            )
        }
        composable(Screen.Notifications.route) {
            NotificationCenterScreen(
                onBack = { navController.popBackStack() },
                onOpenProfile = { userId -> navController.navigate(Screen.PublicProfile.createRoute(userId)) },
                onNotificationClick = { item ->
                    // FOLLOW carries no manga — route to the follower's profile.
                    // Legacy follow docs (no targetUid) are read-and-stay: opening
                    // a detail screen with a blank slug is the old error screen.
                    if (item.type == "follow") {
                        val target = item.targetUid
                        if (target != null) navController.navigate(Screen.PublicProfile.createRoute(target))
                        return@NotificationCenterScreen
                    }
                    val mangaId = item.mangaId
                    if (mangaId.isNullOrBlank()) return@NotificationCenterScreen
                    // Imported/local entries store the full mangaId (imported_xxx) —
                    // routing them through substring parsing would strip the prefix
                    // and land on a blank detail screen.
                    if (mangaId.startsWith("imported_") || mangaId.startsWith("local_")) {
                        navController.navigate(Screen.Detail.createRoute("local", mangaId))
                    } else {
                        // FE-01: resolve the source by KNOWN prefix (longest
                        // match over the legacy set ∪ live registry), then
                        // strip exactly that prefix via slugOf. The
                        // notification item carries no sourceId of its own,
                        // so when no known id prefixes the mangaId the source
                        // is genuinely unknown here: keep the FULL mangaId as
                        // the slug (legacy "azora" fallback source) rather
                        // than splitting on the first underscore and silently
                        // truncating an underscore-bearing source's slug.
                        val knownIds = BuiltinSourceIds.ALL +
                            sourceRegistry.allDescriptors().map { it.id.value }
                        val sourceId = knownIds
                            .filter { mangaId.startsWith("${it}_") }
                            .maxByOrNull { it.length }
                        if (sourceId != null && BuiltinSourceIds.isLocal(sourceId)) {
                            navController.navigate(Screen.Detail.createRoute("local", mangaId))
                        } else {
                            navController.navigate(
                                Screen.Detail.createRoute(
                                    sourceId ?: "azora",
                                    if (sourceId != null) slugOf(mangaId, sourceId) else mangaId
                                )
                            )
                        }
                    }
                }
            )
        }
        composable(Screen.ModerationDashboard.route) {
            ModerationDashboardScreen(onBack = { navController.popBackStack() })
        }
        composable(
            route = Screen.CommunityChat.route,
            arguments = listOf(
                navArgument("roomId") { type = NavType.StringType; defaultValue = "global" },
                navArgument("title") { type = NavType.StringType; defaultValue = "live_chat" }
            )
        ) { back ->
            // roomId/title are reserved for the chat screen's future room switcher;
            // nothing consumes them today, so skip decoding entirely (M-review).
            CommunityChatScreen(
                onBack = { navController.popBackStack() },
                isSignedIn = isSignedIn,
                onOpenProfile = { userId -> navController.navigate(Screen.PublicProfile.createRoute(userId)) }
            )
        }
        composable(Screen.Settings.route)    {
            SettingsScreen(
                onOpenDiagnostics = { navController.navigate(Screen.Diagnostics.route) }
            )
        }
        composable(Screen.Diagnostics.route) {
            DiagnosticsScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.ProfileSettings.route) {
            com.exapps.mangaworld.presentation.profile.ProfileSettingsScreen(
                onBack = { navController.popBackStack() },
                onSignedOut = { navController.navigate(Screen.Home.route) { popUpTo(Screen.Home.route) { inclusive = true } } },
                onOpenCloudSync = { navController.navigate(Screen.CloudSync.route) },
                onOpenSources = { navController.navigate(Screen.Sources.route) },
                setFacebookCallbackManager = setFacebookCallbackManager
            )
        }
        composable(Screen.CloudSync.route) {
            CloudSyncScreen(
                onBack = { navController.popBackStack() },
                onSignedOut = { navController.navigate(Screen.Home.route) { popUpTo(Screen.Home.route) { inclusive = true } } }
            )
        }
        composable(
            route = Screen.Downloads.route,
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://screen/downloads" })
        ) { DownloadsScreen(onBack = { navController.popBackStack() }) }
        composable(
            route = Screen.LatestUpdates.route,
            deepLinks = listOf(
                navDeepLink { uriPattern = "mangaworld://screen/latest_updates" },
                navDeepLink { uriPattern = "mangaworld://screen/latest-updates" }
            )
        ) {
            LatestUpdatesScreen(
                onBack = { navController.popBackStack() },
                onOpenChapter = { src, mangaId, chapterUrl ->
                    navController.navigate(Screen.Reader.createRoute(src, mangaId, chapterUrl))
                }
            )
        }
        composable(Screen.LocalStorage.route) {
            LocalStorageScreen(
                onMangaClick = { src, slug ->
                    if (BuiltinSourceIds.isLocal(src)) {
                        // Imported manga → use the regular detail screen which loads from local disk
                        navController.navigate(Screen.Detail.createRoute("local", slug))
                    } else {
                        navController.navigate(Screen.Detail.createRoute(src, slug))
                    }
                },
                onImportManga = { navController.navigate(Screen.ImportManga.route) }
            )
        }
        composable(Screen.ReadingStats.route) {
            ReadingStatsScreen(
                onBack = { navController.popBackStack() }
            )
        }
        composable(
            route = Screen.Collections.route,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType; defaultValue = "" }
            )
        ) {
            CollectionsScreen(
                onBack = { navController.popBackStack() },
                onCollectionClick = { id -> navController.navigate(Screen.CollectionDetail.createRoute(id)) }
            )
        }
        composable(
            route = Screen.CollectionDetail.route,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType }
            )
        ) { back ->
            val collectionId = back.arguments?.getString("collectionId") ?: return@composable
            com.exapps.mangaworld.presentation.collections.CollectionDetailScreen(
                collectionId = collectionId,
                onBack = { navController.popBackStack() },
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) }
            )
        }
        composable(Screen.Goals.route) {
            GoalsScreen(
                onBack = { navController.popBackStack() }
            )
        }
        composable(Screen.More.route) {
            MoreScreen(
                onOpenDownloads = { navController.navigate(Screen.Downloads.route) },
                onOpenLocalStorage = { navController.navigate(Screen.LocalStorage.route) },
                onOpenReadingStats = { navController.navigate(Screen.ReadingStats.route) },
                onOpenGoals = { navController.navigate(Screen.Goals.route) },
                onOpenSources = { navController.navigate(Screen.Sources.route) },
                onOpenSettings = { navController.navigate(Screen.Settings.route) },
                onOpenSuggestions = { navController.navigate(Screen.Suggestions.route) },
                onOpenProfile = { navController.navigate(Screen.Profile.route) },
                onOpenModeration = { navController.navigate(Screen.ModerationDashboard.route) },
                isSignedIn = isSignedIn
            )
        }
        composable(Screen.Sources.route) {
            SourcesScreen(
                onBack = { navController.popBackStack() },
                onSourceClick = { sourceId ->
                    navController.navigate(Screen.SourceBrowse.createRoute(sourceId))
                }
            )
        }
        composable(
            route = Screen.SourceBrowse.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType }
            ),
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://screen/source_browse/{sourceId}" })
        ) { back ->
            val sourceId = back.arguments?.getString("sourceId") ?: return@composable
            SourceBrowseScreen(
                sourceId = sourceId,
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) },
                onBack = { navController.popBackStack() }
            )
        }
        composable(
            route = Screen.LocalMangaDetail.route,
            arguments = listOf(
                navArgument("mangaId") { type = NavType.StringType }
            )
        ) { back ->
            val mangaId = back.arguments?.getString("mangaId") ?: return@composable
            LocalMangaDetailScreen(
                mangaId = mangaId,
                onBack = { navController.popBackStack() },
                onReadChapter = { id, chapterUrl ->
                    navController.navigate(Screen.Reader.createRoute("local", id, chapterUrl))
                }
            )
        }
        composable(Screen.ImportManga.route) {
            ImportMangaScreen(
                onBack = { navController.popBackStack() },
                onImportComplete = { navController.popBackStack() }
            )
        }
        composable(
            route = Screen.Suggestions.route,
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://screen/suggestions" })
        ) {
            SuggestionsScreen(
                onBack = { navController.popBackStack() },
                onMangaClick = { src, slug -> navController.navigate(Screen.Detail.createRoute(src, slug)) }
            )
        }
        composable(Screen.Login.route) {
            val viewModel: com.exapps.mangaworld.presentation.auth.LoginViewModel = hiltViewModel()
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val context = LocalContext.current

            // Shared Google/Facebook wiring — was duplicated between login & sign-up.
            val launchGoogleSignIn = SocialAuthEffects(
                viewModel = viewModel,
                setFacebookCallbackManager = setFacebookCallbackManager
            ) {
                navController.navigate(Screen.Home.route) {
                    popUpTo(Screen.Login.route) { inclusive = true }
                }
            }

            LoginScreen(
                email = state.email,
                password = state.password,
                isLoading = state.isLoading,
                errorMessage = state.error,
                onEmailChanged = viewModel::onEmailChanged,
                onPasswordChanged = viewModel::onPasswordChanged,
                onLoginClick = viewModel::signInWithEmail,
                onGoogleSignInClick = launchGoogleSignIn,
                onFacebookLoginClick = { launchFacebookLogin(context) },
                onForgotPasswordClick = { navController.navigate(Screen.ForgotPassword.route) },
                onSignUpClick = { navController.navigate(Screen.SignUp.route) }
            )
        }
        composable(Screen.SignUp.route) {
            val viewModel: com.exapps.mangaworld.presentation.auth.LoginViewModel = hiltViewModel()
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val signUpContext = LocalContext.current

            val launchGoogleSignIn = SocialAuthEffects(
                viewModel = viewModel,
                setFacebookCallbackManager = setFacebookCallbackManager
            ) {
                navController.navigate(Screen.Home.route) {
                    popUpTo(Screen.Login.route) { inclusive = true }
                }
            }

            com.exapps.mangaworld.presentation.auth.signup.SignUpScreen(
                onBack = { navController.popBackStack() },
                onSignUp = viewModel::signUpWithEmail,
                onGoogleSignInClick = launchGoogleSignIn,
                onFacebookLoginClick = { launchFacebookLogin(signUpContext) },
                isLoading = state.isLoading,
                error = state.error
            )
        }
        composable(Screen.ForgotPassword.route) {
            val viewModel: com.exapps.mangaworld.presentation.auth.LoginViewModel = hiltViewModel()
            val state by viewModel.uiState.collectAsStateWithLifecycle()

            com.exapps.mangaworld.presentation.auth.forgotpassword.ForgotPasswordScreen(
                onBack = { navController.popBackStack() },
                isLoading = state.isLoading,
                error = state.error,
                onSendReset = viewModel::sendPasswordReset,
                passwordResetSent = state.passwordResetSent,
                onDismissSuccess = { viewModel.clearPasswordResetSent() }
            )
        }
        composable(
            route = Screen.Detail.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType },
                navArgument("slug")     { type = NavType.StringType }
            ),
            deepLinks = listOf(navDeepLink { uriPattern = "mangaworld://manga/{sourceId}/{slug}" })
        ) { back ->
            val sourceId = back.arguments?.getString("sourceId") ?: return@composable
            val slug     = back.arguments?.getString("slug") ?: return@composable
            // Local/imported manga has no online source entry — the raw sourceId
            // drives the disk path. Unknown online ids still blank (never fallback).
            val registry = rememberSourceRegistry()
            // Wave 2 (H1 latch): revision + bootstrap-settled are collected
            // BEFORE the guard so async boot registration recomposes this
            // destination instead of latching blank forever. Frozen-legacy
            // ids compose immediately (the VM's unavailable-source
            // error+retry covers the brief unregistered window); unknown
            // ids show honest loading until bootstrap settles, then keep
            // today's blank fallback.
            val bootstrapSettled by rememberBundledPluginLoader().bootstrapSettled.collectAsStateWithLifecycle()
            val registryRevision by registry.revision.collectAsStateWithLifecycle()
            val liveIds = remember(registryRevision) { registry.scraperMap().keys }
            val isLocalDetail = BuiltinSourceIds.isLocal(sourceId) || slug.startsWith("imported_")
            if (!isLocalDetail && sourceId !in liveIds && !BuiltinSourceIds.isBuiltin(sourceId)) {
                if (!bootstrapSettled) DetailShimmer()
                return@composable
            }
            val source = SourceId(sourceId)
            MangaDetailScreen(
                source = source, slug = slug,
                rawSourceId = if (isLocalDetail) "local" else sourceId,
                onChapterClick = { chapterUrl, mangaId ->
                    navController.navigate(Screen.Reader.createRoute(sourceId, mangaId, chapterUrl))
                },
                onOpenCommunity = { mangaId ->
                    navController.navigate(Screen.Community.createRoute(sourceId, mangaId, slug))
                },
                onOpenChapterCommunity = { mangaId, chapterUrl ->
                    navController.navigate(Screen.Community.createRoute(sourceId, mangaId, slug, chapterUrl))
                },
                onOpenOtherSource = { otherSourceId, otherSlug ->
                    navController.navigate(Screen.Detail.createRoute(otherSourceId, otherSlug))
                },
                onBack = { navController.popBackStack() }
            )
        }
        composable(
            Screen.Reader.route,
            arguments = listOf(
                navArgument("sourceId")   { type = NavType.StringType },
                navArgument("mangaId")    { type = NavType.StringType },
                navArgument("chapterUrl") { type = NavType.StringType }
            )
        ) { back ->
            val sourceId   = back.arguments?.getString("sourceId") ?: return@composable
            val mangaId    = back.arguments?.getString("mangaId") ?: return@composable
            val registry = rememberSourceRegistry()
            // Wave 2 (H1): reactive guard — see the Detail route above.
            val bootstrapSettled by rememberBundledPluginLoader().bootstrapSettled.collectAsStateWithLifecycle()
            val registryRevision by registry.revision.collectAsStateWithLifecycle()
            val liveIds = remember(registryRevision) { registry.scraperMap().keys }
            val isImported = mangaId.startsWith("imported_") || BuiltinSourceIds.isLocal(sourceId)
            if (!isImported && sourceId !in liveIds && !BuiltinSourceIds.isBuiltin(sourceId)) {
                if (!bootstrapSettled) ReaderLoading()
                return@composable
            }
            val source = SourceId(sourceId)
            // UI-20: known-prefix slug strip via the tested helper (the
            // imported branch keeps the full id — slugOf would strip an
            // "imported_"/"local_" prefix the local detail screen needs).
            val slug = if (isImported) mangaId else slugOf(mangaId, sourceId)
            // Single exit path shared by onBack and the decode-failure bail
            // below: pop back to the existing Detail entry so its
            // scroll/state survives; only readers with no Detail in the stack
            // fall back to navigating there (imported manga has no online
            // Detail — UI-03 residual).
            val exitReader: () -> Unit = {
                if (!navController.popBackStack()) {
                    navController.navigate(
                        if (isImported) Screen.LocalMangaDetail.createRoute(mangaId)
                        else Screen.Detail.createRoute(sourceId, slug)
                    ) {
                        popUpTo(Screen.Home.route)
                    }
                }
            }
            // UI-15/VM-04 + L-5: malformed percent-encoding must not crash
            // composition, and must not strand the user on a blank dead-end —
            // exit via the shared path instead of returning empty.
            val chapterUrl = decodeChapterUrlOrNull(back.arguments?.getString("chapterUrl"))
            if (chapterUrl == null) {
                LaunchedEffect(sourceId, mangaId) { exitReader() }
                return@composable
            }
            ReaderScreen(
                source = source, mangaId = mangaId,
                chapterUrl = chapterUrl,
                communityEnabled = !isImported,
                isSignedIn = isSignedIn,
                onBack = exitReader,
                onOpenCommunity = if (isImported) {
                    { /* imported manga has no community */ }
                } else {
                    { navController.navigate(Screen.Community.createRoute(sourceId, mangaId, slugOf(mangaId, sourceId), chapterUrl)) }
                }
            )
        }
        composable(
            route = Screen.ReaderDeepLink.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType },
                navArgument("mangaId") { type = NavType.StringType },
                navArgument("chapterUrl") { type = NavType.StringType }
            ),
            deepLinks = listOf(
                navDeepLink {
                    uriPattern = "mangaworld://reader?sourceId={sourceId}&mangaId={mangaId}&chapterUrl={chapterUrl}"
                }
            )
        ) { back ->
            val sourceId = back.arguments?.getString("sourceId") ?: return@composable
            val mangaId = back.arguments?.getString("mangaId") ?: return@composable
            val registry = rememberSourceRegistry()
            // Wave 2 (H1): reactive guard — see the Detail route above.
            val bootstrapSettled by rememberBundledPluginLoader().bootstrapSettled.collectAsStateWithLifecycle()
            val registryRevision by registry.revision.collectAsStateWithLifecycle()
            val liveIds = remember(registryRevision) { registry.scraperMap().keys }
            val isImported = mangaId.startsWith("imported_") || BuiltinSourceIds.isLocal(sourceId)
            if (!isImported && sourceId !in liveIds && !BuiltinSourceIds.isBuiltin(sourceId)) {
                if (!bootstrapSettled) ReaderLoading()
                return@composable
            }
            val source = SourceId(sourceId)
            // UI-20: known-prefix slug strip via the tested helper (imported
            // branch keeps the full id — see the Reader route above).
            val slug = if (isImported) mangaId else slugOf(mangaId, sourceId)

            // UI-15/VM-04: malformed percent-encoding must not crash
            // composition — bail out to the detail screen instead.
            val chapterUrl = decodeChapterUrlOrNull(back.arguments?.getString("chapterUrl"))
            if (chapterUrl == null) {
                LaunchedEffect(sourceId, slug, mangaId) {
                    navController.navigate(
                        if (isImported) Screen.LocalMangaDetail.createRoute(mangaId)
                        else Screen.Detail.createRoute(sourceId, slug)
                    ) {
                        popUpTo(Screen.Home.route)
                        launchSingleTop = true
                    }
                }
                return@composable
            }

            // Deep links are exported — an attacker-supplied chapterUrl must not
            // make the app fetch arbitrary hosts through the scraper pipeline.
            // Imported chapters are local dir names (never absolute URLs) — skip
            // the host check for them.
            val descriptor = registry.descriptorFor(sourceId)
            // FE-08: gate against the descriptor's full effective host set
            // (declared hosts + base host), not the base host alone — a
            // declared API/CDN subdomain chapter URL is legitimate.
            val trustedHosts = descriptor?.effectiveHosts
            // Deep-link bounce fix: trustedHosts == null means the registry
            // has not (yet) produced this source's descriptor — e.g. boot
            // resume still registering plugins on a cold deep link, or the
            // registration swapped between the isKnown check above and this
            // read. That is a loading state, not an attack: render nothing
            // and do NOT navigate. Only a KNOWN host set that rejects the
            // chapter host bounces to Detail.
            if (!isImported && trustedHosts == null) {
                // Wave 2: honest loading while boot resume is still in flight
                // (the settled-and-still-null case keeps today's no-navigate
                // blank above).
                if (!bootstrapSettled) ReaderLoading()
                return@composable
            }
            val isUntrusted = !isImported && trustedHosts != null &&
                !isTrustedChapterHost(chapterUrl, trustedHosts)
            // UI-04: redirect from an effect (never during composition) and
            // render nothing while untrusted.
            LaunchedEffect(sourceId, slug, chapterUrl, trustedHosts) {
                if (isUntrusted) {
                    navController.navigate(Screen.Detail.createRoute(sourceId, slug)) {
                        popUpTo(Screen.Home.route)
                        launchSingleTop = true
                    }
                }
            }
            if (isUntrusted) return@composable

            ReaderScreen(
                source = source,
                mangaId = mangaId,
                chapterUrl = chapterUrl,
                communityEnabled = !isImported,
                isSignedIn = isSignedIn,
                onBack = {
                    if (!navController.popBackStack()) {
                        // UI-03 residual: imported manga has no online Detail.
                        navController.navigate(
                            if (isImported) Screen.LocalMangaDetail.createRoute(mangaId)
                            else Screen.Detail.createRoute(sourceId, slug)
                        ) {
                            popUpTo(Screen.Home.route)
                        }
                    }
                },
                onOpenCommunity = if (isImported) {
                    { /* imported manga has no community */ }
                } else {
                    { navController.navigate(Screen.Community.createRoute(sourceId, mangaId, slugOf(mangaId, sourceId), chapterUrl)) }
                }
            )
        }
        composable(
            route = Screen.Community.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType },
                navArgument("mangaId") { type = NavType.StringType },
                navArgument("slug") { type = NavType.StringType },
                navArgument("chapterUrl") { type = NavType.StringType; nullable = true; defaultValue = "" },
                navArgument("commentId") { type = NavType.StringType; nullable = true; defaultValue = "" }
            )
        ) {
            val mangaId = it.arguments?.getString("mangaId") ?: "global"
            // Raw id fallback — a localized string must never become a data slug.
            val slug = it.arguments?.getString("slug") ?: mangaId
            val sourceId = it.arguments?.getString("sourceId") ?: return@composable
            CommunityScreen(
                isSignedIn = isSignedIn,
                onBack = { navController.popBackStack() },
                onOpenChat = { navController.navigate(Screen.CommunityChat.createRoute(mangaId, slug)) },
                onOpenProfile = { userId -> navController.navigate(Screen.PublicProfile.createRoute(userId)) },
                onOpenReplies = { rootId, reviewId, chapterUrl ->
                    navController.navigate(
                        Screen.CommunityReplies.createRoute(
                            sourceId = sourceId,
                            mangaId = mangaId,
                            slug = slug,
                            rootId = rootId,
                            chapterUrl = chapterUrl,
                            reviewId = reviewId
                        )
                    )
                }
            )
        }
        composable(
            route = Screen.CommunityReplies.route,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType },
                navArgument("mangaId") { type = NavType.StringType },
                navArgument("slug") { type = NavType.StringType },
                navArgument("rootId") { type = NavType.StringType },
                navArgument("chapterUrl") { type = NavType.StringType; nullable = true; defaultValue = "" },
                navArgument("reviewId") { type = NavType.StringType; nullable = true; defaultValue = "" }
            )
        ) {
            CommunityRepliesScreen(
                isSignedIn = isSignedIn,
                onBack = { navController.popBackStack() },
                onOpenProfile = { userId -> navController.navigate(Screen.PublicProfile.createRoute(userId)) }
            )
        }
    }
}


// ─── Shared social-auth wiring (login & sign-up) ─────────────────────────────

/**
 * Registers the Facebook callback for an auth destination and auto-navigates
 * via [onSignedIn] once the VM reports success. Returns a lambda that runs
 * the Credential Manager Google sign-in flow.
 */
@Composable
private fun SocialAuthEffects(
    viewModel: com.exapps.mangaworld.presentation.auth.LoginViewModel,
    setFacebookCallbackManager: (com.facebook.CallbackManager) -> Unit,
    onSignedIn: () -> Unit
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.isSignedIn) {
        if (state.isSignedIn) onSignedIn()
    }

    // Single shared registration (FacebookAuthEffect) scoped to the current auth
    // destination — see its KDoc before adding another.
    com.exapps.mangaworld.presentation.auth.FacebookAuthEffect(
        onAccessToken = viewModel::signInWithFacebook,
        onFailure = viewModel::onSocialSignInFailed,
        setFacebookCallbackManager = setFacebookCallbackManager
    )

    return {
        scope.launch {
            try {
                val idToken = getGoogleIdToken(context)
                if (idToken != null) {
                    viewModel.signInWithGoogleIdToken(idToken)
                } else {
                    viewModel.onSocialSignInFailed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GetCredentialCancellationException) {
                // User-cancelled sign-in stays silent; real failures surface.
                viewModel.clearError()
            } catch (e: Exception) {
                viewModel.onSocialSignInFailed()
            }
        }
    }
}

private fun launchFacebookLogin(context: android.content.Context) {
    val activity = context as? android.app.Activity ?: return
    com.facebook.login.LoginManager.getInstance().logInWithReadPermissions(
        activity, listOf("email", "public_profile")
    )
}

/**
 * Deep-link trust check: the chapter URL's host must match the resolved
 * source's host (relative URLs resolve against it inside the reader). Prevents
 * exported `mangaworld://reader` links from pointing the scraper pipeline at
 * arbitrary attacker hosts.
 *
 * Uses OkHttp's lenient parser — java.net.URI throws on the non-ASCII paths
 * these sources legitimately produce, and treating a parse failure as
 * "relative" would let hostile absolute URLs through.
 *
 * U-36 scheme allowlist: `toHttpUrlOrNull` only accepts http(s), but its
 * null result also covers hostile absolute forms — protocol-relative
 * (`//evil.com/x`), `javascript:`/`file:`/`content:` URIs — which the old
 * code waved through as "relative". Only true relative paths (no scheme,
 * no `//` prefix) are trusted; anything absolute must be http(s) on the
 * source host. Internal (not private) so the gate is unit-testable.
 */
internal fun isTrustedChapterHost(chapterUrl: String, baseUrl: String): Boolean {
    val expectedHost = baseUrl.toHttpUrlOrNull()?.host ?: return false
    return isTrustedChapterHost(chapterUrl, setOf(expectedHost))
}

/**
 * FE-08 set form: the chapter URL's host must be in the descriptor's
 * `effectiveHosts` set (lowercase compare, trailing dot normalised).
 * Scheme/relative handling is identical to the base-host form above.
 */
internal fun isTrustedChapterHost(chapterUrl: String, trustedHosts: Set<String>): Boolean {
    val trimmed = chapterUrl.trim()
    val linkUrl = trimmed.toHttpUrlOrNull()
    if (linkUrl != null) {
        val host = linkUrl.host.lowercase().trimEnd('.')
        return trustedHosts.any { it.lowercase().trimEnd('.') == host }
    }
    // Not an http(s) URL. A true relative path cannot carry a scheme: reject
    // protocol-relative links and any <scheme>-looking prefix. A colon only
    // counts as a scheme separator when it appears before the first path,
    // query or fragment delimiter (so a legit relative path containing a
    // colon later, e.g. "/manga/a:b", still passes).
    if (trimmed.startsWith("//")) return false
    val colonIndex = trimmed.indexOf(':')
    if (colonIndex >= 0) {
        val firstDelimiter = trimmed.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (firstDelimiter == -1 || colonIndex < firstDelimiter) return false
    }
    return true // relative — resolved against the effective source base URL by the reader
}

/** Registry lookup for route guards (deep-link host checks, unknown-id blanks). */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface NavRegistryEntryPoint {
    fun sourceRegistry(): SourceRegistry
    fun bundledPluginLoader(): com.exapps.mangaworld.core.source.plugins.BundledPluginLoader
}

@Composable
private fun rememberSourceRegistry(): SourceRegistry {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember {
        EntryPointAccessors.fromApplication(appContext, NavRegistryEntryPoint::class.java).sourceRegistry()
    }
}

@Composable
private fun rememberBundledPluginLoader(): com.exapps.mangaworld.core.source.plugins.BundledPluginLoader {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember {
        EntryPointAccessors.fromApplication(appContext, NavRegistryEntryPoint::class.java).bundledPluginLoader()
    }
}
