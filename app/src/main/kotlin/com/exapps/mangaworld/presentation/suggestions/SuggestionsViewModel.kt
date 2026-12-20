package com.exapps.mangaworld.presentation.suggestions

import com.exapps.mangaworld.R
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.RecommendationEngine
import com.exapps.mangaworld.core.data.SuggestionsManager
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.domain.model.MangaItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SuggestionsViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val recommendationEngine: RecommendationEngine,
    private val suggestionsManager: SuggestionsManager,
    private val cacheDao: MangaCacheDao,
    private val sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper
) : ViewModel() {

    private val _suggestions = kotlinx.coroutines.flow.MutableStateFlow<List<MangaItem>>(emptyList())
    val suggestions: kotlinx.coroutines.flow.StateFlow<List<MangaItem>> = _suggestions
    private val _isLoading = kotlinx.coroutines.flow.MutableStateFlow(false)
    val isLoading: kotlinx.coroutines.flow.StateFlow<Boolean> = _isLoading
    private val _errorMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val errorMessage: kotlinx.coroutines.flow.StateFlow<String?> = _errorMessage
    private val _sourceNames = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    val sourceNames: kotlinx.coroutines.flow.StateFlow<Map<String, String>> = _sourceNames

    fun loadSuggestions() {
        viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null
            try {
                // Load cached manga as candidates for recommendations
                val cachedMangas = cacheDao.getAll(200).mapNotNull { cache ->
                    try {
                        MangaItem(
                            id = cache.mangaId,
                            slug = cache.slug,
                            title = cache.title,
                            coverUrl = cache.coverUrl,
                            source = com.exapps.mangaworld.core.source.plugins.SourceId(cache.sourceId),
                            genres = try {
                                org.json.JSONArray(cache.genresJson).let { arr ->
                                    (0 until arr.length()).map { arr.getString(it) }
                                }
                            } catch (_: Exception) { emptyList() },
                            status = try {
                                com.exapps.mangaworld.domain.model.MangaStatus.valueOf(cache.statusStr)
                            } catch (_: Exception) { com.exapps.mangaworld.domain.model.MangaStatus.UNKNOWN },
                            type = try {
                                com.exapps.mangaworld.domain.model.MangaType.valueOf(cache.typeStr)
                            } catch (_: Exception) { com.exapps.mangaworld.domain.model.MangaType.UNKNOWN },
                            rating = cache.rating,
                            latestChapter = cache.latestChapter,
                            totalChapters = cache.totalChapters,
                            url = cache.url
                        )
                    } catch (_: Exception) { null }
                }

                if (cachedMangas.isEmpty()) {
                    _errorMessage.value = context.getString(R.string.str_367)
                    _isLoading.value = false
                    return@launch
                }

                val recommendations = recommendationEngine.getSmartRecommendations(cachedMangas, limit = 20)
                _suggestions.value = recommendations

                // Update persistent suggestions
                val mangaSuggestions = recommendations.map { manga ->
                    com.exapps.mangaworld.core.data.MangaSuggestion(
                        mangaId = manga.id,
                        title = manga.title,
                        sourceId = manga.source.value,
                        relevance = 0.5f
                    )
                }
                suggestionsManager.updateSuggestions(mangaSuggestions)
            } catch (e: Exception) {
                // Generic message (matches dashboard convention); detail stays in logcat.
                android.util.Log.w("Suggestions", "loadSuggestions failed", e)
                _errorMessage.value = context.getString(R.string.str_367)
            }
            _isLoading.value = false
        }
    }

    init {
        // v9.2.3: live row stream — a source registered after this screen was
        // built (boot resume, approval) resolves its name here too.
        viewModelScope.launch {
            sourceUiMapper.entriesFlow().collect { rows ->
                _sourceNames.value = rows.associate { it.id to it.name }
            }
        }
        loadSuggestions()
    }
}
