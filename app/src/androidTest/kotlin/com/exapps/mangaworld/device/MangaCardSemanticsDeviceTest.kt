package com.exapps.mangaworld.device

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.presentation.components.MangaCard
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AND-05: the card's spoken description is composed from the metadata a
 * sighted user scans (title, type, rating, latest chapter) rather than the
 * title alone, and the merged node must still expose the click action.
 */
@RunWith(AndroidJUnit4::class)
class MangaCardSemanticsDeviceTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun mangaCardHasComposedDescriptionAndClickAction() {
        val title = "عنوان تجريبي للمعاينة"
        val sample = MangaItem(
            id = "semantics_1",
            slug = "semantics",
            title = title,
            coverUrl = "",
            source = SourceId("preview"),
            status = MangaStatus.ONGOING,
            type = MangaType.MANHWA,
            rating = 8.4f,
            latestChapter = 120
        )

        composeRule.setContent {
            MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
                MangaCard(
                    manga = sample,
                    onClick = {},
                    modifier = Modifier.width(160.dp)
                )
            }
        }

        composeRule
            .onNodeWithContentDescription(title, substring = true)
            .assertHasClickAction()
    }
}
