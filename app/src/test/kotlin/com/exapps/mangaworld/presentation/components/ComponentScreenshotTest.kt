package com.exapps.mangaworld.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme
import org.junit.Rule
import org.junit.Test

/**
 * Paparazzi smoke screenshot (spike/jdk21-paparazzi, 2026-12-22).
 *
 * One deterministic composable cluster mirroring the [ComponentsPreview]
 * pattern in main sources (SectionHeader + GradientButton + GenreChip on
 * the dark theme) — no Coil/network/async content, so the golden is
 * reproducible on any runner. Goldens are recorded in CI
 * (`paparazzi-record.yml` → artifact → commit under `src/test/snapshots`)
 * and verified implicitly by every `:app:testDebugUnitTest` run.
 */
class ComponentScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5
    )

    @Test
    fun componentsDark() {
        paparazzi.snapshot {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                Column(Modifier.padding(16.dp)) {
                    SectionHeader(title = "قسم تجريبي", onSeeAll = {})
                    GradientButton(text = "زر أساسي", onClick = {})
                    GenreChip(label = "أكشن", selected = true, onClick = {})
                    GenreChip(label = "كوميديا", selected = false)
                }
            }
        }
    }
}
