package com.exapps.mangaworld.widgets
import com.exapps.mangaworld.R

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.exapps.mangaworld.core.data.ContinueReadingWidgetData
import com.exapps.mangaworld.core.integration.AppLaunchIntents
import com.exapps.mangaworld.core.widget.WidgetEntryPoint
import dagger.hilt.android.EntryPointAccessors
import androidx.glance.LocalContext

class ContinueReadingWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(
        setOf(DpSize(140.dp, 140.dp), DpSize(180.dp, 220.dp), DpSize(240.dp, 240.dp))
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val entryPoint = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java)
        val settings = entryPoint.widgetSettingsManager()
        val data = try { entryPoint.widgetDataRepository().getContinueReading() } catch (_: Exception) { null }
        // Decode ONCE, before provideContent: SizeMode.Responsive invokes
        // provideContent per size bucket, and at target 37 system_server
        // counts total RemoteViews bitmap bytes per update against
        // 6 x W x H and throws past it. One shared, bounded bitmap instance
        // (capped dimensions, RGB_565 for opaque covers) is deduplicated
        // across every bucket instead of multiplying counted memory.
        val cover = try { entryPoint.widgetDataRepository().loadCoverBitmap(data?.coverUrl, width = 320, height = 440) } catch (_: Exception) { null }
        val coverProvider = cover?.let { ImageProvider(boundWidgetBitmap(it)) }
        provideContent {
            MangaWidgetTheme(context, settings.getWidgetTheme()) {
                ContinueReadingContent(data = data, coverProvider = coverProvider, settings = settings, context = context)
            }
        }
    }

    override fun onCompositionError(context: Context, glanceId: GlanceId, appWidgetId: Int, throwable: Throwable) {
        // Zero-bitmap fallback: a text-only RemoteViews can never trip the
        // target-37 bitmap-memory cap that a failed composition may have hit.
        val fallback = RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, context.getString(R.string.widget_loading))
        }
        AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, fallback)
    }
}

private const val MAX_COVER_WIDTH_PX = 320
private const val MAX_COVER_HEIGHT_PX = 440

/**
 * Bounds a decoded cover for RemoteViews shipping: aspect-preserving cap at
 * the widget loader's request size (320x440), then RGB_565 for opaque bitmaps
 * (halves counted bytes; alpha-bearing covers keep ARGB so transparency is
 * not flattened to black). Any failure keeps the original bitmap — still
 * size-capped by the Coil request — rather than losing the cover.
 */
private fun boundWidgetBitmap(source: Bitmap): Bitmap {
    val capped = if (source.width > MAX_COVER_WIDTH_PX || source.height > MAX_COVER_HEIGHT_PX) {
        val scale = minOf(
            MAX_COVER_WIDTH_PX.toFloat() / source.width,
            MAX_COVER_HEIGHT_PX.toFloat() / source.height
        )
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        runCatching { Bitmap.createScaledBitmap(source, width, height, true) }.getOrDefault(source)
    } else {
        source
    }
    if (capped.config == Bitmap.Config.RGB_565 || capped.hasAlpha()) return capped
    return runCatching { capped.copy(Bitmap.Config.RGB_565, false) }.getOrNull() ?: capped
}

class ContinueReadingWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ContinueReadingWidget()
}

@Composable
private fun ContinueReadingContent(
    data: ContinueReadingWidgetData?,
    coverProvider: ImageProvider?,
    settings: WidgetSettingsManager,
    context: Context
) {
    val size = LocalSize.current
    val showCover = settings.isShowCovers()
    val showTitles = settings.isShowTitles()
    val transparentBg = settings.isTransparentBg()

    WidgetCard(
        title = LocalContext.current.getString(R.string.widget_tab_continue),
        showTitle = showTitles,
        transparentBg = transparentBg
    ) {
        if (data == null) {
            WidgetEmptyState(
                title = LocalContext.current.getString(R.string.widget_empty_reading),
                subtitle = LocalContext.current.getString(R.string.widget_empty_reading_hint),
                intent = AppLaunchIntents.home(context),
                actionLabel = LocalContext.current.getString(R.string.widget_open_app),
            )
            return@WidgetCard
        }

        if (coverProvider != null) {
            WidgetCover(provider = coverProvider, description = data.title, showCover = showCover)
            Spacer(GlanceModifier.height(10.dp))
        }
        if (showTitles) {
            Text(
                text = data.title,
                maxLines = if (size.width < 170.dp) 1 else 2,
                style = TextStyle(
                    color = GlanceTheme.colors.onSurface,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            Spacer(GlanceModifier.height(4.dp))
        }
        Text(
            text = data.chapterLabel,
            style = TextStyle(
                color = GlanceTheme.colors.onSurfaceVariant,
                fontSize = 12.sp
            )
        )
        Spacer(GlanceModifier.height(8.dp))

        // Progress bar
        if (data.progressPercent > 0) {
            val progressFraction = (data.progressPercent / 100f).coerceIn(0f, 1f)
            // Glance has no weight-with-fraction; derive inner width from LocalSize.
            // WidgetCard pads 14.dp per side — the fill must not overshoot the track.
            val fillWidth = ((size.width.value - 28).coerceAtLeast(0f) * progressFraction).dp
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .cornerRadius(3.dp)
                        .background(GlanceTheme.colors.surfaceVariant)
                ) {
                    Box(
                        modifier = GlanceModifier
                            .width(fillWidth)
                            .fillMaxHeight()
                            .background(GlanceTheme.colors.primary)
                    ) {}
                }
                Spacer(GlanceModifier.width(6.dp))
                Text(
                    text = "${data.progressPercent}%",
                    style = TextStyle(
                        color = GlanceTheme.colors.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
            }
            Spacer(GlanceModifier.height(10.dp))
        } else {
            Spacer(GlanceModifier.height(12.dp))
        }

        WidgetPrimaryButton(
            label = LocalContext.current.getString(R.string.widget_action_read),
            intent = AppLaunchIntents.reader(context, data.sourceId, data.mangaId, data.chapterUrl)
        )
    }
}
