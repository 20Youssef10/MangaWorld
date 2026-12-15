package com.exapps.mangaworld.core.integration

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.exapps.mangaworld.MainActivity

object AppLaunchIntents {
    private const val Scheme = "mangaworld"

    fun home(context: Context): Intent = intent(context, "$Scheme://screen/home")

    fun suggestions(context: Context): Intent = intent(context, "$Scheme://screen/suggestions")

    fun latestUpdates(context: Context): Intent = intent(context, "$Scheme://screen/latest_updates")

    fun search(context: Context): Intent = intent(context, "$Scheme://screen/search")

    fun downloads(context: Context): Intent = intent(context, "$Scheme://screen/downloads")

    fun library(context: Context): Intent = intent(context, "$Scheme://screen/library")

    // FE-09: path segments are built with appendPath (percent-escapes `/`,
    // `?`, `#` in untrusted push/scraped values) instead of raw string
    // concatenation, which let a crafted slug forge extra path segments
    // against the `mangaworld://manga/{sourceId}/{slug}` pattern. Navigation
    // decodes the segment back into the original argument.
    fun sourceBrowse(context: Context, sourceId: String): Intent =
        intent(context, pathUri("screen", listOf("source_browse", sourceId)))

    fun detail(context: Context, sourceId: String, slug: String): Intent =
        intent(context, pathUri("manga", listOf(sourceId, slug)))

    fun profile(context: Context, userId: String): Intent =
        intent(context, pathUri("screen", listOf("profile", userId)))

    fun reader(context: Context, sourceId: String, mangaId: String, chapterUrl: String): Intent {
        val uri = Uri.Builder()
            .scheme(Scheme)
            .authority("reader")
            .appendQueryParameter("sourceId", sourceId)
            .appendQueryParameter("mangaId", mangaId)
            .appendQueryParameter("chapterUrl", chapterUrl)
            .build()
        return intent(context, uri)
    }

    fun randomShortcut(context: Context): Intent = Intent(context, RandomShortcutActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private fun pathUri(authority: String, segments: List<String>): Uri =
        Uri.Builder().scheme(Scheme).authority(authority)
            .apply { segments.forEach { appendPath(it) } }
            .build()

    private fun intent(context: Context, uri: String): Intent = intent(context, Uri.parse(uri))

    private fun intent(context: Context, uri: Uri): Intent = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
