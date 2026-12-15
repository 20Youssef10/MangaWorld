package com.exapps.mangaworld.core.firebase

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SYNC-09: the 12 h worker merges BEFORE it pushes, and a failed merge
 * must never push (the old push-only worker also meant background pulls
 * never happened at all). The worker class itself needs Android
 * WorkManager to instantiate, so the ordering contract is pinned through
 * the [FirebaseSyncWorker.mergeThenPush] seam that `doWork` delegates to.
 */
class FirebaseSyncWorkerTest {

    @Test
    fun mergeThenPush_runsInOrder() = runTest {
        val order = mutableListOf<String>()
        FirebaseSyncWorker.mergeThenPush(
            merge = { order += "merge" },
            push = { order += "push" }
        )
        assertEquals(listOf("merge", "push"), order)
    }

    @Test
    fun mergeThenPush_failedMergeSkipsPush() = runTest {
        var pushRan = false
        var mergeThrew = false
        try {
            FirebaseSyncWorker.mergeThenPush(
                merge = { throw IllegalStateException("merge offline") },
                push = { pushRan = true }
            )
        } catch (e: IllegalStateException) {
            mergeThrew = true
            assertEquals("merge offline", e.message)
        }
        assertTrue(mergeThrew)
        assertFalse(pushRan)
    }
}
