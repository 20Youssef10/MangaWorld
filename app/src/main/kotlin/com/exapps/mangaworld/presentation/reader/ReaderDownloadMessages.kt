package com.exapps.mangaworld.presentation.reader

import android.content.Context
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.data.download.ChapterDownloadWorker

/**
 * Download status / stable error-code -> localized text mapping, extracted
 * from ReaderViewModel (behaviour-preserving). Codes are the stable,
 * language-neutral tokens persisted in Room (see ReaderViewModel).
 */
internal object ReaderDownloadMessages {

    fun statusMessage(context: Context, status: String): String? = when (status) {
        "queued" -> context.getString(R.string.pending)
        "running" -> context.getString(R.string.starting_download)
        "paused" -> context.getString(R.string.stopped)
        "cancelled" -> context.getString(R.string.cancelled)
        "failed" -> context.getString(R.string.download_error)
        else -> null
    }

    /**
     * Translates stable, language-neutral error codes persisted in Room into localized text.
     * Returns null for anything else so legacy rows (which stored human-readable, already
     * localized messages) keep rendering verbatim.
     */
    fun codeMessage(context: Context, code: String?): String? = when (code) {
        ChapterDownloadWorker.ERROR_CANCELLED -> context.getString(R.string.cancelled)
        ChapterDownloadWorker.ERROR_RETRY_UNAVAILABLE -> context.getString(R.string.download_retry_unavailable)
        // NET-11: storage-full renders distinctly; the retry affordance stays
        // available (manual downloads are warned, never blocked, by the UI).
        ChapterDownloadWorker.ERROR_INSUFFICIENT_STORAGE -> context.getString(R.string.download_insufficient_storage)
        ChapterDownloadWorker.ERROR_HOST_NOT_ALLOWED -> context.getString(R.string.download_host_not_allowed)
        ChapterDownloadWorker.ERROR_DOWNLOAD_FAILED -> context.getString(R.string.download_error)
        else -> null
    }
}
