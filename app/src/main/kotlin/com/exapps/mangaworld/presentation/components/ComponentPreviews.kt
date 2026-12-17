package com.exapps.mangaworld.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.presentation.theme.MangaWorldTheme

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
