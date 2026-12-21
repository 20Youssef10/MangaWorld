package com.exapps.mangaworld.core.source.sync

import com.exapps.mangaworld.core.source.plugins.SourcePlugin

/**
 * Post-activation read smoke: the previous verified version is retained until
 * the new one proves it can serve. Failures roll back automatically.
 */
sealed interface PostSmoke {
    /** Live read probe (default in prod): `getHomeData` must succeed in budget. */
    data class Network(val timeoutMs: Long = 60_000L) : PostSmoke

    /** Tests / Lab: caller-decided. */
    data class Custom(val fn: suspend (SourcePlugin) -> Boolean) : PostSmoke

    /** Skip the probe (tests proving pointer mechanics, never prod). */
    data object Disabled : PostSmoke
}
