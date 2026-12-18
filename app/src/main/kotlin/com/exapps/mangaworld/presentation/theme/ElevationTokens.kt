package com.exapps.mangaworld.presentation.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Elevation scale (Material3 elevation levels expressed in dp).
 *
 * Audit finding (2026-12-18, `tmp/review/theme-engine-audit-2026-12-18.md`):
 * the app contains **no** `.shadow(...)` calls and **no** explicit
 * `elevation =` on `Card`/`Button`/`AlertDialog` anywhere in
 * `app/src/main/kotlin`. Every surface therefore renders at its Material3
 * default elevation, with exactly one app-level override:
 *
 * - `NavigationBar(tonalElevation = 0.dp)` in `MainActivity.kt`
 *   (`MangaBottomBar`) — [navigationBar].
 *
 * The tokens below therefore *record* today's effective values rather than
 * introduce new ones (audit gate: tokens must equal current behaviour at
 * scale 1):
 *
 * | token | value | source of today's value |
 * |---|---|---|
 * | [none] | 0.dp | M3 filled `Card` / `Button` defaults (`CardDefaults.elevation()`, `ButtonDefaults.elevation()` both default to 0.dp at rest) |
 * | [level1] | 1.dp | M3 `ElevatedCard` default |
 * | [level2] | 3.dp | M3 elevation level 2 (menus / lower sheets) |
 * | [dialog] | 6.dp | M3 `AlertDialog` default tonal elevation (level 3) — `AppDialog` does not override it |
 * | [level4] | 8.dp | M3 elevation level 4 |
 * | [level5] | 12.dp | M3 elevation level 5 (top sheets) |
 * | [navigationBar] | 0.dp | explicit app override, `MainActivity.kt` `MangaBottomBar` |
 *
 * Elevations are intentionally **not** multiplied by the density scale:
 * density scales layout gaps (`Spacing`), not shadow depth.
 */
object ElevationTokens {
    val none: Dp = 0.dp
    val level1: Dp = 1.dp
    val level2: Dp = 3.dp
    val dialog: Dp = 6.dp
    val level4: Dp = 8.dp
    val level5: Dp = 12.dp

    /** Effective today: the app explicitly sets `tonalElevation = 0.dp`. */
    val navigationBar: Dp = 0.dp

    /** Effective today: filled Material3 `Card` at rest. */
    val card: Dp = none

    /** Effective today: Material3 `Button` at rest. */
    val button: Dp = none
}
