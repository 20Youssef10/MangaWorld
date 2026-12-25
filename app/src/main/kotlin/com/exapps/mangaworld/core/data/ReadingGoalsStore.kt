package com.exapps.mangaworld.core.data

import android.content.Context
import androidx.annotation.StringRes
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.exapps.mangaworld.core.data.local.catchCorruptionToEmpty
import com.exapps.mangaworld.domain.model.DailyStat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

// Goals are LOCAL personal intentions (like a reading list), NOT achievements:
// they carry no counters, awards or sync payload of their own. Achievement
// definitions/progress/awards are server-owned (see AchievementRepository in
// core.firebase + dashboard /api/achievements/events); this store kept only
// the goals half of the deleted AchievementManager. Goals no longer roam
// devices: their old carrier was the client-written achievements sync doc,
// which the server-authoritative cutover froze read-only.

private val Context.readingGoalsDataStore by preferencesDataStore(name = "reading_goals")

data class ReadingGoal(
    val id: String,
    val type: GoalType,
    val targetValue: Int,
    val currentValue: Int = 0,
    val period: GoalPeriod = GoalPeriod.DAILY,
    val isActive: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
) {
    val progressPercent: Float get() = if (targetValue > 0) (currentValue.toFloat() / targetValue).coerceIn(0f, 1f) else 0f
    val isCompleted: Boolean get() = currentValue >= targetValue
}

// U-36: display labels are string resources (persisted storage is `name`).
enum class GoalType(@StringRes val labelRes: Int, @StringRes val unitRes: Int) {
    PAGES_READ(com.exapps.mangaworld.R.string.goal_type_pages_read, com.exapps.mangaworld.R.string.goal_unit_pages),
    READING_TIME(com.exapps.mangaworld.R.string.goal_type_reading_time, com.exapps.mangaworld.R.string.goal_unit_minutes),
    CHAPTERS_READ(com.exapps.mangaworld.R.string.goal_type_chapters_read, com.exapps.mangaworld.R.string.goal_unit_chapters)
}

enum class GoalPeriod(@StringRes val labelRes: Int) {
    DAILY(com.exapps.mangaworld.R.string.goal_period_daily),
    WEEKLY(com.exapps.mangaworld.R.string.goal_period_weekly),
    MONTHLY(com.exapps.mangaworld.R.string.goal_period_monthly)
}

/**
 * Display-only progress for a goal, derived from the local daily reading
 * stats (ReadingStatsStore — the stats-screen store, not an achievement
 * counter). Pure so the ViewModel/test can pin the period windows: chapters
 * keep the legacy ~20-pages-per-chapter estimate, reading time sums daily
 * minutes. `today` is a parameter so tests never depend on the wall clock.
 */
internal fun goalCurrentValue(
    type: GoalType,
    period: GoalPeriod,
    dailyStats: List<DailyStat>,
    today: LocalDate,
): Int = when (type) {
    GoalType.PAGES_READ -> periodSum(dailyStats, today, period) { it.pagesRead }
    GoalType.CHAPTERS_READ -> periodSum(dailyStats, today, period) { it.pagesRead } / 20
    GoalType.READING_TIME -> periodSum(dailyStats, today, period) { it.readingTimeMinutes }
}

private fun periodSum(
    dailyStats: List<DailyStat>,
    today: LocalDate,
    period: GoalPeriod,
    pick: (DailyStat) -> Int,
): Int {
    val from = when (period) {
        GoalPeriod.DAILY -> today
        GoalPeriod.WEEKLY -> today.minusDays(today.dayOfWeek.value.toLong() - 1)
        GoalPeriod.MONTHLY -> today.withDayOfMonth(1)
    }
    val fromText = from.toString()
    return dailyStats.filter { it.date >= fromText && it.date <= today.toString() }.sumOf(pick)
}

/** The goal as the UI renders it: stored definition + freshly computed progress. */
internal fun ReadingGoal.withProgress(
    dailyStats: List<DailyStat>,
    today: LocalDate,
): ReadingGoal = copy(currentValue = goalCurrentValue(type, period, dailyStats, today))

@Singleton
class ReadingGoalsStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.readingGoalsDataStore
    private val goalsKey = stringPreferencesKey("reading_goals")

    // M-11: uniform corruption policy — same operator as AppPreferences.
    private val safeData = dataStore.data.catchCorruptionToEmpty("ReadingGoalsStore")

    val goals: Flow<List<ReadingGoal>> = safeData.map { prefs ->
        parseGoals(prefs[goalsKey] ?: "[]")
    }

    /** Maximum target values per goal type to prevent unachievable goals. */
    private val maxTargetValues = mapOf(
        GoalType.PAGES_READ to 10_000,
        GoalType.CHAPTERS_READ to 1_000,
        GoalType.READING_TIME to 50_000  // 50,000 minutes ≈ 833 hours
    )

    suspend fun createGoal(type: GoalType, targetValue: Int, period: GoalPeriod): ReadingGoal {
        val cappedTarget = targetValue.coerceIn(1, maxTargetValues[type] ?: 10_000)
        val goal = ReadingGoal(
            id = "goal_${System.currentTimeMillis()}",
            type = type,
            targetValue = cappedTarget,
            period = period
        )
        dataStore.edit { prefs ->
            val current = parseGoals(prefs[goalsKey] ?: "[]").toMutableList()
            current.add(goal)
            prefs[goalsKey] = goalsToJson(current)
        }
        return goal
    }

    suspend fun deleteGoal(goalId: String) {
        dataStore.edit { prefs ->
            val goals = parseGoals(prefs[goalsKey] ?: "[]").toMutableList()
            goals.removeAll { it.id == goalId }
            prefs[goalsKey] = goalsToJson(goals)
        }
    }

    /** Account-switch wipe: bulk-clear (the old per-goal loop is gone). */
    suspend fun clearAll() {
        dataStore.edit { prefs -> prefs.remove(goalsKey) }
    }

    private fun parseGoals(json: String): List<ReadingGoal> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.getJSONObject(i)
                ReadingGoal(
                    id = obj.getString("id"),
                    type = GoalType.valueOf(obj.getString("type")),
                    targetValue = obj.getInt("targetValue"),
                    currentValue = obj.optInt("currentValue", 0),
                    period = GoalPeriod.valueOf(obj.optString("period", "DAILY")),
                    isActive = obj.optBoolean("isActive", true),
                    createdAt = obj.optLong("createdAt", 0L)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun goalsToJson(goals: List<ReadingGoal>): String {
        val arr = JSONArray()
        goals.forEach { goal ->
            val obj = JSONObject().apply {
                put("id", goal.id)
                put("type", goal.type.name)
                put("targetValue", goal.targetValue)
                put("currentValue", goal.currentValue)
                put("period", goal.period.name)
                put("isActive", goal.isActive)
                put("createdAt", goal.createdAt)
            }
            arr.put(obj)
        }
        return arr.toString()
    }
}
