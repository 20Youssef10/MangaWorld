package com.exapps.mangaworld.core.util

import java.security.MessageDigest

/**
 * OVER-07: the ONE SHA-256 hex helper. Previously hand-copied at
 * `PluginStore`, `WasmRunnerFactory` (and mirrored by `WasmPluginLoader`)
 * with identical bodies, plus a `[String.sha256]` copy each in
 * `FirebaseSecurityRepository` and `FirebaseMessagingRegistrar` — drift
 * between copies could silently break hash-pin comparisons. All call
 * sites now delegate here.
 *
 * Pure Kotlin + JCA only: no Android dependencies (JVM-CI-safe).
 */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/** Lowercase hex SHA-256 of this string's UTF-8 bytes. */
fun String.sha256(): String = sha256Hex(toByteArray(Charsets.UTF_8))
