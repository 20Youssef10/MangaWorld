package com.exapps.mangaworld.presentation.components

import android.content.Context
import com.exapps.mangaworld.R
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import coil3.imageLoader
import coil3.network.httpHeaders
import coil3.network.NetworkHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import com.exapps.mangaworld.core.firebase.withFirebaseTrace
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.presentation.theme.LocalComponentTokens
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.animatorScaleZero

// ─── Manga Cover Card ─────────────────────────────────────────────────────────

@Composable
fun MangaCard(
    manga: MangaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showRating: Boolean = true
) {
    // Spoken description includes the metadata sighted users scan on the card
    // (type, rating, latest chapter) instead of replacing it with the title.
    val typeLabel = when (manga.type) {
        MangaType.MANGA -> stringResource(R.string.manga)
        MangaType.MANHWA -> stringResource(R.string.manhwa)
        MangaType.MANHUA -> stringResource(R.string.manhua)
        else -> null
    }
    val description = listOfNotNull(
        manga.title,
        typeLabel,
        if (showRating) manga.rating?.let { stringResource(R.string.cd_rating_value, stringResource(R.string.rating_value_format, it)) } else null,
        manga.latestChapter?.let { stringResource(R.string.fmt_059, it) }
    ).joinToString(stringResource(R.string.cd_join_separator))
    // Glass card (v8): translucent surface + glow + gradient hairline instead of
    // an opaque elevated Card. Content structure unchanged.
    Column(
        modifier = modifier
            .glassSurface(
                cornerRadius = MangaCorner.xl,
                shape = RoundedCornerShape(MangaCorner.xl),
                glowColors = MangaColors.GradientPurpleCyan,
                // Restraint (audit Phase 3): grid cards keep a hint of the
                // brand glow instead of the full hero treatment.
                glowIntensity = 0.55f
            )
            .clip(RoundedCornerShape(MangaCorner.xl))
            .clickable(onClickLabel = manga.title, role = Role.Button) { onClick() }
            .semantics(mergeDescendants = true) {
                contentDescription = description
            }
    ) {
        Box {
            // Cover image
            MangaCover(
                url = manga.coverUrl,
                contentDescription = manga.title,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.67f)
            )
            // Type badge
            if (manga.type != MangaType.UNKNOWN) {
                TypeBadge(
                    type = manga.type,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                )
            }
            // Rating
            if (showRating && manga.rating != null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .background(Color(0xE6000000), RoundedCornerShape(4.dp))  // 90% black for better contrast
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(Icons.Filled.Star, null, tint = MangaColors.Yellow, modifier = Modifier.size(10.dp))
                    Text(stringResource(R.string.rating_value_format, manga.rating), style = MaterialTheme.typography.labelSmall, color = Color.White)
                }
            }
            // New badge
            if (manga.isNew) {
                Text(
                    stringResource(R.string.new_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .background(
                            Brush.horizontalGradient(MangaColors.GradientPurpleCyan),
                            RoundedCornerShape(4.dp)
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            // Bottom gradient
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.4f)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000)))
                    )
            )
        }
        // Title & info
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            com.exapps.mangaworld.presentation.theme.LocalizedText(
                manga.title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                color = MangaColors.OnSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (manga.latestChapter != null) {
                Text(
                    stringResource(R.string.fmt_059, manga.latestChapter),
                    style = MaterialTheme.typography.labelSmall,
                    color = MangaColors.PrimaryLight,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

// ─── Manga Cover Image ────────────────────────────────────────────────────────

/**
 * Centred app-logo placeholder for cover slots. Loading renders it dimmed
 * (pending signal, softens the pop-in); error renders it full. Always
 * `Fit` + circle-clipped — never the old full-bleed `Crop` error painter,
 * which cropped the square vector's edges into portrait boxes. Decorative:
 * cards already merge a spoken description, so no contentDescription here.
 */
@Composable
private fun CoverPlaceholder(error: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(MangaColors.SurfaceContainer),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_cover_placeholder),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth(if (error) 0.68f else 0.62f)
                .clip(CircleShape)
                .alpha(if (error) 1f else 0.35f)
        )
    }
}

@Composable
fun MangaCover(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    headers: Map<String, String> = emptyMap()
) {
    val ctx = LocalContext.current
    SubcomposeAsyncImage(
        model = ImageRequest.Builder(ctx)
            .data(url)
            .crossfade(300)
            // Covers are small decode-capped bitmaps: full ARGB + hardware
            // bitmaps keep gradients/colour accurate (the RGB_565 software
            // path banded cover art and was the lowest-fidelity image in the app).
            .precision(Precision.INEXACT)
            .withFirebaseTrace("manga_cover")
            .httpHeaders(
                NetworkHeaders.Builder().apply {
                    headers.forEach { (k, v) -> add(k, v) }
                }.build()
            )
            .build(),
        imageLoader = ctx.imageLoader,
        contentDescription = contentDescription,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(MangaColors.SurfaceContainer),
        loading = { CoverPlaceholder(error = false, modifier = Modifier.fillMaxSize()) },
        error = { CoverPlaceholder(error = true, modifier = Modifier.fillMaxSize()) }
    )
}

// ─── Type Badge ───────────────────────────────────────────────────────────────

@Composable
fun TypeBadge(type: MangaType, modifier: Modifier = Modifier) {
    val (bg, text) = when (type) {
        MangaType.MANGA  -> Color(0xCC000033) to stringResource(R.string.manga)    // 80% alpha for contrast
        MangaType.MANHWA -> Color(0xCC001133) to stringResource(R.string.manhwa)
        MangaType.MANHUA -> Color(0xCC330011) to stringResource(R.string.manhua)
        else             -> return
    }
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier
            .background(bg, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    )
}

// ─── Status Badge ─────────────────────────────────────────────────────────────

@Composable
fun StatusBadge(status: MangaStatus, modifier: Modifier = Modifier) {
    val (bg, fg) = when (status) {
        MangaStatus.ONGOING    -> Color(0x3366BB44) to MangaColors.OngoingColor    // 20% alpha
        MangaStatus.COMPLETED  -> Color(0x33888888) to MangaColors.CompletedColor
        MangaStatus.CANCELLED  -> Color(0x33BB2222) to MaterialTheme.colorScheme.error
        MangaStatus.HIATUS     -> Color(0x33FF9800) to MangaColors.HiatusColor
        MangaStatus.UNKNOWN    -> Color(0x33888888) to MangaColors.Muted
    }
    Text(
        stringResource(status.labelRes),
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier = modifier
            .background(bg, RoundedCornerShape(100.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

// ─── Source Badge ─────────────────────────────────────────────────────────────

@Composable
fun SourceBadge(sourceName: String, modifier: Modifier = Modifier) {
    // Glass pill (v8): translucent fill + hairline border instead of opaque chip.
    // Takes a resolved display name — callers resolve via SourceUiMapper (never hardcode).
    Text(
        sourceName,
        style = MaterialTheme.typography.labelSmall,
        color = MangaColors.MutedLight,
        modifier = modifier
            .glassSurface(
                cornerRadius = MangaCorner.xs,
                shape = RoundedCornerShape(MangaCorner.xs),
                glowColors = listOf(MangaColors.OutlineVariant, MangaColors.OutlineVariant),
                baseAlpha = 0.55f,
                glowIntensity = 0.3f
            )
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

// ─── Section Header ───────────────────────────────────────────────────────────

@Composable
fun SectionHeader(
    title: String,
    onSeeAll: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Glow accent bar — mirrors the widget card header language (v8).
            Box(
                Modifier
                    .size(width = 4.dp, height = 18.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Brush.verticalGradient(MangaColors.GradientPurpleCyan))
            )
            Spacer(Modifier.width(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MangaColors.OnSurface,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
        }
        if (onSeeAll != null) {
            TextButton(onClick = onSeeAll) {
                Text(
                    stringResource(R.string.see_all),
                    style = MaterialTheme.typography.bodySmall,
                    color = MangaColors.Cyan
                )
            }
        }
    }
}

// ─── Shimmer Effect ───────────────────────────────────────────────────────────

@Composable
fun ShimmerBox(modifier: Modifier = Modifier, shape: RoundedCornerShape = RoundedCornerShape(8.dp)) {
    // Reduced-motion: render a static placeholder instead of the infinite
    // shimmer sweep (see animatorScaleZero in Theme.kt).
    val ctx = LocalContext.current
    if (ctx.animatorScaleZero()) {
        Box(modifier.clip(shape).background(MangaColors.SurfaceContainer))
        return
    }
    val transition = rememberInfiniteTransition(label = "shimmer")
    val translateAnim by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_translate"
    )
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        MangaColors.SurfaceContainer,
                        MangaColors.SurfaceHigh,
                        MangaColors.SurfaceContainer
                    ),
                    start = Offset(translateAnim - 500f, 0f),
                    end = Offset(translateAnim, 0f)
                )
            )
    )
}

// ─── Gradient Divider ─────────────────────────────────────────────────────────

@Composable
fun GradientDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(Color.Transparent, MangaColors.OutlineVariant, Color.Transparent)
                )
            )
    )
}

// ─── Empty State ──────────────────────────────────────────────────────────────

@Composable
fun EmptyState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    illustrationRes: Int? = null
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (illustrationRes != null) {
            Image(
                painter = painterResource(illustrationRes),
                contentDescription = null,
                modifier = Modifier.size(112.dp)
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MangaColors.OutlineVariant,
                modifier = Modifier.size(64.dp)
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = MangaColors.MutedLight,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        if (subtitle != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MangaColors.Muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
        if (action != null) {
            Spacer(Modifier.height(24.dp))
            action()
        }
    }
}

// ─── Gradient Button ──────────────────────────────────────────────────────────

@Composable
fun GradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    // Solid accessible primary container: white on #7C4DFF is 4.81:1, while the
    // old purple→cyan gradient fell to 2.91:1 mid-label and 1.54:1 at the cyan
    // end (below WCAG AA for the 16sp label). The brand gradient stays as the
    // halo and the hairline border.
    val buttonShape = LocalComponentTokens.current.buttonShape
    Box(
        modifier = modifier
            .then(
                if (enabled) {
                    Modifier.glowHalo(
                        cornerRadius = MangaCorner.xl,
                        color = MangaColors.Primary,
                        intensity = 0.55f
                    )
                } else {
                    Modifier
                }
            )
            .clip(buttonShape)
            .background(
                if (enabled) MangaColors.Primary else MangaColors.Muted
            )
            .border(
                width = 1.dp,
                brush = Brush.horizontalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.35f),
                        Color.Transparent,
                        MangaColors.Cyan.copy(alpha = 0.35f)
                    )
                ),
                shape = buttonShape
            )
            .clickable(enabled = enabled, role = Role.Button) { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ─── Genre Chip ───────────────────────────────────────────────────────────────

@Composable
fun GenreChip(
    label: String,
    selected: Boolean,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    // Selected chip uses the solid primary container (4.81:1 with white text);
    // a null onClick renders a non-interactive tag (no ripple, no role).
    val bg = if (selected) MangaColors.Primary else MangaColors.SurfaceContainer
    val textColor = if (selected) Color.White else MangaColors.MutedLight
    val chipShape = LocalComponentTokens.current.chipShape

    Box(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.glowHalo(cornerRadius = MangaCorner.pill, color = MangaColors.Cyan, intensity = 0.40f)
                } else {
                    Modifier.glassSurface(
                        cornerRadius = MangaCorner.pill,
                        shape = chipShape,
                        glowColors = listOf(MangaColors.OutlineVariant, MangaColors.OutlineVariant),
                        baseAlpha = 0.55f,
                        glowIntensity = 0.35f
                    )
                }
            )
            .clip(chipShape)
            .background(bg)
            .then(
                if (onClick != null) {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 14.dp, vertical = 7.dp)
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = textColor)
    }
}

// ─── Loading Indicator ────────────────────────────────────────────────────────

@Composable
fun MangaLoadingIndicator(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            color = MangaColors.Primary,
            strokeWidth = 2.dp,
            modifier = Modifier.size(32.dp)
        )
    }
}
