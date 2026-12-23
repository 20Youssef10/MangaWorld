package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.util.suspendRunCatching
import android.content.Context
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
    @ApplicationContext private val context: Context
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
     * Firestore data client-side because the active UID changes.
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
        // ACC-10: the anonymous-subtree wipe runs ONLY here — inside the
        // proven-collision catch, after Firebase itself has validated that
        // this credential belongs to an existing account
        // (allowsSignInFallback), and immediately before the retry sign-in.
        // A non-collision link failure (network, etc.) propagates out of the
        // try above with NO wipe, leaving the guest subtree intact. The
        // residual window — the retry sign-in failing non-collisionally
        // after this proven-collision wipe — is structurally unavoidable
        // client-side: the anon session is the only credential allowed to
        // delete the anon tree, and it is gone the moment the retry succeeds.
        suspendRunCatching { wipeAnonymousData(user.uid) }
        signInAfterLinkCollision(user, credential, collision)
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
        // lists). The wipe itself happens in linkOrSignIn's collision catch
        // (ACC-10, see there): while still authenticated as anon, after the
        // collision proved the credential, before this retry sign-in. The
        // anon Auth row itself is deliberately KEPT: deleting it first would
        // sign out the device, turning a sign-in failure into a signed-out
        // trap. Local Room data stays on device and migrates via the next push.
        return try {
            auth.signInWithCredential(credential).await().user?.uid
        } catch (retryCollision: FirebaseAuthUserCollisionException) {
            throw AccountMergeRequiredException(retryCollision).also {
                it.addSuppressed(initialCollision)
            }
        }
    }

    /**
     * Best-effort wipe of an abandoned anonymous uid's cloud subtree.
     * Every collection is individually guarded — one failure can't abort
     * the fallback sign-in this runs inside of.
     */
    private suspend fun wipeAnonymousData(anonUid: String) {
        val db = com.google.firebase.firestore.FirebaseFirestore.getInstance()
        val userRef = db.collection("users").document(anonUid)
        for (subcol in ANON_WIPE_SUBCOLLECTIONS) {
            suspendRunCatching {
                repeat(ANON_WIPE_MAX_PAGES) {
                    val snap = userRef.collection(subcol).limit(ANON_WIPE_PAGE_SIZE).get().await()
                    if (snap.isEmpty) return@suspendRunCatching
                    snap.documents.forEach { doc ->
                        // lists/{id}/items is NESTED and anonymous sessions
                        // CAN create it (list writes go through
                        // ensureFirebaseSession with no named-uid gate, and
                        // the rules admit the anon owner), so empty each
                        // list's items before deleting the list doc — doc
                        // deletes never cascade. Same paging caps and
                        // per-doc guards as the outer loop.
                        if (subcol == "lists") {
                            suspendRunCatching {
                                repeat(ANON_WIPE_MAX_PAGES) {
                                    val itemsSnap = doc.reference.collection("items")
                                        .limit(ANON_WIPE_PAGE_SIZE).get().await()
                                    if (itemsSnap.isEmpty) return@suspendRunCatching
                                    itemsSnap.documents.forEach {
                                        suspendRunCatching { it.reference.delete().await() }
                                    }
                                    if (itemsSnap.size() < ANON_WIPE_PAGE_SIZE) return@suspendRunCatching
                                }
                            }
                        }
                        suspendRunCatching { doc.reference.delete().await() }
                    }
                    if (snap.size() < ANON_WIPE_PAGE_SIZE) return@suspendRunCatching
                }
            }
        }
        suspendRunCatching { userRef.delete().await() }
        // Anonymous sessions can't author community content (rules reject),
        // but an older flow may have left a profile doc behind.
        suspendRunCatching { db.collection("publicProfiles").document(anonUid).delete().await() }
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

// A-20 fallback-wipe scope (anonymous cloud subtree only — named-user data
// is never touched here). Deliberately NOT the account-deletion list:
// readMarks are named-only (FirebaseSyncManager.namedUid() gate + the
// rules' anonymous-provider deny), and achievements/achievementEvents/
// achievementMetrics are server-owned (Admin events route rejects
// anonymous users; client writes denied) — an anonymous uid can create
// none of them, so they stay out. lists/{id}/items IS anon-creatable and
// is purged nested in wipeAnonymousData. `internal` so the unit test can
// pin this exact scope — wipeAnonymousData itself has no JVM test seam
// (static FirebaseFirestore/FirebaseAuth singletons).
internal val ANON_WIPE_SUBCOLLECTIONS = listOf(
    "favorites", "readingHistory", "readerAnnotations", "devices",
    "lists", "notifications", "loginLogs", "sessions",
    "preferences", "syncTombstones"
)
private const val ANON_WIPE_PAGE_SIZE = 200L
private const val ANON_WIPE_MAX_PAGES = 25
