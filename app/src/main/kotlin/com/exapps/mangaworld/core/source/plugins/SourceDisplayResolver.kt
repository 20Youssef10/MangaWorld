package com.exapps.mangaworld.core.source.plugins

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * UI-layer display resolution for plugins (replaces enum `nameRes`/`logoRes` call sites).
 *
 * Name precedence: requested locale → Arabic → APK string resource. Remote `logoUrl`
 * (Phase 2, Coil-loaded) is resolved by callers; this only serves bundled fallbacks.
 */
@Singleton
class SourceDisplayResolver @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun name(plugin: SourcePlugin, locale: String = "ar"): String =
        plugin.descriptor.names[locale]
            ?: plugin.descriptor.names["ar"]
            ?: plugin.descriptor.names["en"]
            // Remote manifests may carry a single locale: prefer any signed name
            // over the APK fallback (which for remotes is only "unknown source").
            ?: plugin.descriptor.names.values.firstOrNull()
            ?: context.getString(plugin.display.nameRes)

    fun nameFor(registry: SourceRegistry, id: String, locale: String = "ar"): String? =
        registry.pluginFor(id)?.let { name(it, locale) }

    fun logoRes(plugin: SourcePlugin): Int = plugin.display.logoRes

    fun logoResFor(registry: SourceRegistry, id: String): Int? =
        registry.pluginFor(id)?.let { logoRes(it) }

    /** Absolute logo URL for a registry plugin (logo-as-data, slice 4). */
    fun logoUrl(plugin: SourcePlugin): String? = resolveLogoUrl(plugin.descriptor.logo)

    companion object {
        /**
         * Resolves a manifest `logo` ref to an absolute URL (Train A slice 4):
         * - null/blank -> null (caller falls back to `logoRes`/letter avatar);
         * - absolute `https://` -> as-is (the manifest parser already
         *   host-validates these against the manifest host set/Cloudinary);
         * - anything else (relative path, rooted path) -> resolved against
         *   [PluginDistribution.DEFAULT_BASE_URL], the distribution origin
         *   that also serves `plugin.json`/`source.js` siblings.
         *
         * Defensive bounds mirror the parser's logo rules for the lenient
         * preview path: length ≤ 512, no whitespace/control chars, no `..`
         * path segment, https only for absolute refs. Anything else is null
         * (render the fallback), never a guessed URL.
         */
        fun resolveLogoUrl(logo: String?): String? {
            val raw = logo?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (raw.length > 512) return null
            if (raw.any { it.isWhitespace() || it < ' ' }) return null
            if ("://" in raw) {
                return raw.takeIf { it.lowercase().startsWith("https://") }
            }
            // A scheme-like prefix (`javascript:`, `data:`, …) before any
            // path separator is not a relative path — refuse, never resolve.
            val colon = raw.indexOf(':')
            val slash = raw.indexOf('/')
            if (colon >= 0 && (slash < 0 || colon < slash)) return null
            if (raw.split("/").contains("..")) return null
            return PluginDistribution.DEFAULT_BASE_URL.trimEnd('/') + "/" + raw.trimStart('/')
        }
    }
}
