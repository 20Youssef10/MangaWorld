package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

// Engagement tier thresholds (hardcoded — formerly Remote Config
// `engagement_tier_*_ms` keys; values unchanged: 15 min / 1 hr / 10 hrs).
private const val ENGAGEMENT_WARMING_MS = 900_000L
private const val ENGAGEMENT_ACTIVE_MS = 3_600_000L
private const val ENGAGEMENT_AVID_MS = 36_000_000L

@Singleton
class FirebaseUserInsightsCoordinator @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val readingStatsStore: ReadingStatsStore,
    private val sessionManager: FirebaseSessionManager,
    private val analyticsManager: FirebaseAnalyticsManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            sessionManager.authState.collectLatest { user ->
                analyticsManager.setUserId(user?.uid)
            }
        }

        scope.launch {
            settingsRepository.getAppSettings().collectLatest { settings ->
                analyticsManager.setUserProperty("preferred_theme", settings.theme.name.lowercase(Locale.US))
                analyticsManager.setUserProperty("notifications_enabled", if (settings.enableNotifications) "enabled" else "disabled")
                analyticsManager.setUserProperty("notification_mode", settings.notificationDeliveryMode.name.lowercase(Locale.US))
            }
        }

        scope.launch {
            settingsRepository.getReaderSettings().collectLatest { settings ->
                analyticsManager.setUserProperty("reading_mode", settings.mode.name.lowercase(Locale.US))
                analyticsManager.setUserProperty("reading_filter", settings.imageFilter.name.lowercase(Locale.US))
            }
        }

        scope.launch {
            readingStatsStore.totalReadingTimeMs.collectLatest { totalMs ->
                analyticsManager.setUserProperty("reader_engagement_tier", engagementTier(totalMs))
            }
        }
    }

    private fun engagementTier(totalMs: Long): String {
        return when {
            totalMs >= ENGAGEMENT_AVID_MS -> "avid"
            totalMs >= ENGAGEMENT_ACTIVE_MS -> "active"
            totalMs >= ENGAGEMENT_WARMING_MS -> "warming"
            else -> "new"
        }
    }
}
