package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.util.suspendRunCatching
import android.content.Context
import android.util.Log
import com.exapps.mangaworld.R
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import com.facebook.login.LoginManager
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FacebookAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthProvider
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.GoogleAuthProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FirebaseSessionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    // ACC-10 (audit-25 bundle Item 2): the ONE first-party dashboard
    // transport (ARCH-01 seam — @FirstPartyClient-derived, no host gate),
    // used only for the post-sign-in anonymous-cleanup call. Injected
    // rather than a raw @FirstPartyClient OkHttpClient so timeouts,
    // no-redirect/no-retry and cancellation handling stay single-sourced
    // in DashboardApiClient instead of duplicated here.
    private val dashboardApiClient: DashboardApiClient
) {
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()

    val authState: Flow<com.google.firebase.auth.FirebaseUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            trySend(firebaseAuth.currentUser)
        }
        auth.addAuthStateListener(listener)
        trySend(auth.currentUser)
        awaitClose { auth.removeAuthStateListener(listener) }
    }.buffer(Channel.CONFLATED)

    /**
     * Returns the active Firebase UID, creating an anonymous guest session only when no user exists.
     *
     * Firebase preserves an anonymous UID after a successful credential link. If linking collides
     * with an existing account, the fallback signs into that account and cannot merge guest-owned
     * Firestore data client-side because the active UID changes; the abandoned anonymous account
     * is purged server-side after the fallback sign-in succeeds (ACC-10 bundle, see linkOrSignIn).
     *
     * Returns null only when Firebase cannot create an anonymous session.
     */
    suspend fun ensureFirebaseSession(): String? {
        auth.currentUser?.uid?.let { return it }
        return suspendRunCatching { auth.signInAnonymously().await().user?.uid }.getOrNull()
    }

    fun currentUserId(): String? = auth.currentUser?.uid

    fun currentUser(): com.google.firebase.auth.FirebaseUser? = auth.currentUser

    /**
     * ID token for dashboard mutation calls (vote / push-reply / Cloudinary /
     * moderation check). Defaults to force-refresh: these are low-frequency
     * operations, and the cached token can be past expiry after idle periods,
     * turning mutations into silent 401s (M-review).
     */
    suspend fun currentIdToken(forceRefresh: Boolean = true): String? =
        auth.currentUser?.getIdToken(forceRefresh)?.await()?.token

    fun linkedProviderIds(): Set<String> = auth.currentUser?.providerData
        ?.map { it.providerId }
        ?.filterNot { it == FirebaseAuthProvider.PROVIDER_ID }
        ?.toSet()
        .orEmpty()

    fun hasGoogleClientId(): Boolean = googleWebClientId().isNotBlank()

    // ─── Google ──────────────────────────────────────────────────────────────

    suspend fun signInWithGoogleIdToken(idToken: String): String? {
        val credential = GoogleAuthProvider.getCredential(idToken, null)
        val current = auth.currentUser
        if (current != null && current.isAnonymous) {
            // Try linking first; if collision, the credential belongs to an existing account — sign in directly
            return linkOrSignIn(current, credential)
        }
        return auth.signInWithCredential(credential).await().user?.uid
    }

    suspend fun linkGoogle(idToken: String): String =
        linkCredential(requireNamedUserForProviderManagement(), GoogleAuthProvider.getCredential(idToken, null))

    // ─── Email ───────────────────────────────────────────────────────────────

    /**
     * Login must NEVER link onto the anonymous session (A-1): [linkWithCredential]
     * with an unregistered email *succeeds* and silently converts the guest into
     * a brand-new empty account, so a mistyped email at login "succeeds" into the
     * wrong account. Login always signs in directly; the replaced guest session's
     * local data orphaning is tracked separately (A-20/FS-3). Signup keeps the
     * link path in [signUpWithEmail] so a new user's guest library is preserved.
     */
    suspend fun signInWithEmail(email: String, password: String): String? {
        return auth.signInWithEmailAndPassword(email, password).await().user?.uid
    }

    suspend fun signUpWithEmail(email: String, password: String, displayName: String = "", username: String = ""): String? {
        val current = auth.currentUser
        // ACC-13: capture the pre-signup identity. On a link collision the
        // fallback signs into the EXISTING account (uid changes) — the typed
        // displayName belongs to a signup that never happened and must not
        // overwrite that account's Auth profile.
        val preSignupUid = current?.uid
        val preSignupAnonymous = current?.isAnonymous == true
        val credential = EmailAuthProvider.getCredential(email, password)
        val uid = if (current != null && current.isAnonymous) linkOrSignIn(current, credential)
            else auth.createUserWithEmailAndPassword(email, password).await().user?.uid
        val collisionFallback = preSignupAnonymous && preSignupUid != null && uid != null && uid != preSignupUid
        // Set displayName on Firebase Auth profile so it persists (never on a
        // collision-fallback sign-in into someone else's account).
        if (uid != null && displayName.isNotBlank() && !collisionFallback) {
            auth.currentUser?.updateProfile(
                com.google.firebase.auth.UserProfileChangeRequest.Builder()
                    .setDisplayName(displayName)
                    .build()
            )?.await()
        }
        return uid
    }

    suspend fun sendPasswordResetEmail(email: String) {
        auth.sendPasswordResetEmail(email).await()
    }

    suspend fun linkEmailPassword(email: String, password: String): String =
        linkCredential(requireNamedUserForProviderManagement(), EmailAuthProvider.getCredential(email, password))

    // ─── Facebook ────────────────────────────────────────────────────────────

    suspend fun signInWithFacebook(accessToken: String): String? {
        val credential = FacebookAuthProvider.getCredential(accessToken)
        val current = auth.currentUser
        if (current != null && current.isAnonymous) {
            // Try linking first; if collision, the credential belongs to an existing account — sign in directly
            return linkOrSignIn(current, credential)
        }
        return auth.signInWithCredential(credential).await().user?.uid
    }

    suspend fun linkFacebook(accessToken: String): String =
        linkCredential(requireNamedUserForProviderManagement(), FacebookAuthProvider.getCredential(accessToken))

    suspend fun unlinkProvider(providerId: String) {
        val user = requireNamedUserForProviderManagement()
        // A-10: localized via resources — the message surfaces verbatim in the
        // provider-link error row, so raw English is a user-facing leak.
        require(linkedProviderIds().size > 1) { context.getString(R.string.settings_provider_keep_one) }
        user.unlink(providerId).await()
    }

    /**
     * Change the password on the Firebase Auth account (A-11: password users
     * previously had no in-app credential management at all). Callers map
     * FirebaseAuthRecentLoginRequiredException to a re-login prompt.
     */
    suspend fun updatePassword(newPassword: String) {
        val user = requireNamedUserForProviderManagement()
        user.updatePassword(newPassword).await()
    }

    // ─── Sign Out ────────────────────────────────────────────────────────────

    suspend fun signOut() {
        try {
            // Credential Manager equivalent of the legacy GoogleSignInClient
            // signOut(): clears the provider-side authorized-account state so
            // the next get-credential offers all accounts again. Runs inside
            // the try so a clear failure still reaches the Firebase sign-out
            // in finally (same propagation shape as the legacy call).
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        } finally {
            try {
                LoginManager.getInstance().logOut()
            } finally {
                // A-8: the session id is per-login state. Leaving it behind let
                // the next account on this device reuse the previous account's
                // session row (and throttle its first push/merge in FS-3).
                runCatching {
                    context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
                        .edit().remove("session_id").apply()
                }
                auth.signOut()
            }
        }
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private fun googleWebClientId(): String {
        val id = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        return if (id == 0) "" else context.getString(id)
    }

    private fun requireNamedUserForProviderManagement(): com.google.firebase.auth.FirebaseUser {
        val user = auth.currentUser
            ?: throw ProviderManagementRequiresSignInException(isGuestSession = false)
        if (user.isAnonymous) {
            throw ProviderManagementRequiresSignInException(isGuestSession = true)
        }
        return user
    }

    private suspend fun linkCredential(
        user: com.google.firebase.auth.FirebaseUser,
        credential: com.google.firebase.auth.AuthCredential
    ): String = try {
        linkedUserId(user, credential)
    } catch (error: FirebaseAuthUserCollisionException) {
        throw AccountMergeRequiredException(error)
    }

    /**
     * Try to link the credential to the anonymous user. Firebase permits a direct sign-in
     * fallback only when the credential or email is already linked; a different-credential
     * collision requires the user to first authenticate with the original provider.
     */
    private suspend fun linkOrSignIn(
        user: com.google.firebase.auth.FirebaseUser,
        credential: com.google.firebase.auth.AuthCredential
    ): String? = try {
        linkedUserId(user, credential)
    } catch (collision: FirebaseAuthUserCollisionException) {
        if (!collision.allowsSignInFallback()) {
            throw AccountMergeRequiredException(collision)
        }
        // ACC-10 (audit-25 bundle Item 2): the retry sign-in runs FIRST.
        // The pre-bundle flow wiped the anonymous subtree here — inside
        // the proven-collision catch, before the retry — which left a
        // residual window: a non-collision retry failure AFTER the wipe
        // destroyed the guest's cloud data for a sign-in that never
        // landed (and the anon session was usually still alive to delete
        // it, so the loss was pure downside). Now: nothing is deleted
        // until the retry has SUCCEEDED; only then is the abandoned anon
        // account purged server-side via POST /api/users/anon-cleanup
        // with the NEW session's token (the client can no longer delete
        // the anon tree post-sign-in anyway — the rules scope it to the
        // anon owner, whose session is gone). A retry failure propagates
        // with the guest subtree fully intact.
        val anonUid = user.uid
        val signedInUid = signInAfterLinkCollision(user, credential, collision)
        cleanupAnonymousAccount(anonUid)
        return signedInUid
    }

    /**
     * Best-effort server-side purge of the abandoned anonymous account
     * after a successful collision-fallback sign-in (ACC-10 bundle).
     * The sign-in has already succeeded, so NO failure here may fail it:
     * transport/HTTP failures are logged with a static message only (no
     * uid, token or error detail) and swallowed. CancellationException
     * propagates via suspendRunCatching, per the module-wide rule.
     */
    private suspend fun cleanupAnonymousAccount(anonUid: String) {
        val cleaned = suspendRunCatching {
            val token = currentIdToken() ?: return@suspendRunCatching false
            val body = org.json.JSONObject().put("anonUid", anonUid).toString()
            val response = dashboardApiClient.postJson("/api/users/anon-cleanup", token, body)
            response.code in 200..299
        }
        if (cleaned.getOrNull() != true) {
            Log.w(TAG, "Anonymous-account cleanup failed (best-effort; sign-in unaffected)")
        }
    }

    private suspend fun linkedUserId(
        user: com.google.firebase.auth.FirebaseUser,
        credential: com.google.firebase.auth.AuthCredential
    ): String = checkNotNull(user.linkWithCredential(credential).await().user) {
        "Firebase did not return a user after linking a credential"
    }.uid

    private suspend fun signInAfterLinkCollision(
        anonUser: com.google.firebase.auth.FirebaseUser,
        credential: com.google.firebase.auth.AuthCredential,
        initialCollision: FirebaseAuthUserCollisionException
    ): String? {
        // A-20: the fallback abandons the anonymous UID — its cloud subtree
        // would orphan forever (unreachable under the new UID, flooding admin
        // lists). The purge runs AFTER this retry succeeds, server-side via
        // POST /api/users/anon-cleanup (ACC-10 bundle Item 2, see
        // linkOrSignIn): deleting anything anon-owned before the retry
        // could destroy guest data for a sign-in that then fails. Local
        // Room data stays on device and migrates via the next push.
        return try {
            auth.signInWithCredential(credential).await().user?.uid
        } catch (retryCollision: FirebaseAuthUserCollisionException) {
            throw AccountMergeRequiredException(retryCollision).also {
                it.addSuppressed(initialCollision)
            }
        }
    }
}

enum class AccountMergeReason {
    ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL,
    CREDENTIAL_ALREADY_IN_USE,
    EMAIL_ALREADY_IN_USE,
    UNKNOWN
}

class ProviderManagementRequiresSignInException(
    val isGuestSession: Boolean
) : IllegalStateException(
    if (isGuestSession) {
        "Upgrade the guest session before managing linked providers"
    } else {
        "Sign in before managing linked providers"
    }
)

class AccountMergeRequiredException(
    val reason: AccountMergeReason,
    val errorCode: String,
    collision: FirebaseAuthUserCollisionException
) : IllegalStateException(
    "Firebase account merge is required (reason=$reason, errorCode=$errorCode): " +
        collision.message.orEmpty(),
    collision
) {
    constructor(collision: FirebaseAuthUserCollisionException) : this(
        reason = collision.toAccountMergeReason(),
        errorCode = collision.errorCode,
        collision = collision
    )
}

private fun FirebaseAuthUserCollisionException.allowsSignInFallback(): Boolean =
    when (toAccountMergeReason()) {
        AccountMergeReason.CREDENTIAL_ALREADY_IN_USE,
        AccountMergeReason.EMAIL_ALREADY_IN_USE -> true
        AccountMergeReason.ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL,
        AccountMergeReason.UNKNOWN -> false
    }

private fun FirebaseAuthUserCollisionException.toAccountMergeReason(): AccountMergeReason =
    when (errorCode) {
        ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL ->
            AccountMergeReason.ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL
        ERROR_CREDENTIAL_ALREADY_IN_USE -> AccountMergeReason.CREDENTIAL_ALREADY_IN_USE
        ERROR_EMAIL_ALREADY_IN_USE -> AccountMergeReason.EMAIL_ALREADY_IN_USE
        else -> AccountMergeReason.UNKNOWN
    }

private const val ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL =
    "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL"
private const val ERROR_CREDENTIAL_ALREADY_IN_USE = "ERROR_CREDENTIAL_ALREADY_IN_USE"
private const val ERROR_EMAIL_ALREADY_IN_USE = "ERROR_EMAIL_ALREADY_IN_USE"

private const val TAG = "FirebaseSessionManager"
