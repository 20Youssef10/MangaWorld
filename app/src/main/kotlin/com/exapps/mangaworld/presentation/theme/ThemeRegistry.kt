package com.exapps.mangaworld.presentation.theme

import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.presentation.theme.presets.DarkCoreConfig
import com.exapps.mangaworld.presentation.theme.presets.EmeraldConfig
import com.exapps.mangaworld.presentation.theme.presets.LegacyLightConfig
import com.exapps.mangaworld.presentation.theme.presets.PaperConfig
import com.exapps.mangaworld.presentation.theme.presets.VoidPurpleConfig

/** Shape scale for a persisted shape preference (engine contract). */
fun shapeScaleFor(shape: ThemeShapePreference): Float = when (shape) {
    ThemeShapePreference.DEFAULT -> 1f
    ThemeShapePreference.ROUNDED -> 1.3f
    ThemeShapePreference.SHARP -> 0.45f
}

/** Spacing scale for a persisted density preference (engine contract). */
fun spacingScaleFor(density: ThemeDensityPreference): Float = when (density) {
    ThemeDensityPreference.COMPACT -> 0.85f
    ThemeDensityPreference.STANDARD -> 1f
    ThemeDensityPreference.COMFORTABLE -> 1.15f
}

/**
 * Preset catalogue + pure resolution from persisted settings to a frame.
 *
 * Preset ids are a fixed contract with the settings slice:
 * `"dark_core"`, `"void_purple"`, `"emerald"`, `"paper"`.
 *
 * Resolution rules:
 * - `dark_core` is the only mode-sensitive preset: [AppTheme.DARK] →
 *   DarkCore, [AppTheme.LIGHT] → LegacyLight, [AppTheme.SYSTEM] →
 *   DarkCore when the system is dark, LegacyLight otherwise. This is
 *   exactly the pre-engine light/dark behaviour.
 * - Every other preset resolves to its own config regardless of mode
 *   (a preset *is* a light/dark choice — Paper is light, the rest dark).
 * - Unknown / null ids resolve to DarkCore's mode-appropriate frame.
 * - Shape/density scales and the custom accent are applied last, so
 *   `resolve(...)` with defaults returns the catalogue config itself
 *   (modulo the scale copy, which is value-equal at 1f/1f).
 *
 * No `Context`, no dynamic colours here — dynamic colour is layered on
 * by the legacy `MangaWorldTheme` overload in `Theme.kt`, not by the
 * registry. That keeps this object callable from plain JVM tests.
 */
object ThemeRegistry {

    /**
     * Representative config per preset id (dark_core's representative is
     * its dark frame; the light frame is [LegacyLightConfig]).
     */
    val presets: List<AppThemeConfig> = listOf(
        DarkCoreConfig,
        VoidPurpleConfig,
        EmeraldConfig,
        PaperConfig
    )

    /**
     * Catalogue config by id, resolved through [resolve] so there is exactly
     * one id → frame mapping in the codebase: `dark_core`/unknown/`null` →
     * the DarkCore dark frame, every other preset → its own frame. For known
     * ids the result is value-equal to the [presets] entry (default scales,
     * no custom accent — [AppThemeConfig.withCustomAccent] with `null`
     * returns the receiver unchanged).
     */
    fun getById(id: String?): AppThemeConfig = resolve(id, AppTheme.DARK, systemDark = true)

    /**
     * Whether Material You dynamic colours may apply for the given persisted
     * settings. Dynamic colours apply ONLY to an untouched DarkCore — the
     * default preset (unknown/`null` ids fall back to DarkCore via [getById]),
     * no custom accent, and default shape/density. Any explicit preset or
     * any customisation fully overrides them. This is the single predicate
     * shared by `MainActivity` (the theme call site) and the settings
     * screen's dynamic-colours switch — do not re-derive it at call sites.
     */
    fun dynamicColorsAvailable(
        presetId: String?,
        customAccentArgb: Long?,
        shape: ThemeShapePreference,
        density: ThemeDensityPreference
    ): Boolean =
        getById(presetId).id == "dark_core" &&
            customAccentArgb == null &&
            shape == ThemeShapePreference.DEFAULT &&
            density == ThemeDensityPreference.STANDARD

    fun shapeScaleFor(shape: ThemeShapePreference): Float =
        com.exapps.mangaworld.presentation.theme.shapeScaleFor(shape)

    fun spacingScaleFor(density: ThemeDensityPreference): Float =
        com.exapps.mangaworld.presentation.theme.spacingScaleFor(density)

    fun resolve(
        presetId: String?,
        mode: AppTheme,
        systemDark: Boolean,
        customAccentArgb: Long? = null,
        shape: ThemeShapePreference = ThemeShapePreference.DEFAULT,
        density: ThemeDensityPreference = ThemeDensityPreference.STANDARD
    ): AppThemeConfig {
        val base = when (presetId) {
            "void_purple" -> VoidPurpleConfig
            "emerald" -> EmeraldConfig
            "paper" -> PaperConfig
            else -> when (mode) {
                AppTheme.DARK -> DarkCoreConfig
                AppTheme.LIGHT -> LegacyLightConfig
                AppTheme.SYSTEM -> if (systemDark) DarkCoreConfig else LegacyLightConfig
            }
        }
        return base
            .copy(
                shapeScale = shapeScaleFor(shape),
                spacingScale = spacingScaleFor(density)
            )
            .withCustomAccent(customAccentArgb)
    }
}
