package com.exapps.mangaworld.presentation.community

import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.domain.repository.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import javax.inject.Inject

/** U-18: NonCancellable writes bounded by a 30s deadline. */
private fun CoroutineScope.launchNonCancellableTimed(block: suspend () -> Unit): Job =
    launch(NonCancellable) { withTimeout(30_000L) { block() } }

@HiltViewModel
class CommunityChatViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val communityRepository: CommunityRepository,
    private val sessionManager: FirebaseSessionManager,
    private val analyticsManager: FirebaseAnalyticsManager
) : ViewModel() {
    val roomId: String = java.net.URLDecoder.decode(savedStateHandle["roomId"] ?: "global", "UTF-8")
    val title: String = java.net.URLDecoder.decode(savedStateHandle["title"] ?: context.getString(R.string.live_chat), "UTF-8")
    val messages = communityRepository.observeChatMessages(roomId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions = _suggestions.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _lastSentAt = MutableStateFlow<Long?>(null)
    val lastSentAt = _lastSentAt.asStateFlow()

    init {
        viewModelScope.launch {
            messages.collectLatest { latestMessages ->
                _suggestions.value = emptyList()
            }
        }
    }

    fun send(text: String) {
        if (text.isBlank()) return
        // NonCancellable + surfaced errors: the old runCatching swallowed
        // every failure (offline, denied, signed-out) with zero feedback
        // while the input had already been cleared — a silent message loss.
        viewModelScope.launchNonCancellableTimed {
            try {
                communityRepository.sendChatMessage(roomId, text.trim())
                _error.value = null
                _lastSentAt.value = System.currentTimeMillis()
            } catch (throwable: kotlinx.coroutines.CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                _error.value = throwable.message
                    ?: context.getString(R.string.community_error_generic_action)
            }
        }
    }

    fun dismissError() {
        _error.value = null
    }

    /** Resolves an @mention to a uid for profile navigation. Null when unknown/offline. */
    suspend fun resolveMention(username: String): String? =
        suspendRunCatching { communityRepository.getUidForUsername(username) }.getOrNull()

    fun onSuggestionSelected(reply: String) {
        analyticsManager.logSmartReplySelected("community_chat", reply.length)
    }
}
