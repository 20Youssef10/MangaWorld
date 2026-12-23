package com.exapps.mangaworld.core.util

import java.util.concurrent.ConcurrentHashMap

/**
 * IMG-08: in-process registry of chapters currently open in the
 * reader. The reader registers on load and unregisters on clear/chapter
 * switch; `ChapterCleanupWorker` consults it before deleting downloaded
 * files so scheduled cleanup never deletes pages under live `file://`
 * loads.
 *
 * Identity is the exact `(mangaId, chapterUrl)` pair the cleanup worker
 * is handed — no normalisation, matching the worker's keys. In-memory
 * only by design: a process death clears the registry, and a chapter
 * cannot be open in a dead process.
 */
object ActiveChapterRegistry {

    private val active: MutableSet<Pair<String, String>> =
        ConcurrentHashMap.newKeySet<Pair<String, String>>()

    fun register(mangaId: String, chapterUrl: String) {
        active.add(mangaId to chapterUrl)
    }

    fun unregister(mangaId: String, chapterUrl: String) {
        active.remove(mangaId to chapterUrl)
    }

    fun isActive(mangaId: String, chapterUrl: String): Boolean =
        active.contains(mangaId to chapterUrl)
}
