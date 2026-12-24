package com.exapps.mangaworld.presentation.auth

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential

/**
 * Credential Manager Google ID-token fetch — replaces the legacy
 * `GoogleSignIn` intent flow (removed from play-services-auth 22.0.0).
 *
 * Returns the Google ID token for the unchanged Firebase bridge
 * (`GoogleAuthProvider.getCredential(idToken, null)` in
 * FirebaseSessionManager, reached via the existing
 * `signInWithGoogleIdToken(idToken)` / `linkGoogle(idToken)` /
 * delete-reauth entry points), or null when no web client id is configured
 * or the returned credential is not a Google ID credential — the same
 * null-token outcomes the legacy intent parse produced.
 *
 * Credential Manager failures propagate as
 * [androidx.credentials.exceptions.GetCredentialException] subtypes
 * (cancellation, no-credential, provider-configuration, unknown) so each
 * call site keeps its legacy error mapping: silent on user cancel at
 * login/cloud-sync, the existing no-token error, the provider-link error
 * row, and the delete-reauth failure. Callers running this in a coroutine
 * must rethrow `kotlinx.coroutines.CancellationException` untouched.
 *
 * No nonce is requested: nothing here parses the token, and Firebase
 * verifies signature + audience (web client id) server-side.
 * `setFilterByAuthorizedAccounts(false)` is required for parity with the
 * legacy flow — link and first-sign-in must offer not-yet-linked accounts.
 */
suspend fun getGoogleIdToken(context: Context): String? {
    val webClientId = googleWebClientId(context)
    if (webClientId.isBlank()) return null
    val googleIdOption = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(false)
        .setServerClientId(webClientId)
        .build()
    val request = GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()
    val result = CredentialManager.create(context)
        .getCredential(context, request)
    val credential = result.credential
    if (credential is CustomCredential &&
        credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
    ) {
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
    }
    return null
}

private fun googleWebClientId(context: Context): String {
    val id = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
    return if (id == 0) "" else context.getString(id)
}
