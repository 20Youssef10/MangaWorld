package com.exapps.mangaworld.core.firebase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Pins the A-20 anonymous fallback-wipe scope (FirebaseSessionManager).
 * wipeAnonymousData has no JVM seam (static FirebaseFirestore/FirebaseAuth
 * singletons, private wipe entry), so the list constant is internal-visible
 * and pinned here — the lightest test style available in this module.
 *
 * Deliberately NOT the account-deletion list: readMarks are named-only
 * (FirebaseSyncManager.namedUid() gate + the firestore.rules
 * anonymous-provider deny) and achievements / achievementEvents /
 * achievementMetrics are server-owned (the dashboard events route rejects
 * anonymous users and client writes are denied) — an anonymous uid can
 * create none of the four, so they must stay out. lists/{id}/items IS
 * anon-creatable and is purged nested by the wipe loop itself.
 */
class FirebaseSessionManagerWipeListTest {

    @Test
    fun anonWipeSubcollections_exactScopePinned() {
        assertEquals(
            setOf(
                "favorites", "readingHistory", "readerAnnotations", "devices",
                "lists", "notifications", "loginLogs", "sessions",
                "preferences", "syncTombstones"
            ),
            ANON_WIPE_SUBCOLLECTIONS.toSet()
        )
        assertEquals(10, ANON_WIPE_SUBCOLLECTIONS.size)
    }

    @Test
    fun anonWipeSubcollections_excludesNamedOnlyAndServerOwned() {
        assertFalse(ANON_WIPE_SUBCOLLECTIONS.contains("readMarks"))
        assertFalse(ANON_WIPE_SUBCOLLECTIONS.contains("achievements"))
        assertFalse(ANON_WIPE_SUBCOLLECTIONS.contains("achievementEvents"))
        assertFalse(ANON_WIPE_SUBCOLLECTIONS.contains("achievementMetrics"))
    }
}
