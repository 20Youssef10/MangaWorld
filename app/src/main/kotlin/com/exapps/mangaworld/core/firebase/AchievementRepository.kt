package com.exapps.mangaworld.core.firebase

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.channels.awaitClose
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Read-only view over the SERVER-OWNED achievement tree. The app renders
 * these streams and nothing more: definitions come from
 * `achievementDefinitions` (dashboard-admin managed), progress + counters
 * from the `users/{uid}` achievements subcollection (written only by the dashboard events
 * endpoint; firestore.rules deny every client write). There is deliberately
 * no local store, no counter and no award logic in this class.
 */

// ─── Display models (mirrors of the Firestore docs) ───────────────────────────

data class AchievementDefinition(
    val id: String,
    val title: String,
    val description: String,
    val icon: String,
    val metric: String,
    val threshold: Int,
    val order: Int,
    val isActive: Boolean = true,
)

data class UserAchievementProgress(
    val achievementId: String,
    val value: Int = 0,
    val awarded: Boolean = false,
    val awardedAt: Long? = null,
)

data class AchievementMetrics(
    val totalPagesRead: Int = 0,
    val totalChaptersRead: Int = 0,
    val pagesOnBestDay: Int = 0,
    val longestStreakDays: Int = 0,
)

/** One rendered card: definition text + the server's progress for it. */
data class AchievementUi(
    val definition: AchievementDefinition,
    val progress: UserAchievementProgress,
) {
    val isUnlocked: Boolean get() = progress.awarded
}

/** Closed metric vocabulary (mirrors dashboard lib/achievement-definitions). */
internal val ACHIEVEMENT_METRICS = setOf("TOTAL_PAGES", "TOTAL_CHAPTERS", "PAGES_IN_DAY", "STREAK_DAYS")

// ─── Pure document mapping (unit-tested without Firestore) ────────────────────

private fun Map<String, Any?>.longOrNull(key: String): Long? = when (val v = this[key]) {
    is Number -> v.toLong()
    else -> null
}

internal fun parseAchievementDefinition(
    id: String,
    fields: Map<String, Any?>,
): AchievementDefinition? {
    val title = (fields["title"] as? String)?.trim().orEmpty()
    val description = (fields["description"] as? String)?.trim().orEmpty()
    val icon = (fields["icon"] as? String)?.trim().orEmpty()
    val metric = fields["metric"] as? String
    val threshold = fields.longOrNull("threshold")?.toInt() ?: return null
    if (id.isBlank() || title.isEmpty() || description.isEmpty() || icon.isEmpty()) return null
    if (metric == null || metric !in ACHIEVEMENT_METRICS || threshold < 1) return null
    return AchievementDefinition(
        id = id,
        title = title,
        description = description,
        icon = icon,
        metric = metric,
        threshold = threshold,
        order = fields.longOrNull("order")?.toInt() ?: 0,
        isActive = fields["isActive"] != false,
    )
}

internal fun parseUserAchievementProgress(
    id: String,
    fields: Map<String, Any?>,
): UserAchievementProgress? {
    // `_metrics` shares the collection; it is not a per-achievement doc.
    if (id == METRICS_DOC_ID) return null
    val achievementId = (fields["achievementId"] as? String)?.takeIf { it.isNotBlank() } ?: id
    return UserAchievementProgress(
        achievementId = achievementId,
        value = fields.longOrNull("value")?.toInt() ?: 0,
        awarded = fields["awarded"] == true,
        awardedAt = fields.longOrNull("awardedAt"),
    )
}

internal fun parseAchievementMetrics(fields: Map<String, Any?>?): AchievementMetrics {
    if (fields == null) return AchievementMetrics()
    return AchievementMetrics(
        totalPagesRead = (fields.longOrNull("totalPagesRead") ?: 0L).toInt(),
        totalChaptersRead = (fields.longOrNull("totalChaptersRead") ?: 0L).toInt(),
        pagesOnBestDay = (fields.longOrNull("pagesOnBestDay") ?: 0L).toInt(),
        longestStreakDays = (fields.longOrNull("longestStreakDays") ?: 0L).toInt(),
    )
}

/**
 * Definitions × progress merge for rendering. Inactive definitions and
 * progress for unknown ids are dropped; a missing progress doc renders as
 * zero/not-awarded (a fresh user has no docs at all).
 */
internal fun mergeAchievementUi(
    definitions: List<AchievementDefinition>,
    progress: List<UserAchievementProgress>,
): List<AchievementUi> {
    val byId = progress.associateBy { it.achievementId }
    return definitions
        .filter { it.isActive }
        .sortedWith(compareBy<AchievementDefinition>({ it.order }, { it.id }))
        .map { definition ->
            AchievementUi(
                definition = definition,
                progress = byId[definition.id] ?: UserAchievementProgress(achievementId = definition.id),
            )
        }
}

internal const val METRICS_DOC_ID = "_metrics"

@Singleton
class AchievementRepository @Inject constructor(
    private val sessionManager: FirebaseSessionManager,
) {
    private val firestore = FirebaseFirestore.getInstance()

    /**
     * Named-uid gate (FirebaseSyncManager.namedUid parity): guests accrue no
     * server progress, so their progress/metrics streams stay empty rather
     * than subscribing to an anon tree the server never writes.
     */
    private fun namedUidFlow(): Flow<String?> =
        sessionManager.authState.map { user ->
            user?.takeIf { !it.isAnonymous }?.uid
        }

    fun observeDefinitions(): Flow<List<AchievementDefinition>> = callbackFlow {
        val reg = firestore.collection(DEFINITIONS_COLLECTION)
            .orderBy("order", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    runCatching { android.util.Log.w(TAG, "definitions listener failed: ${error.code}") }
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                trySend(
                    snapshot?.documents.orEmpty()
                        .mapNotNull { doc -> parseAchievementDefinition(doc.id, doc.data.orEmpty()) }
                        .filter { it.isActive }
                        .sortedWith(compareBy<AchievementDefinition>({ it.order }, { it.id })),
                )
            }
        awaitClose { reg.remove() }
    }.buffer(Channel.CONFLATED)

    fun observeProgress(): Flow<List<UserAchievementProgress>> =
        namedUidFlow().flatMapLatest { uid ->
            if (uid == null) {
                flowOf(emptyList())
            } else {
                callbackFlow {
                    val reg = firestore.collection("users").document(uid)
                        .collection(ACHIEVEMENTS_COLLECTION)
                        .addSnapshotListener { snapshot, error ->
                            if (error != null) {
                                runCatching { android.util.Log.w(TAG, "progress listener failed: ${error.code}") }
                                trySend(emptyList())
                                return@addSnapshotListener
                            }
                            trySend(
                                snapshot?.documents.orEmpty()
                                    .mapNotNull { doc -> parseUserAchievementProgress(doc.id, doc.data.orEmpty()) },
                            )
                        }
                    awaitClose { reg.remove() }
                }.buffer(Channel.CONFLATED)
            }
        }

    fun observeMetrics(): Flow<AchievementMetrics> =
        namedUidFlow().flatMapLatest { uid ->
            if (uid == null) {
                flowOf(AchievementMetrics())
            } else {
                callbackFlow {
                    val reg = firestore.collection("users").document(uid)
                        .collection(ACHIEVEMENTS_COLLECTION)
                        .document(METRICS_DOC_ID)
                        .addSnapshotListener { snapshot, error ->
                            if (error != null) {
                                runCatching { android.util.Log.w(TAG, "metrics listener failed: ${error.code}") }
                                trySend(AchievementMetrics())
                                return@addSnapshotListener
                            }
                            trySend(parseAchievementMetrics(snapshot?.data))
                        }
                    awaitClose { reg.remove() }
                }.buffer(Channel.CONFLATED)
            }
        }

    fun observeAchievements(): Flow<List<AchievementUi>> =
        kotlinx.coroutines.flow.combine(observeDefinitions(), observeProgress()) { defs, progress ->
            mergeAchievementUi(defs, progress)
        }

    companion object {
        private const val TAG = "Achievements"
        internal const val DEFINITIONS_COLLECTION = "achievementDefinitions"
        internal const val ACHIEVEMENTS_COLLECTION = "achievements"
    }
}
