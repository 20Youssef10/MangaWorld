package com.exapps.mangaworld.presentation.components

import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.Paparazzi
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme
import org.junit.Rule
import org.junit.Test

/**
 * Paparazzi screenshot tests for design-system components (AND-05 spike).
 *
 * Mirrors [ComponentPreviews] so the rendered components are the ones the
 * previews already exercise. Plain `testDebugUnitTest` runs Paparazzi in
 * report-only mode (it never compares or fails); CI drives
 * `verifyPaparazziDebug` / `recordPaparazziDebug` explicitly — see the
 * Paparazzi steps in `.github/workflows/build.yml`.
 */
class ComponentScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(supportsRtl = true)

    private val sampleManga = MangaItem(
        id = "preview_1",
        slug = "preview",
        title = "عنوان تجريبي للمعاينة",
        coverUrl = "",
        source = SourceId("preview"),
        genres = listOf("أكشن", "مغامرة"),
        status = MangaStatus.ONGOING,
        type = MangaType.MANHWA,
        rating = 8.4f,
        latestChapter = 120,
        isNew = true
    )

    @Test
    fun gradientButtonDark() {
        paparazzi.snapshot {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                GradientButton(text = "زر أساسي", onClick = {})
            }
        }
    }

    @Test
    fun emptyStateDark() {
        paparazzi.snapshot {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                EmptyState(
                    icon = Icons.Filled.SearchOff,
                    title = "لا توجد نتائج",
                    subtitle = "جرّب كلمات مختلفة"
                )
            }
        }
    }

    @Test
    fun mangaCardDark() {
        paparazzi.snapshot {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                MangaCard(sampleManga, onClick = {}, modifier = Modifier.width(160.dp))
            }
        }
    }

    @Test
    fun mangaCardLight() {
        paparazzi.snapshot {
            MangaWorldTheme(darkTheme = false, useDynamicColors = false) {
                MangaCard(sampleManga, onClick = {}, modifier = Modifier.width(160.dp))
            }
        }
    }
}
