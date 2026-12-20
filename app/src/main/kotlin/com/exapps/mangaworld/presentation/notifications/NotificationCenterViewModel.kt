package com.exapps.mangaworld.presentation.notifications

import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.SharedPreferences
import com.exapps.mangaworld.domain.model.CommunityNotificationType
import com.exapps.mangaworld.domain.repository.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NotificationCenterViewModel @Inject constructor(
    private val communityRepository: CommunityRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) : ViewModel() {
    private val _unreadOnly = MutableStateFlow(false)
    val unreadOnly: StateFlow<Boolean> = _unreadOnly.asStateFlow()

    /** Community notifications from Firestore */
    private val communityNotifications = communityRepository.observeNotifications(100)
        .map { items ->
            items.map { notif ->
                UnifiedNotification(
                    id = notif.id,
                    title = notif.title,
                    body = notif.body,
                    type = when (notif.type) {
                        CommunityNotificationType.REPLY -> "reply"
                        CommunityNotificationType.MENTION -> "mention"
                        CommunityNotificationType.REVIEW_REACTION -> "reaction"
                        CommunityNotificationType.COMMENT_THREAD -> "thread"
                        CommunityNotificationType.CHAT_MENTION -> "chat"
                        CommunityNotificationType.SYSTEM_ALERT -> "system"
                        CommunityNotificationType.FOLLOW -> "follow"
                    },
                    mangaId = notif.mangaId,
                    targetUid = notif.targetUid,
                    read = notif.read,
                    timestamp = notif.createdAt
                )
            }
        }

    /** Local notifications from SharedPreferences — auto-refreshes via OnSharedPreferenceChangeListener */
    private val localNotifications = kotlinx.coroutines.flow.callbackFlow {
        val prefs = context.getSharedPreferences("local_notifications", android.content.Context.MODE_PRIVATE)

        // Emit initial value
        try {
            val json = prefs.getString("notifications", "[]") ?: "[]"
            val arr = org.json.JSONArray(json)
            val items = (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                UnifiedNotification(
                    id = obj.optString("id", ""),
                    title = obj.optString("title", ""),
                    body = obj.optString("body", ""),
                    type = obj.optString("type", "system"),
                    mangaId = obj.optString("mangaId", null),
                    read = obj.optBoolean("read", false),
                    timestamp = obj.optLong("timestamp", 0L)
                )
            }
            trySend(items)
        } catch (_: Exception) {
            trySend(emptyList())
        }

        // Register listener for future changes
        // NOTE: no explicit parameter types — the Java SAM's params are platform types
        // (SharedPreferences!, String?), and declaring `key: String` (non-null) breaks
        // SAM conversion under the K2 compiler.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == "notifications") {
                try {
                    val json = changedPrefs.getString("notifications", "[]") ?: "[]"
                    val arr = org.json.JSONArray(json)
                    val items = (0 until arr.length()).mapNotNull { i ->
                        val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                        UnifiedNotification(
                            id = obj.optString("id", ""),
                            title = obj.optString("title", ""),
                            body = obj.optString("body", ""),
                            type = obj.optString("type", "system"),
                            mangaId = obj.optString("mangaId", null),
                            read = obj.optBoolean("read", false),
                            timestamp = obj.optLong("timestamp", 0L)
                        )
                    }
                    trySend(items)
                } catch (_: Exception) {
                    trySend(emptyList())
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)

        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val notifications = combine(communityNotifications, localNotifications, _unreadOnly) { community, local, unread ->
        val all = (community + local).sortedByDescending { it.timestamp }
        if (unread) all.filter { !it.read } else all
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val unreadCount = notifications
        .map { items -> items.count { !it.read } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    fun toggleUnreadOnly() { _unreadOnly.value = !_unreadOnly.value }

    /** Resolves an @mention in a notification body to a uid. Null when unknown/offline. */
    suspend fun resolveMention(username: String): String? =
        suspendRunCatching { communityRepository.getUidForUsername(username) }.getOrNull()

    fun markRead(id: String) {
        viewModelScope.launch {
            suspendRunCatching { communityRepository.markNotificationRead(id) }
            // Mutex-serialized read-modify-write — raw prefs races lost updates (M-review).
            val changed = com.exapps.mangaworld.core.data.NotificationCenterStore.update(context) { arr ->
                var changed = false
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("id", "") == id) {
                        obj.put("read", true)
                        changed = true
                    }
                }
                changed
            }
            // No _refreshTrigger needed — callbackFlow auto-refreshes on SharedPreferences change
        }
    }

    fun markAllRead() {
        viewModelScope.launch {
            val unread = notifications.value.filterNot { it.read }
            // Local types never exist in Firestore; only community ids go to the batch.
            // "push" added in v8 — FCM entries are persisted locally too (#11).
            val localTypes = setOf("chapter_update", "suggestion", "reminder", "push")
            val communityIds = unread.filter { it.type !in localTypes }.map { it.id }

            kotlinx.coroutines.supervisorScope {
                launch { suspendRunCatching { communityRepository.markNotificationsRead(communityIds) } }
                // One serialized prefs pass instead of O(n²) rewrites inside the loop.
                com.exapps.mangaworld.core.data.NotificationCenterStore.update(context) { arr ->
                    val ids = unread.map { it.id }.toSet()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        if (obj.optString("id", "") in ids) obj.put("read", true)
                    }
                }
            }
            // No _refreshTrigger needed — callbackFlow auto-refreshes on SharedPreferences change
        }
    }
}
