package com.exapps.mangaworld.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme
import com.exapps.mangaworld.presentation.theme.ThemeRegistry

/**
 * Design-system component previews (design audit AND-05). Rendered in
 * Android Studio only; they also compile in every build, which keeps these
 * components' signatures honest.
 */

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

@Preview(showBackground = true, backgroundColor = 0xFF0F0F17)
@Composable
private fun MangaCardPreview() {
    MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
        MangaCard(manga = sampleManga, onClick = {}, modifier = Modifier.width(160.dp))
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFFBF8FF)
@Composable
private fun MangaCardLightPreview() {
    MangaWorldTheme(darkTheme = false, useDynamicColors = false) {
        MangaCard(manga = sampleManga, onClick = {}, modifier = Modifier.width(160.dp))
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0F0F17)
@Composable
private fun ComponentsPreview() {
    MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
        Column(Modifier.padding(16.dp)) {
            SectionHeader(title = "قسم تجريبي", onSeeAll = {})
            GradientButton(text = "زر أساسي", onClick = {})
            GenreChip(label = "أكشن", selected = true, onClick = {})
            GenreChip(label = "كوميديا", selected = false)
            StatusBadge(status = MangaStatus.ONGOING)
            TypeBadge(type = MangaType.MANGA)
            EmptyState(
                icon = Icons.Filled.SearchOff,
                title = "لا توجد نتائج",
                subtitle = "جرّب كلمات مختلفة"
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0F0F17)
@Composable
private fun TypographyPreview() {
    MangaWorldTheme(darkTheme = true, useDynamicColors = false) {
        Column(Modifier.padding(16.dp)) {
            androidx.compose.material3.Text(
                "عنوان رئيسي",
                style = MaterialTheme.typography.headlineMedium
            )
            androidx.compose.material3.Text(
                "نص أساسي للقراءة الطويلة هنا",
                style = MaterialTheme.typography.bodyMedium
            )
            androidx.compose.material3.Text(
                "وسم صغير",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

// ─── Theme-engine preset previews ────────────────────────────────────────────
// One preview per catalogue preset beyond DarkCore (which the previews above
// already cover via the legacy overload). Each wraps the shared sample in the
// engine config resolved from the registry by preset id.

@Composable
private fun ThemePresetPreviewContent() {
    Column(
        Modifier.background(MangaColors.Background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "عنوان رئيسي",
            style = MaterialTheme.typography.titleLarge,
            color = MangaColors.OnSurface
        )
        Text(
            "نص أساسي للقراءة الطويلة هنا",
            style = MaterialTheme.typography.bodyMedium,
            color = MangaColors.OnSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(18.dp).background(MangaColors.Primary, CircleShape))
            Box(Modifier.size(18.dp).background(MangaColors.Cyan, CircleShape))
            Box(Modifier.size(18.dp).background(MangaColors.Pink, CircleShape))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .background(MangaColors.SurfaceContainer, RoundedCornerShape(MangaCorner.xl))
        )
        GradientButton(text = "زر أساسي", onClick = {})
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0D0817)
@Composable
private fun VoidPurpleThemePreview() {
    MangaWorldTheme(config = ThemeRegistry.getById("void_purple")) {
        ThemePresetPreviewContent()
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF08120E)
@Composable
private fun EmeraldThemePreview() {
    MangaWorldTheme(config = ThemeRegistry.getById("emerald")) {
        ThemePresetPreviewContent()
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFFAF5EC)
@Composable
private fun PaperThemePreview() {
    MangaWorldTheme(config = ThemeRegistry.getById("paper")) {
        ThemePresetPreviewContent()
    }
}
