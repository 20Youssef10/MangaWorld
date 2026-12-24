package com.exapps.mangaworld.presentation.goals

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class GoalsViewModel @Inject constructor(
    private val achievementRepository: com.exapps.mangaworld.core.firebase.AchievementRepository,
    private val goalsStore: ReadingGoalsStore,
    private val readingStatsStore: ReadingStatsStore
) : ViewModel() {

    // Goals are local intentions; their rendered progress is derived here
    // from the local daily stats (display-only — no counter is awarded).
    val goals = kotlinx.coroutines.flow.combine(
        goalsStore.goals,
        readingStatsStore.dailyStats,
    ) { stored, daily ->
        val today = java.time.LocalDate.now()
        stored.map { it.withProgress(daily, today) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Achievements are server-owned: definitions + progress streamed from
    // Firestore, merged for display. Nothing is computed or persisted here.
    val achievements = achievementRepository.observeAchievements()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalPagesRead = achievementRepository.observeMetrics()
        .map { it.totalPagesRead }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val totalChaptersRead = achievementRepository.observeMetrics()
        .map { it.totalChaptersRead }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    fun createGoal(type: GoalType, targetValue: Int, period: GoalPeriod) {
        viewModelScope.launch {
            goalsStore.createGoal(type, targetValue, period)
        }
    }

    fun deleteGoal(goalId: String) {
        viewModelScope.launch {
            goalsStore.deleteGoal(goalId)
        }
    }
}
