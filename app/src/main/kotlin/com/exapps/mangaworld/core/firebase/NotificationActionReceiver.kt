package com.exapps.mangaworld.core.firebase

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import com.exapps.mangaworld.core.source.plugins.PluginDiagnosticsEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "NotificationAction"

/**
 * Handles notification action button clicks (e.g. "Add to Favourite").
 * Registered in AndroidManifest.xml.
 */
@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {

    @Inject lateinit var favoriteDao: FavoriteDao

    override fun onReceive(context: Context, intent: Intent) {
        // goAsync() keeps the BroadcastReceiver alive while the coroutine runs,
        // preventing the process from being killed before the Room insert completes.
        val pendingResult = goAsync()

        when (intent.action) {
            ACTION_ADD_FAVORITE -> {
                val mangaId = intent.getStringExtra(EXTRA_MANGA_ID)
                val sourceId = intent.getStringExtra(EXTRA_SOURCE_ID)
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val slug = intent.getStringExtra(EXTRA_SLUG).orEmpty()
                val coverUrl = intent.getStringExtra(EXTRA_COVER_URL).orEmpty()

                // Validate required fields (sourceId against known sources —
                // a crafted intent must not plant phantom-source favorites).
                if (mangaId.isNullOrBlank() || sourceId.isNullOrBlank()) {
                    Log.w(TAG, "Missing required extras: mangaId=$mangaId, sourceId=$sourceId")
                    pendingResult.finish()
                    return
                }

                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // Slice 4: known-online snapshot via the diagnostics
                        // entry point (legacy ∪ registry ∪ index); any graph
                        // failure degrades to the frozen legacy set — the
                        // pre-slice-4 guard, never fail-open.
                        val knownIds = runCatching {
                            val entryPoint = EntryPointAccessors.fromApplication(
                                context.applicationContext,
                                PluginDiagnosticsEntryPoint::class.java
                            )
                            com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.knownOnlineIds(
                                entryPoint.sourceRegistry(),
                                entryPoint.pluginIndexStore()
                            )
                        }.getOrDefault(com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.ALL)
                        if (!com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isKnownOnline(sourceId, knownIds)) {
                            Log.w(TAG, "Unknown sourceId in intent: $sourceId")
                            pendingResult.finish()
                            return@launch
                        }
                        // C-F5: never REPLACE an existing library row
                        // with notification defaults (that clobbered
                        // progress counters + reading status). Existing
                        // row (incl. soft-deleted): targeted re-favourite
                        // only. Absent: insert-if-absent.
                        val now = System.currentTimeMillis()
                        if (favoriteDao.getById(mangaId) != null) {
                            favoriteDao.setFavoriteIfExisting(mangaId, now)
                        } else {
                            favoriteDao.insertIfAbsent(
                                FavoriteEntity(
                                    mangaId = mangaId,
                                    sourceId = sourceId,
                                    title = title.ifBlank { mangaId },
                                    slug = slug.ifBlank { mangaId },
                                    coverUrl = coverUrl
                                )
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to add favourite: ${e.message}")
                    } finally {
                        // Dismiss the notification
                        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.cancel(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
                        pendingResult.finish()
                    }
                }
            }
            else -> pendingResult.finish()
        }
    }

    companion object {
        const val ACTION_ADD_FAVORITE = "com.exapps.mangaworld.ADD_FAVORITE"
        const val EXTRA_MANGA_ID = "manga_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SOURCE_ID = "source_id"
        const val EXTRA_SLUG = "slug"
        const val EXTRA_COVER_URL = "cover_url"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
    }
}
