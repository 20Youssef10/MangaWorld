package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.firebase.work.communityChapterKey
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** Wave 2: profile fetch deadline — matches the 30s budgets used by
 *  CommunityViewModel.launchNonCancellableTimed and FirebaseCommunityRepository. */
private const val PROFILE_FETCH_TIMEOUT_MS = 30_000L

/**
 * U-35 shared base for the community read/write axis delegates: the state
 * and helpers both axes reach (comments collection/thread ids, the default
 * profile and the current-profile read). Extracted from
 * [FirebaseCommunityRepository] verbatim — no behaviour change.
 */
internal abstract class CommunityOpsBase(
    protected val firestore: com.google.firebase.firestore.FirebaseFirestore,
    protected val realtimeDb: com.google.firebase.database.FirebaseDatabase,
    protected val sessionManager: FirebaseSessionManager,
    protected val readChapterDao: com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
) {
    protected fun commentsCollection(mangaId: String, chapterUrl: String?) =
        if (chapterUrl == null) {
            firestore.collection("community_manga").document(mangaId).collection("comments")
        } else {
            firestore.collection("community_manga").document(mangaId)
                .collection("chapters").document(stableChapterKey(chapterUrl))
                .collection("comments")
        }

    protected fun threadId(mangaId: String, chapterUrl: String): String = "$mangaId-${stableChapterKey(chapterUrl)}"

    /** 24 hex chars (96 bits) — matches the dashboard's stableChapterKey. Do NOT change without updating both Kotlin and TypeScript. */
    private fun stableChapterKey(value: String): String = communityChapterKey(value)

    protected suspend fun defaultProfile(uid: String): CommunityProfile {
        val firebaseUser = sessionManager.currentUser()
        // Badge is server-owned now (computed by the dashboard events
        // endpoint from server counters/awards into publicProfiles). A brand
        // new profile starts at the read-count floor below; the next
        // achievement event rewrites it authoritatively.
        val badge = run {
            val readCount = readChapterDao.getTotalReadCount()
            when {
                readCount >= 1000 -> "Pirate King"
                readCount >= 400 -> "Avid Reader"
                readCount >= 150 -> "Shonen Specialist"
                readCount >= 50 -> "Manga Enthusiast"
                readCount >= 10 -> "Chapter Hunter"
                else -> "Beginner"
            }
        }
        val displayName = firebaseUser?.displayName?.takeIf { it.isNotBlank() } ?: ""
        val now = System.currentTimeMillis()
        return CommunityProfile(
            uid = uid,
            username = "",  // Must be set via upsertProfile during signup
            displayName = displayName,
            avatarUrl = firebaseUser?.photoUrl?.toString(),
            badgeLabel = badge,
            role = "viewer",
            // OVER-11: a freshly provisioned profile is private by default.
            isPublic = false,
            showListsPublic = false,
            showActivityPublic = false,
            showLibraryPublic = false,
            bio = "",
            createdAt = now
        )
    }

    suspend fun getCurrentProfile(): CommunityProfile? = withTimeoutOrNull(PROFILE_FETCH_TIMEOUT_MS) {
        // Wave 2: session ensure + Firestore get were unbounded (cold-restore
        // auth/AppCheck stalls starved the community combine forever). On
        // timeout this returns null — the same shape as the no-session case.
        val uid = sessionManager.ensureFirebaseSession() ?: return@withTimeoutOrNull null
        val existing = firestore.collection("publicProfiles").document(uid).get().await().toProfile()
        existing ?: defaultProfile(uid)
    }
}
