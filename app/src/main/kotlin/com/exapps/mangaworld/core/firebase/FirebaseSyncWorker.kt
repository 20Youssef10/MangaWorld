package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.util.suspendRunCatching
import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.firebase.firestore.FirebaseFirestoreException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

@HiltWorker
class FirebaseSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val syncManager: FirebaseSyncManager
) : CoroutineWorker(appContext, params) {
    // SYNC-09: merge BEFORE push (converge-then-push, mirroring the startup
    // coordinator). Pushing alone meant device B never received device A's
    // favourites/history/annotations/read-marks in the background at all —
    // the startup merge runs once per uid ever. Owner decision U5 accepted
    // the extra merge read sweep per 12 h run. A failed merge NEVER pushes:
    // the exception propagates to the retry mapping below.
    override suspend fun doWork(): Result = suspendRunCatching {
        mergeThenPush(
            merge = { syncManager.mergeRemoteSnapshot() },
            push = { syncManager.pushLocalSnapshot(force = true) }
        )
        Result.success()
    }.getOrElse { e ->
        // Permanent failures must not retry forever on the 30-min backoff.
        if (e is CancellationException) throw e
        if (e is FirebaseFirestoreException && e.code in setOf(
                FirebaseFirestoreException.Code.PERMISSION_DENIED,
                FirebaseFirestoreException.Code.UNAUTHENTICATED,
                FirebaseFirestoreException.Code.INVALID_ARGUMENT
            )
        ) {
            Result.failure()
        } else {
            Result.retry()
        }
    }

    companion object {
        /**
         * SYNC-09 ordering seam: [push] runs only after [merge] completes;
         * a throwing merge skips the push entirely. Internal for unit tests
         * (the worker itself needs Android WorkManager to instantiate).
         */
        internal suspend fun mergeThenPush(
            merge: suspend () -> Unit,
            push: suspend () -> Unit
        ) {
            merge()
            push()
        }
    }
}
