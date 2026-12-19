package com.exapps.mangaworld
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.Build
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.*
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseRemoteConfigManager
import com.exapps.mangaworld.core.firebase.FirebaseStartupCoordinator
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.exapps.mangaworld.presentation.dialog.UpdateGateHost
import com.exapps.mangaworld.presentation.navigation.*
import com.exapps.mangaworld.presentation.onboarding.OnboardingScreen
import com.exapps.mangaworld.presentation.theme.*
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import dagger.hilt.android.AndroidEntryPoint
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var sessionManager: FirebaseSessionManager
    @Inject lateinit var remoteConfigManager: FirebaseRemoteConfigManager
    // The update gate reports its decision to analytics (once per process).
    @Inject lateinit var analyticsManager: FirebaseAnalyticsManager
    // E-5: account-switch confirmation gate host (see onCreate).
    @Inject lateinit var startupCoordinator: FirebaseStartupCoordinator
    /**
     * FE-11: buffered Channel instead of a replay-0 SharedFlow. A warm
     * `onNewIntent` arriving before the collector composes (login/onboarding
     * overlay, account-switch gate) is queued and delivered exactly once to
     * the next collector — never dropped, and never replayed again on
     * collector restart (the naive replay=1 fix re-navigated every time).
     * The cold-start path (`launchIntent` in MangaWorldContent) is untouched.
     */
    private val deepLinkIntents = Channel<Intent>(Channel.BUFFERED)

    // Facebook login callback manager — set by the login composable
    private var facebookCallbackManager: com.facebook.CallbackManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()

        splash.setKeepOnScreenCondition { false }

        // E-5: arm the account-switch confirmation gate synchronously,
        // before setContent (and, in a cold start, before Firebase
        // startup reaches the wipe): the callback publishes the pending
        // request on the coordinator, and MangaApp below renders the
        // dialog from that flow. A headless process start that never
        // creates this Activity keeps the coordinator's documented
        // null-fallback (snapshot + wipe without a prompt).
        startupCoordinator.onAccountSwitchRequiresConfirmation = {
            startupCoordinator.awaitAccountSwitchConfirmation()
        }

        setContent {
            MangaApp(
                sessionManager = sessionManager,
                settingsRepo = settingsRepository,
                remoteConfigManager = remoteConfigManager,
                analyticsManager = analyticsManager,
                startupCoordinator = startupCoordinator,
                launchIntent = intent,
                deepLinkIntents = deepLinkIntents.receiveAsFlow(),
                setFacebookCallbackManager = { facebookCallbackManager = it }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deepLinkIntents.trySend(intent)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        facebookCallbackManager?.onActivityResult(requestCode, resultCode, data)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            android.util.Log.i("MainActivity", "POST_NOTIFICATIONS permission denied — notifications will not be shown")
        }
    }

    /**
     * FE-10: no launch-time media/storage prompt — nothing in the app reads
     * media (imports are SAF, downloads are app-specific, page-save is a
     * MediaStore insert of our own contribution). READ_MEDIA_IMAGES /
     * READ_EXTERNAL_STORAGE are no longer declared; WRITE_EXTERNAL_STORAGE
     * (≤API 28) is requested lazily at the save-page site in ReaderScreen.
     */
    private fun requestNotificationPermissionIfNeeded() {
        // Request notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifPermission = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, notifPermission) != PackageManager.PERMISSION_GRANTED) {
                if (shouldShowRequestPermissionRationale(notifPermission)) {
                    // User previously denied — we can request again but OS may auto-deny
                    notificationPermissionLauncher.launch(notifPermission)
                } else {
                    notificationPermissionLauncher.launch(notifPermission)
                }
            }
        }
    }
}

@Composable
private fun MangaApp(
    sessionManager: FirebaseSessionManager,
    settingsRepo: SettingsRepository,
    remoteConfigManager: FirebaseRemoteConfigManager,
    analyticsManager: FirebaseAnalyticsManager,
    startupCoordinator: FirebaseStartupCoordinator,
    launchIntent: Intent?,
    deepLinkIntents: kotlinx.coroutines.flow.Flow<Intent>,
    setFacebookCallbackManager: (com.facebook.CallbackManager) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings by settingsRepo.getAppSettings().collectAsStateWithLifecycle(
        initialValue = com.exapps.mangaworld.domain.model.AppSettings()
    )
    val systemDark = isSystemInDarkTheme()
    // Theme engine: the registry resolves preset + mode + custom accent +
    // shape/density scales to one config. Android 12+ dynamic colours apply
    // ONLY to an untouched DarkCore (default preset, no custom accent,
    // default shape/density) — any explicit preset or customisation fully
    // overrides them. Handled inside the theme layer: [useLegacyDynamic]
    // is passed as `useDynamicColors` to the single MangaWorldTheme call
    // site below, so toggling it never flips a composition branch.
    val themeConfig = ThemeRegistry.resolve(
        settings.themePresetId,
        settings.theme,
        systemDark,
        settings.customAccentArgb,
        settings.themeShape,
        settings.themeDensity
    )
    // [ThemeRegistry.dynamicColorsAvailable] is the single predicate for
    // "dynamic colours may apply" (untouched DarkCore only); the user's
    // own dynamic-colours toggle gates it here.
    val useLegacyDynamic = settings.useDynamicColors &&
        ThemeRegistry.dynamicColorsAvailable(
            settings.themePresetId,
            settings.customAccentArgb,
            settings.themeShape,
            settings.themeDensity
        )
    // themeConfig.isDark is always correct here: DarkCore's dark/light
    // frames carry isDark by mode, and dynamic colours (applied inside
    // MangaWorldTheme) do not change dark/light.

    // System-bar icon polarity is set in MangaWorldContent, where route
    // awareness lets the black reader canvas force light icons (see there).

    // After onboarding completes, show login screen
    var showPostOnboardingLogin by rememberSaveable { mutableStateOf(false) }

    // Check if user is logged in (not anonymous)
    val firebaseUser by sessionManager.authState.collectAsStateWithLifecycle(
        initialValue = sessionManager.currentUser()
    )
    val userIsLoggedIn = firebaseUser?.isAnonymous == false
    val googleSignInClient = remember(sessionManager) { sessionManager.googleSignInClient() }

    // Show login screen on first launch if not logged in — and again after an
    // in-app sign-out (A-19): the old key (onboardingCompleted only) never
    // re-fired when userIsLoggedIn flipped false, stranding users as guests.
    LaunchedEffect(settings.onboardingCompleted, userIsLoggedIn) {
        if (settings.onboardingCompleted && !userIsLoggedIn) {
            showPostOnboardingLogin = true
        }
    }

    val biometricSupported = remember {
        BiometricManager.from(context).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        ) == BiometricManager.BIOMETRIC_SUCCESS
    }
    var isLocked by rememberSaveable(settings.biometricLockEnabled) {
        mutableStateOf(settings.biometricLockEnabled && biometricSupported)
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(settings.biometricLockEnabled, biometricSupported) {
        if (!settings.biometricLockEnabled || !biometricSupported) {
            isLocked = false
        }
    }

    DisposableEffect(lifecycleOwner, settings.biometricLockEnabled, biometricSupported) {
        val observer = LifecycleEventObserver { _, event ->
            if (settings.biometricLockEnabled && biometricSupported && event == Lifecycle.Event.ON_STOP) {
                isLocked = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Single MangaWorldTheme call site: dynamic-colour handling lives
    // inside the theme layer (see the config overload in Theme.kt), so
    // crossing the useLegacyDynamic predicate never disposes/recomposes
    // this subtree and resets its remember state.
    MangaWorldTheme(config = themeConfig, useDynamicColors = useLegacyDynamic) {
        CompositionLocalProvider(
            LocalLayoutDirection provides if (settings.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        ) {
        Box(Modifier.fillMaxSize()) {
            when {
                showPostOnboardingLogin -> {
                    val loginViewModel: com.exapps.mangaworld.presentation.auth.LoginViewModel = hiltViewModel()
                    val loginState by loginViewModel.uiState.collectAsStateWithLifecycle()

                    // Sub-screen state: "login", "signup", "forgot"
                    var postOnboardingScreen by rememberSaveable { mutableStateOf("login") }

                    // Auto-dismiss when signed in
                    LaunchedEffect(loginState.isSignedIn) {
                        if (loginState.isSignedIn) {
                            showPostOnboardingLogin = false
                        }
                    }

                    val googleLauncher = rememberLauncherForActivityResult(
                        contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
                    ) { result ->
                        try {
                            val task = com.google.android.gms.auth.api.signin.GoogleSignIn.getSignedInAccountFromIntent(result.data)
                            val idToken = task.result?.idToken
                            if (idToken != null) {
                                loginViewModel.signInWithGoogleIdToken(idToken)
                            } else {
                                loginViewModel.onSocialSignInFailed()
                            }
                        } catch (e: Exception) {
                            // User-cancelled sign-in stays silent; real failures surface.
                            if (e is com.google.android.gms.common.api.ApiException &&
                                e.statusCode == com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes.SIGN_IN_CANCELLED
                            ) {
                                loginViewModel.clearError()
                            } else {
                                loginViewModel.onSocialSignInFailed()
                            }
                        }
                    }

                    // Single shared registration (FacebookAuthEffect) scoped to the
                    // displayed login flow — see its KDoc before adding another.
                    com.exapps.mangaworld.presentation.auth.FacebookAuthEffect(
                        onAccessToken = loginViewModel::signInWithFacebook,
                        onFailure = loginViewModel::onSocialSignInFailed,
                        setFacebookCallbackManager = setFacebookCallbackManager
                    )

                    when (postOnboardingScreen) {
                        "signup" -> {
                            // System back from signup → go back to login
                            androidx.activity.compose.BackHandler {
                                postOnboardingScreen = "login"
                            }
                            com.exapps.mangaworld.presentation.auth.signup.SignUpScreen(
                                onBack = { postOnboardingScreen = "login" },
                                onSignUp = loginViewModel::signUpWithEmail,
                                onGoogleSignInClick = { googleLauncher.launch(googleSignInClient.signInIntent) },
                                onFacebookLoginClick = {
                                    val activity = context as? android.app.Activity
                                    if (activity != null) {
                                        com.facebook.login.LoginManager.getInstance().logInWithReadPermissions(
                                            activity, listOf("email", "public_profile")
                                        )
                                    }
                                },
                                isLoading = loginState.isLoading,
                                error = loginState.error
                            )
                        }
                        "forgot" -> {
                            // System back from forgot → go back to login
                            androidx.activity.compose.BackHandler {
                                postOnboardingScreen = "login"
                            }
                            com.exapps.mangaworld.presentation.auth.forgotpassword.ForgotPasswordScreen(
                                onBack = { postOnboardingScreen = "login" },
                                isLoading = loginState.isLoading,
                                error = loginState.error,
                                onSendReset = loginViewModel::sendPasswordReset,
                                passwordResetSent = loginState.passwordResetSent,
                                onDismissSuccess = { loginViewModel.clearPasswordResetSent() }
                            )
                        }
                        else -> {
                            // System back from login → dismiss overlay, proceed as guest
                            androidx.activity.compose.BackHandler {
                                showPostOnboardingLogin = false
                            }
                            com.exapps.mangaworld.presentation.auth.login.LoginScreen(
                                email = loginState.email,
                                password = loginState.password,
                                isLoading = loginState.isLoading,
                                errorMessage = loginState.error,
                                onEmailChanged = loginViewModel::onEmailChanged,
                                onPasswordChanged = loginViewModel::onPasswordChanged,
                                onLoginClick = loginViewModel::signInWithEmail,
                                onGoogleSignInClick = {
                                    googleLauncher.launch(googleSignInClient.signInIntent)
                                },
                                onFacebookLoginClick = {
                                    val activity = context as? android.app.Activity
                                    if (activity != null) {
                                        com.facebook.login.LoginManager.getInstance().logInWithReadPermissions(
                                            activity, listOf("email", "public_profile")
                                        )
                                    }
                                },
                                onForgotPasswordClick = { postOnboardingScreen = "forgot" },
                                onSignUpClick = { postOnboardingScreen = "signup" }
                            )
                        }
                    }

                    // Dismiss button — proceed without login
                    TextButton(
                        onClick = { showPostOnboardingLogin = false },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp)
                    ) {
                        Text(stringResource(R.string.skip_guest_login), color = MangaColors.Muted, fontSize = 14.sp)
                    }
                }
                !settings.onboardingCompleted -> {
                    OnboardingScreen(
                        onFinish = {
                            scope.launch {
                                settingsRepo.setOnboardingCompleted(true)
                                showPostOnboardingLogin = true
                            }
                        }
                    )
                }
                else -> {
                    MangaWorldContent(
                        launchIntent = launchIntent,
                        deepLinkIntents = deepLinkIntents,
                        googleSignInClient = googleSignInClient,
                        setFacebookCallbackManager = setFacebookCallbackManager,
                        isDark = themeConfig.isDark,
                        isSignedIn = userIsLoggedIn
                    )
                }
            }

            if (settings.biometricLockEnabled && biometricSupported && isLocked) {
                BiometricLockOverlay(onUnlocked = { isLocked = false })
            }

            // In-app update gate (v9.8.0): the app ships via GitHub Releases,
            // so this is the only channel that tells a user on a broken build
            // that a fixed one exists. Reads the published policy from Remote
            // Config (already fetched by the startup coordinator).
            val updateGateConfig by remoteConfigManager.updateGateConfig
                .collectAsStateWithLifecycle()
            UpdateGateHost(
                installedVersion = BuildConfig.VERSION_NAME,
                config = updateGateConfig,
                analytics = analyticsManager
            )

            // E-5 account-switch confirmation: rendered only while the
            // startup coordinator's wipe is suspended awaiting an answer.
            // Confirm = wipe proceeds; cancel/dismiss = wipe aborted with
            // identity flags unchanged (retried next launch). The pending
            // request lives on the coordinator, so Activity recreation
            // simply re-renders the same dialog.
            val pendingSwitchConfirmation by startupCoordinator.pendingAccountSwitchConfirmation
                .collectAsStateWithLifecycle()
            if (pendingSwitchConfirmation != null) {
                AlertDialog(
                    onDismissRequest = { startupCoordinator.resolveAccountSwitchConfirmation(false) },
                    title = { Text(stringResource(R.string.account_switch_confirm_title)) },
                    text = { Text(stringResource(R.string.account_switch_confirm_message)) },
                    confirmButton = {
                        TextButton(onClick = { startupCoordinator.resolveAccountSwitchConfirmation(true) }) {
                            Text(stringResource(R.string.confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { startupCoordinator.resolveAccountSwitchConfirmation(false) }) {
                            Text(stringResource(R.string.cancel))
                        }
                    }
                )
            }
        }
        } // CompositionLocalProvider
    }
}

@Composable
private fun MangaWorldContent(
    launchIntent: Intent?,
    deepLinkIntents: kotlinx.coroutines.flow.Flow<Intent>,
    googleSignInClient: GoogleSignInClient,
    setFacebookCallbackManager: (com.facebook.CallbackManager) -> Unit,
    isDark: Boolean,
    isSignedIn: Boolean = false
) {
    val navController = rememberNavController()
    val navBackStack by navController.currentBackStackEntryAsState()
    val currentDest = navBackStack?.destination

    LaunchedEffect(navController, launchIntent) {
        launchIntent?.let { navController.handleDeepLink(it) }
    }

    LaunchedEffect(navController, deepLinkIntents) {
        deepLinkIntents.collect { intent ->
            navController.handleDeepLink(intent)
        }
    }

    // Only show bottom bar on top-level routes
    val topLevelRoutes = setOf(
        Screen.Home.route, Screen.Browse.route, Screen.Search.route,
        // Search destination pattern carries an optional ?query={query} arg;
        // Screen.Search.route ("search") is the navigation route, while the
        // literal pattern is what currentDest.route reports on that screen.
        "search?query={query}",
        Screen.Library.route, Screen.More.route, Screen.Downloads.route,
        Screen.LocalStorage.route, Screen.Profile.route, Screen.Settings.route
    )
    val showBottomBar = currentDest?.route in topLevelRoutes
    // Full-screen destinations draw behind the status bar (the reader hides the
    // system bars itself while reading) instead of inheriting a global inset.
    val immersiveRoutes = setOf(Screen.Reader.route, Screen.ReaderDeepLink.route)
    val isImmersive = currentDest?.route in immersiveRoutes

    val rootView = androidx.compose.ui.platform.LocalView.current
    // System-bar icon polarity: the reader canvas is black, so immersive
    // routes always use LIGHT icons regardless of app theme (in Light theme
    // the old app-polarity set drew dark-on-black icons there); elsewhere
    // polarity follows the APP theme, not the system dark mode that
    // enableEdgeToEdge() auto-detects, so choosing Dark on a light system
    // (or Light on a dark one) never draws invisible icons. Pre-navgraph
    // onboarding/login screens lose this explicit set — acceptable: the
    // XML theme defaults (windowLightStatusBar=false) already force light
    // icons there and those screens are dark.
    SideEffect {
        val window = (rootView.context as? android.app.Activity)?.window ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, rootView).apply {
            isAppearanceLightStatusBars = if (isImmersive) false else !isDark
            isAppearanceLightNavigationBars = if (isImmersive) false else !isDark
        }
    }

    // Adaptive shell (AND-02): at >= 600dp wide the top-level destinations
    // switch from the bottom bar to a navigation rail on the start side.
    // BoxWithConstraints wraps the whole Scaffold so the bottomBar slot and
    // the content branch read the SAME width decision — otherwise the
    // bottom bar (outside the content lambda) cannot know to hide in rail
    // mode. Below 600dp `useRail` is always false and the layout is exactly
    // the pre-existing compact one (bottom bar + bottom padding).
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp && showBottomBar
        // One shared navigate lambda for both shells: identical tab-switch
        // semantics (popUpTo start destination with save/restore state).
        val onNavigateTab: (Screen) -> Unit = { screen ->
            navController.navigate(screen.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
        Scaffold(
            containerColor = MangaColors.Background,
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                AnimatedVisibility(
                    visible = showBottomBar && !useRail,
                    enter = slideInVertically { it } + fadeIn(),
                    exit = slideOutVertically { it } + fadeOut()
                ) {
                    MangaBottomBar(
                        currentRoute = currentDest?.route,
                        onNavigate = onNavigateTab
                    )
                }
            }
        ) { paddingValues ->
            if (useRail) {
                Row(Modifier.fillMaxSize()) {
                    MangaNavigationRail(
                        currentRoute = currentDest?.route,
                        onNavigate = onNavigateTab,
                        modifier = Modifier.fillMaxHeight()
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .then(
                                if (isImmersive) Modifier
                                else Modifier.windowInsetsPadding(WindowInsets.statusBars)
                            )
                    ) {
                        MangaNavGraph(
                            navController = navController,
                            googleSignInClient = googleSignInClient,
                            setFacebookCallbackManager = setFacebookCallbackManager,
                            isSignedIn = isSignedIn
                        )
                    }
                }
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(bottom = if (showBottomBar) paddingValues.calculateBottomPadding() else 0.dp)
                        .then(
                            if (isImmersive) Modifier
                            else Modifier.windowInsetsPadding(WindowInsets.statusBars)
                        )
                ) {
                    MangaNavGraph(
                        navController = navController,
                        googleSignInClient = googleSignInClient,
                        setFacebookCallbackManager = setFacebookCallbackManager,
                        isSignedIn = isSignedIn
                    )
                }
            }
        }
    }
}

/**
 * Which tab route the shells (bottom bar / navigation rail) highlight for
 * [currentRoute]. Sub-pages reached from More (Downloads, Local storage,
 * Settings, Profile) keep the shell visible and highlight More instead of
 * showing no selection. Shared by both shells so they can never drift.
 */
private fun bottomBarSelectedRoute(currentRoute: String?): String {
    // Search destination pattern is "search?query={query}"; Screen.Search.route
    // ("search") is only the navigation route used to reach it — normalise so
    // the Search tab highlights instead of falling through to More.
    val normalized = if (currentRoute == "search?query={query}") Screen.Search.route else currentRoute
    val tabRoutes = bottomNavItems.map { it.first.route }
    return when {
        normalized == null -> Screen.Home.route
        normalized in tabRoutes -> normalized
        else -> Screen.More.route
    }
}

@Composable
private fun MangaBottomBar(
    currentRoute: String?,
    onNavigate: (Screen) -> Unit
) {
    val selectedRoute = bottomBarSelectedRoute(currentRoute)
    NavigationBar(
        containerColor = MangaColors.Surface,
        tonalElevation = 0.dp,
        modifier = Modifier.clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
    ) {
        bottomNavItems.forEach { item ->
            val (screen, label, icon) = item
            val selected = selectedRoute == screen.route
            NavigationBarItem(
                selected = selected,
                onClick = { onNavigate(screen) },
                icon = {
                    Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                        if (selected) {
                            Box(
                                Modifier
                                    .size(36.dp, 28.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MangaColors.GlowPurple)
                            )
                        }
                        Icon(icon, contentDescription = stringResource(label),
                            modifier = Modifier.size(22.dp))
                    }
                },
                label = {
                    Text(stringResource(label), style = MaterialTheme.typography.labelSmall)
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MangaColors.PrimaryLight,
                    selectedTextColor = MangaColors.PrimaryLight,
                    unselectedIconColor = MangaColors.Muted,
                    unselectedTextColor = MangaColors.Muted,
                    indicatorColor = Color.Transparent
                )
            )
        }
    }
}

/**
 * Wide-screen (>= 600dp) counterpart of [MangaBottomBar]: same destinations,
 * same selection logic ([bottomBarSelectedRoute]), same pill indicator and
 * colours, same [onNavigate] tab-switch behaviour. Composed only on
 * top-level routes (see `useRail` in [MangaWorldContent]), so the immersive
 * reader never shows it. NavigationRail follows the layout direction, so in
 * RTL the rail sits on the right (start) with no manual mirroring.
 */
@Composable
private fun MangaNavigationRail(
    currentRoute: String?,
    onNavigate: (Screen) -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedRoute = bottomBarSelectedRoute(currentRoute)
    NavigationRail(
        containerColor = MangaColors.Surface,
        modifier = modifier,
        header = {
            Icon(
                Icons.Filled.MenuBook,
                contentDescription = stringResource(R.string.app_name),
                tint = MangaColors.PrimaryLight,
                modifier = Modifier
                    .padding(top = 12.dp)
                    .size(28.dp)
            )
        }
    ) {
        bottomNavItems.forEach { item ->
            val (screen, label, icon) = item
            val selected = selectedRoute == screen.route
            NavigationRailItem(
                selected = selected,
                onClick = { onNavigate(screen) },
                icon = {
                    Box(contentAlignment = Alignment.Center) {
                        if (selected) {
                            Box(
                                Modifier
                                    .size(36.dp, 28.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MangaColors.GlowPurple)
                            )
                        }
                        Icon(icon, contentDescription = stringResource(label),
                            modifier = Modifier.size(22.dp))
                    }
                },
                label = {
                    Text(stringResource(label), style = MaterialTheme.typography.labelSmall)
                },
                colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = MangaColors.PrimaryLight,
                    selectedTextColor = MangaColors.PrimaryLight,
                    unselectedIconColor = MangaColors.Muted,
                    unselectedTextColor = MangaColors.Muted,
                    indicatorColor = Color.Transparent
                )
            )
        }
    }
}

@Composable
private fun BiometricLockOverlay(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity ?: return
    val biometricPromptTitle = stringResource(R.string.open_mangaworld)
    val biometricPromptSubtitle = stringResource(R.string.use_biometric_continue)
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun launchPrompt() {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    errorMessage = null
                    onUnlocked()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_CANCELED
                    ) {
                        errorMessage = errString.toString()
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(biometricPromptTitle)
            .setSubtitle(biometricPromptSubtitle)
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(info)
    }

    LaunchedEffect(Unit) { launchPrompt() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEE09090E))
            .padding(24.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = MangaColors.Surface)) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(stringResource(R.string.app_locked), style = MaterialTheme.typography.titleLarge, color = MangaColors.OnSurface)
                Text(
                    errorMessage ?: stringResource(R.string.unlock_app_biometric),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MangaColors.OnSurfaceVariant
                )
                Button(onClick = ::launchPrompt) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}
