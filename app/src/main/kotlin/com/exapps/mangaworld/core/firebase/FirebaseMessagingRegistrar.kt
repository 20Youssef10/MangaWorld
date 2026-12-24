package com.exapps.mangaworld.core.firebase

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.exapps.mangaworld.BuildConfig
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.exapps.mangaworld.core.util.sha256
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.repository.SecurityRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "MessagingRegistrar"

@Singleton
class FirebaseMessagingRegistrar @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionManager: FirebaseSessionManager,
    private val securityRepository: SecurityRepository
) {
    private val firestore = FirebaseFirestore.getInstance()
    private val messaging = FirebaseMessaging.getInstance()

    /** Last persisted token — skips Firestore write if unchanged. */
    @Volatile private var lastPersistedToken: String? = null

    private val messagingPrefs by lazy {
        context.getSharedPreferences("messaging_prefs", Context.MODE_PRIVATE)
    }

    suspend fun syncCurrentToken() {
        val token = suspendRunCatching { messaging.token.await() }.getOrNull() ?: return
        if (token == lastPersistedToken) return  // Skip if token hasn't changed
        // Memory-only dedup loses state on process restart — confirm against prefs
        // so every cold start doesn't re-read the devices collection.
        if (token == messagingPrefs.getString("last_token", null) &&
            messagingPrefs.getString("device_doc_id", null) != null
        ) {
            lastPersistedToken = token
            return
        }
        persistToken(token)
    }

    suspend fun onTokenRefreshed(token: String) {
        lastPersistedToken = null  // Force re-persist on refresh
        persistToken(token)
    }

    private suspend fun persistToken(token: String) {
        // L2 (guest-cloud-access audit, accepted): anonymous devices also
        // register here on purpose — tokens are targeting identifiers, not
        // credentials, and admin broadcasts (update-gate notices) are the
        // only push channel that can reach pre-gate builds (AGENTS v9.8.0).
        // The devices rules clause is therefore deliberately not
        // named-gated (FB-10); targeted pushes only ever address named
        // author/followee uids. Do not add an anonymous check here without
        // revisiting that broadcast decision.
        val uid = sessionManager.ensureFirebaseSession() ?: return
        // A-7: a revoked session's device doc was deliberately deleted — token
        // rotation must not resurrect it. Fail-open: only a positive revoked
        // signal skips the write, never a read error.
        if (suspendRunCatching { securityRepository.isCurrentSessionRevoked() }.getOrDefault(false)) {
            Log.i(TAG, "Skipping device registration: session revoked")
            return
        }
        val deviceDocId = token.sha256().take(32)
        val previousDocId = messagingPrefs.getString("device_doc_id", null)

        // Device-scoped cleanup only: never delete sibling devices' docs (each
        // device owns exactly one doc). Write-then-delete is crash-safe — a
        // crash leaves at most one stale self doc, never zero registrations.
        // Sibling cleanup belongs server-side with an updatedAt TTL.
        firestore.collection("users")
            .document(uid)
            .collection("devices")
            .document(deviceDocId)
            .set(
                mapOf(
                    "token" to token,
                    "platform" to "android",
                    "sdkInt" to Build.VERSION.SDK_INT,
                    // The app version, so a broadcast can be targeted at the
                    // builds that still need an update (a push that reaches
                    // only the fixed builds is noise; one that reaches the
                    // broken builds is the point).
                    "appVersion" to BuildConfig.VERSION_NAME,
                    "notificationsGranted" to notificationsGranted(),
                    "updatedAt" to System.currentTimeMillis()
                ),
                SetOptions.merge()
            )
            .await()

        if (previousDocId != null && previousDocId != deviceDocId) {
            suspendRunCatching {
                firestore.collection("users").document(uid)
                    .collection("devices").document(previousDocId).delete().await()
            }.onFailure { e ->
                Log.w(TAG, "Failed to delete previous device doc: ${e.message}")
            }
        }

        messagingPrefs.edit()
            .putString("device_doc_id", deviceDocId)
            .putString("last_token", token)
            .apply()
        lastPersistedToken = token
    }

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

// OVER-07: String.sha256() is single-sourced in core.util.Sha256 (the
// former file-local copy is deleted; call sites are unchanged).
