package com.exapps.mangaworld.core.source.sync

/**
 * Document-level distribution failure (D9): the whole index was rejected
 * (structural parse failure — per-entry malformations are skipped, not
 * fatal). Extends [IllegalStateException] so existing handling still
 * applies; the worker matches this type to skip `recordSyncCompleted`,
 * keeping the 12 h boot-stale lane as the retry instead of going dark
 * until the next 24 h periodic run.
 */
class IndexRejectedException(message: String) : IllegalStateException(message)
