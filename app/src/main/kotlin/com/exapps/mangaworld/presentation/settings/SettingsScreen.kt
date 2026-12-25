package com.exapps.mangaworld.presentation.settings
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exapps.mangaworld.domain.model.*
import com.exapps.mangaworld.presentation.components.AppDialog
import com.exapps.mangaworld.presentation.components.GradientDivider
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.ThemeRegistry
import com.exapps.mangaworld.presentation.theme.customisation.CuratedThemeAccents
import com.exapps.mangaworld.presentation.theme.customisation.ThemeViewModel
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import com.exapps.mangaworld.presentation.utils.normalizeBlacklistInput
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onOpenDiagnostics: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
    themeViewModel: ThemeViewModel = hiltViewModel()
) {
    val app by viewModel.appSettings.collectAsStateWithLifecycle()
    val themePrefs by themeViewModel.preferences.collectAsStateWithLifecycle()
    val reader by viewModel.readerSettings.collectAsStateWithLifecycle()
    val cacheSizeBytes by viewModel.imageCacheSizeBytes.collectAsStateWithLifecycle()
    val backupMessage by viewModel.backupMessage.collectAsStateWithLifecycle()
    var blacklistDialog by remember { mutableStateOf(false) }
    var blacklistText by remember(app.contentBlacklist) { mutableStateOf(app.contentBlacklist.joinToString("\n")) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        // DB-06: this Uri came from this call's CreateDocument picker.
        uri?.let { viewModel.exportBackup(it, createdByPicker = true) }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::importBackup)
    }

    Column(
        Modifier.fillMaxSize().background(MangaColors.Background)
            .verticalScroll(rememberScrollState())
    ) {
        // Header
        Text(
            stringResource(R.string.more_settings), style = MaterialTheme.typography.headlineMedium,
            color = MangaColors.OnSurface, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
        )

        // ── Appearance ────────────────────────────────────────────────────────
        SettingsSection(stringResource(R.string.appearance)) {
            // A stored id the registry no longer knows resolves to DarkCore,
            // so it must not count as an explicit preset here (mode row and
            // dynamic colours stay available; no card is selected below).
            val presetKnown = remember(themePrefs.selectedThemeId) {
                ThemeRegistry.presets.any { it.id == themePrefs.selectedThemeId }
            }
            val explicitPreset = presetKnown && themePrefs.usesExplicitPreset
            // Dynamic colours need one predicate in this screen and in
            // MainActivity: [ThemeRegistry.dynamicColorsAvailable].
            val dynamicAvailable = ThemeRegistry.dynamicColorsAvailable(
                themePrefs.selectedThemeId,
                themePrefs.customAccentArgb,
                themePrefs.shape,
                themePrefs.density
            )
            // Preset picker (theme engine): the four catalogue presets as
            // swatch cards. An explicit preset fixes dark/light, so the mode
            // dropdown and dynamic colours below only apply to DarkCore.
            Text(
                stringResource(R.string.theme),
                style = MaterialTheme.typography.labelLarge,
                color = MangaColors.Cyan,
                modifier = Modifier.padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm)
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.xl, vertical = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                ThemeRegistry.presets.forEach { preset ->
                    val selected = preset.id == themePrefs.selectedThemeId
                    Column(
                        Modifier
                            .width(148.dp)
                            .selectable(
                                selected = selected,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(),
                                role = Role.RadioButton
                            ) {
                                themeViewModel.selectPreset(preset.id)
                            }
                            .background(preset.themeColors.Surface, RoundedCornerShape(MangaCorner.xl))
                            .border(
                                if (selected) BorderStroke(2.dp, MangaColors.Primary)
                                else BorderStroke(1.dp, MangaColors.OutlineVariant),
                                RoundedCornerShape(MangaCorner.xl)
                            )
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .background(
                                    preset.themeColors.Background,
                                    RoundedCornerShape(topStart = MangaCorner.xl, topEnd = MangaCorner.xl)
                                )
                        ) {
                            Row(
                                Modifier
                                    .align(Alignment.CenterStart)
                                    .padding(start = Spacing.md),
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                            ) {
                                listOf(preset.accents.primary, preset.accents.secondary, preset.accents.tertiary).forEach { dot ->
                                    Box(Modifier.size(18.dp).background(dot, CircleShape))
                                }
                            }
                            Box(
                                Modifier
                                    .align(Alignment.CenterEnd)
                                    .padding(end = Spacing.md)
                                    .size(width = 28.dp, height = 18.dp)
                                    .background(preset.themeColors.SurfaceContainer, RoundedCornerShape(MangaCorner.sm))
                            )
                            if (selected) {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MangaColors.Primary,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(Spacing.sm)
                                        .size(18.dp)
                                )
                            }
                        }
                        Text(
                            stringResource(preset.nameRes),
                            style = MaterialTheme.typography.labelLarge,
                            color = MangaColors.OnSurface,
                            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.md)
                        )
                    }
                }
            }
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            if (!explicitPreset) {
                SettingsItem(
                    icon = Icons.Filled.Palette, title = stringResource(R.string.theme),
                    subtitle = stringResource(themePrefs.mode.labelRes)
                ) {
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { expanded = true }) {
                            Text(stringResource(themePrefs.mode.labelRes), color = MangaColors.Cyan)
                            Icon(Icons.Filled.ArrowDropDown, null, tint = MangaColors.Cyan)
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                            modifier = Modifier.background(MangaColors.SurfaceContainer)) {
                            AppTheme.entries.forEach { theme ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(theme.labelRes), color = MangaColors.OnSurface) },
                                    onClick = { themeViewModel.setMode(theme); expanded = false },
                                    leadingIcon = {
                                        if (theme == themePrefs.mode)
                                            Icon(Icons.Filled.Check, null, tint = MangaColors.Primary)
                                    }
                                )
                            }
                        }
                    }
                }
                GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            }
            SwitchItem(
                icon = Icons.Filled.ColorLens,
                title = stringResource(R.string.settings_dynamic_colors),
                subtitle = if (dynamicAvailable) stringResource(R.string.system_color_match)
                else stringResource(R.string.theme_dynamic_preset_note),
                checked = themePrefs.useDynamicColors,
                onCheckedChange = themeViewModel::setDynamicColors,
                enabled = dynamicAvailable
            )
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            // Custom accent: "Default" (preset accent) + six curated swatches.
            // The engine guarantees on-primary contrast for any pick, so these
            // palette literals need no local contrast handling.
            Text(
                stringResource(R.string.theme_custom_accent),
                style = MaterialTheme.typography.labelLarge,
                color = MangaColors.Cyan,
                modifier = Modifier.padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm)
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.xl, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                val defaultSelected = themePrefs.customAccentArgb == null
                val defaultLabel = stringResource(R.string.theme_accent_default)
                Box(
                    Modifier
                        .size(48.dp)
                        .selectable(
                            selected = defaultSelected,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(),
                            role = Role.RadioButton
                        ) {
                            themeViewModel.setCustomAccent(null)
                        }
                        .semantics { contentDescription = defaultLabel },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .background(MangaColors.OutlineVariant, CircleShape)
                            .border(
                                if (defaultSelected) 2.dp else 0.dp,
                                if (defaultSelected) Color.White else Color.Transparent,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (defaultSelected) {
                            Icon(Icons.Filled.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                CuratedThemeAccents.forEach { accent ->
                    val argb = accent.argb
                    val labelRes = accent.labelRes
                    val accentSelected = themePrefs.customAccentArgb == argb
                    val accentLabel = stringResource(labelRes)
                    Box(
                        Modifier
                            .size(48.dp)
                            .selectable(
                                selected = accentSelected,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(),
                                role = Role.RadioButton
                            ) {
                                themeViewModel.setCustomAccent(argb)
                            }
                            .semantics { contentDescription = accentLabel },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .background(Color(argb.toInt()), CircleShape)
                                .border(
                                    if (accentSelected) 2.dp else 0.dp,
                                    if (accentSelected) Color.White else Color.Transparent,
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (accentSelected) {
                                Icon(Icons.Filled.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(Spacing.sm))
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            // Shape + density (engine scales; chips follow the active scheme).
            Text(
                stringResource(R.string.theme_shape),
                style = MaterialTheme.typography.labelLarge,
                color = MangaColors.Cyan,
                modifier = Modifier.padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm)
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.xl, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                val shapeOptions = listOf(
                    ThemeShapePreference.DEFAULT to R.string.theme_shape_default,
                    ThemeShapePreference.ROUNDED to R.string.theme_shape_rounded,
                    ThemeShapePreference.SHARP to R.string.theme_shape_sharp
                )
                shapeOptions.forEach { (shape, labelRes) ->
                    FilterChip(
                        modifier = Modifier.minimumInteractiveComponentSize(),
                        selected = themePrefs.shape == shape,
                        onClick = { themeViewModel.setShape(shape) },
                        label = { Text(stringResource(labelRes)) }
                    )
                }
            }
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            Text(
                stringResource(R.string.theme_density),
                style = MaterialTheme.typography.labelLarge,
                color = MangaColors.Cyan,
                modifier = Modifier.padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.lg, bottom = Spacing.sm)
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.xl, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                val densityOptions = listOf(
                    ThemeDensityPreference.COMPACT to R.string.theme_density_compact,
                    ThemeDensityPreference.STANDARD to R.string.theme_density_standard,
                    ThemeDensityPreference.COMFORTABLE to R.string.theme_density_comfortable
                )
                densityOptions.forEach { (density, labelRes) ->
                    FilterChip(
                        modifier = Modifier.minimumInteractiveComponentSize(),
                        selected = themePrefs.density == density,
                        onClick = { themeViewModel.setDensity(density) },
                        label = { Text(stringResource(labelRes)) }
                    )
                }
            }
            Spacer(Modifier.height(Spacing.sm))
            GradientDivider(Modifier.padding(horizontal = Spacing.xl))
            SwitchItem(
                icon = Icons.Filled.Star,
                title = stringResource(R.string.home_section_featured),
                checked = app.showFeaturedShelf,
                onCheckedChange = viewModel::setShowFeaturedShelf
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.AutoAwesome,
                title = stringResource(R.string.home_suggested),
                checked = app.showSuggestedShelf,
                onCheckedChange = viewModel::setShowSuggestedShelf
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.Whatshot,
                title = stringResource(R.string.home_trending),
                checked = app.showTrendingShelf,
                onCheckedChange = viewModel::setShowTrendingShelf
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            Text(
                stringResource(R.string.sort),
                style = MaterialTheme.typography.labelLarge,
                color = MangaColors.Cyan,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)
            )
            app.homeShelfOrder.forEachIndexed { index, shelf ->
                SettingsItem(
                    icon = when (shelf) {
                        HomeShelf.FEATURED -> Icons.Filled.Star
                        HomeShelf.LATEST -> Icons.Filled.NewReleases
                        HomeShelf.SUGGESTED -> Icons.Filled.AutoAwesome
                        HomeShelf.TRENDING -> Icons.Filled.Whatshot
                    },
                    title = stringResource(shelf.labelRes)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            onClick = {
                                val reordered = app.homeShelfOrder.toMutableList()
                                val other = reordered[index - 1]
                                reordered[index - 1] = shelf
                                reordered[index] = other
                                viewModel.setHomeShelfOrder(reordered)
                            },
                            enabled = index > 0
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowUp,
                                contentDescription = stringResource(R.string.settings_move_up),
                                tint = if (index > 0) MangaColors.PrimaryLight else MangaColors.Muted
                            )
                        }
                        IconButton(
                            onClick = {
                                val reordered = app.homeShelfOrder.toMutableList()
                                val other = reordered[index + 1]
                                reordered[index + 1] = shelf
                                reordered[index] = other
                                viewModel.setHomeShelfOrder(reordered)
                            },
                            enabled = index < app.homeShelfOrder.lastIndex
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = stringResource(R.string.settings_move_down),
                                tint = if (index < app.homeShelfOrder.lastIndex) MangaColors.PrimaryLight else MangaColors.Muted
                            )
                        }
                    }
                }
                if (index < app.homeShelfOrder.lastIndex) {
                    GradientDivider(Modifier.padding(horizontal = 16.dp))
                }
            }
        }

        SettingsSection(stringResource(R.string.privacy_security)) {
            SwitchItem(
                icon = Icons.Filled.Fingerprint,
                title = stringResource(R.string.app_lock_fingerprint),
                subtitle = stringResource(R.string.str_453),
                checked = app.biometricLockEnabled,
                onCheckedChange = viewModel::setBiometricLock
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.Security,
                title = stringResource(R.string.reader_screenshot_blocked),
                subtitle = stringResource(R.string.str_424),
                checked = app.secureReaderEnabled,
                onCheckedChange = viewModel::setSecureReader
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.Visibility,
                title = stringResource(R.string.settings_spoiler_default),
                subtitle = stringResource(R.string.reader_spoiler_collapse),
                checked = app.spoilerCollapseDefault,
                onCheckedChange = viewModel::setSpoilerCollapseDefault
            )
        }

        // ── Reader ────────────────────────────────────────────────────────────
        SettingsSection(stringResource(R.string.settings_reader)) {
            SettingsItem(icon = Icons.Filled.ChromeReaderMode, title = stringResource(R.string.reading_mode),
                subtitle = stringResource(reader.mode.labelRes)) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) {
                        Text(stringResource(reader.mode.labelRes), color = MangaColors.Cyan)
                        Icon(Icons.Filled.ArrowDropDown, null, tint = MangaColors.Cyan)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                        modifier = Modifier.background(MangaColors.SurfaceContainer)) {
                        ReaderMode.entries.forEach { m ->
                            DropdownMenuItem(
                                text = { Text(stringResource(m.labelRes), color = MangaColors.OnSurface) },
                                onClick = { viewModel.setReaderMode(m); expanded = false },
                                leadingIcon = {
                                    if (m == reader.mode) Icon(Icons.Filled.Check, null, tint = MangaColors.Primary)
                                }
                            )
                        }
                    }
                }
            }
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(icon = Icons.Filled.ScreenLockPortrait,
                title = stringResource(R.string.keep_screen_on),
                subtitle = stringResource(R.string.while_reading),
                checked = reader.keepScreenOn,
                onCheckedChange = viewModel::setKeepScreen)
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            // NOTE: the former "auto webtoon detection" toggle was removed — it
            // persisted a preference the reader never consumed (dead setting).
            // The stored preference is retained for backup compatibility.
            SwitchItem(
                icon = Icons.Filled.VisibilityOff,
                title = stringResource(R.string.incognito_browse),
                subtitle = stringResource(R.string.str_371),
                checked = reader.incognitoMode,
                onCheckedChange = viewModel::setIncognito
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.FlashOn,
                title = stringResource(R.string.preload_next_chapter),
                subtitle = stringResource(R.string.str_449),
                checked = reader.smartPrefetchEnabled,
                onCheckedChange = viewModel::setSmartPrefetch
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.TouchApp,
                title = stringResource(R.string.haptic_feedback),
                subtitle = stringResource(R.string.str_282),
                checked = reader.hapticsEnabled,
                onCheckedChange = viewModel::setReaderHaptics
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(icon = Icons.Filled.Tune, title = stringResource(R.string.str_342), subtitle = stringResource(reader.imageFilter.labelRes)) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) {
                        Text(stringResource(reader.imageFilter.labelRes), color = MangaColors.Cyan)
                        Icon(Icons.Filled.ArrowDropDown, null, tint = MangaColors.Cyan)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.background(MangaColors.SurfaceContainer)) {
                        ReaderImageFilter.entries.forEach { filter ->
                            DropdownMenuItem(
                                text = { Text(stringResource(filter.labelRes), color = MangaColors.OnSurface) },
                                onClick = { viewModel.setImageFilter(filter); expanded = false },
                                leadingIcon = {
                                    if (filter == reader.imageFilter) Icon(Icons.Filled.Check, null, tint = MangaColors.Primary)
                                }
                            )
                        }
                    }
                }
            }
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.SkipNext,
                title = stringResource(R.string.auto_next_chapter_alt),
                subtitle = stringResource(R.string.auto_next_chapter),
                checked = reader.autoOpenNextChapter,
                onCheckedChange = viewModel::setAutoOpenNextChapter
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.Groups,
                title = stringResource(R.string.str_069),
                subtitle = stringResource(R.string.show_online_readers),
                checked = reader.showLiveReadersOverlay,
                onCheckedChange = viewModel::setShowLiveReadersOverlay
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.EmojiEmotions,
                title = stringResource(R.string.show_interaction_layer),
                subtitle = stringResource(R.string.str_064),
                checked = reader.showReactionOverlay,
                onCheckedChange = viewModel::setShowReactionOverlay
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.ViewCarousel,
                title = stringResource(R.string.str_445),
                subtitle = stringResource(R.string.str_313),
                checked = reader.dualPageLandscape,
                onCheckedChange = viewModel::setDualPageLandscape
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.VerticalAlignCenter,
                title = stringResource(R.string.str_280),
                subtitle = stringResource(R.string.str_050),
                checked = reader.webtoonAutoStitch,
                onCheckedChange = viewModel::setWebtoonAutoStitch
            )
        }

        // ── Downloads ─────────────────────────────────────────────────────────
        SettingsSection(stringResource(R.string.more_downloads)) {
            SwitchItem(icon = Icons.Filled.Wifi,
                title = stringResource(R.string.str_147),
                subtitle = stringResource(R.string.str_248),
                checked = app.downloadOnWifiOnly,
                onCheckedChange = viewModel::setWifiOnly)
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.CloudDownload,
                title = stringResource(R.string.auto_download_new_chapters),
                subtitle = stringResource(R.string.str_245),
                checked = app.autoDownloadNewChapters,
                onCheckedChange = viewModel::setAutoDownload
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SwitchItem(
                icon = Icons.Filled.DeleteSweep,
                title = stringResource(R.string.auto_delete_read_downloads),
                subtitle = stringResource(R.string.str_206),
                checked = app.autoCleanupReadDownloads,
                onCheckedChange = viewModel::setAutoCleanup
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.Schedule,
                title = stringResource(R.string.str_329),
                subtitle = stringResource(R.string.fmt_021, app.cleanupAfterHours),
                below = {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth()
                            .padding(start = 66.dp, end = 16.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(24, 48, 72).forEach { hours ->
                            FilterChip(
                                modifier = Modifier.minimumInteractiveComponentSize(),
                                selected = app.cleanupAfterHours == hours,
                                onClick = { viewModel.setCleanupHours(hours) },
                                label = { Text(stringResource(R.string.settings_cleanup_hours_value, hours)) },
                                colors = settingsChipColors()
                            )
                        }
                    }
                }
            ) {}
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.Storage,
                title = stringResource(R.string.str_255),
                subtitle = formatBytes(cacheSizeBytes)
            ) {
                OutlinedButton(onClick = viewModel::clearImageCache) { Text(stringResource(R.string.clear)) }
            }
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.Tune,
                title = stringResource(R.string.str_256),
                subtitle = stringResource(R.string.settings_cache_mb_value, app.imageCacheLimitMb),
                below = {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth()
                            .padding(start = 66.dp, end = 16.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(128, 250, 500).forEach { size ->
                            FilterChip(
                                modifier = Modifier.minimumInteractiveComponentSize(),
                                selected = app.imageCacheLimitMb == size,
                                onClick = { viewModel.setImageCacheLimit(size) },
                                label = { Text(stringResource(R.string.settings_cache_mb_value, size)) },
                                colors = settingsChipColors()
                            )
                        }
                    }
                }
            ) {}
        }

        SettingsSection(stringResource(R.string.local_backup)) {
            SettingsItem(
                icon = Icons.Filled.CloudUpload,
                title = stringResource(R.string.str_221),
                subtitle = stringResource(R.string.str_190)
            ) {
                OutlinedButton(onClick = { exportLauncher.launch("MangaWorld-backup.json") }) { Text(stringResource(R.string.export)) }
            }
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.FileOpen,
                title = stringResource(R.string.import_backup),
                subtitle = stringResource(R.string.merge_local_imported)
            ) {
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json")) }) { Text(stringResource(R.string.import_label)) }
            }
        }

        SettingsSection(stringResource(R.string.settings_notifications)) {
            SwitchItem(icon = Icons.Filled.Notifications,
                title = stringResource(R.string.settings_notifications_new_chapters),
                subtitle = stringResource(R.string.str_315),
                checked = app.enableNotifications,
                onCheckedChange = viewModel::setNotifications)
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.Notifications,
                title = stringResource(R.string.alert_mode),
                subtitle = stringResource(app.notificationDeliveryMode.labelRes)
            ) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) {
                        Text(stringResource(app.notificationDeliveryMode.labelRes), color = MangaColors.Cyan)
                        Icon(Icons.Filled.ArrowDropDown, null, tint = MangaColors.Cyan)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.background(MangaColors.SurfaceContainer)) {
                        NotificationDeliveryMode.entries.forEach { mode ->
                            DropdownMenuItem(
                                text = { Text(stringResource(mode.labelRes), color = MangaColors.OnSurface) },
                                onClick = { viewModel.setNotificationMode(mode); expanded = false },
                                leadingIcon = {
                                    if (mode == app.notificationDeliveryMode) Icon(Icons.Filled.Check, null, tint = MangaColors.Primary)
                                }
                            )
                        }
                    }
                }
            }
        }

        SettingsSection(stringResource(R.string.content_control)) {
            SettingsItem(
                icon = Icons.Filled.Block,
                title = stringResource(R.string.blocked_keywords),
                subtitle = if (app.contentBlacklist.isEmpty()) stringResource(R.string.no_blocked_keywords) else stringResource(R.string.fmt_022, app.contentBlacklist.size)
            ) {
                OutlinedButton(onClick = { blacklistText = app.contentBlacklist.joinToString("\n"); blacklistDialog = true }) {
                    Text(stringResource(R.string.manage))
                }
            }
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(
                icon = Icons.Filled.PersonOff,
                title = stringResource(R.string.muted_users),
                subtitle = if (app.mutedUserIds.isEmpty()) stringResource(R.string.no_muted) else stringResource(R.string.fmt_023, app.mutedUserIds.size)
            ) {
                OutlinedButton(onClick = { viewModel.setMutedUserIds(emptySet()) }, enabled = app.mutedUserIds.isNotEmpty()) {
                    Text(stringResource(R.string.clear))
                }
            }
        }

        // ── About ─────────────────────────────────────────────────────────────
        SettingsSection(stringResource(R.string.about_app)) {
            SettingsItem(icon = Icons.Filled.Info, title = stringResource(R.string.settings_version), subtitle = com.exapps.mangaworld.BuildConfig.VERSION_NAME) {}
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            SettingsItem(icon = Icons.Filled.BugReport, title = stringResource(R.string.diagnostics_sources_health), subtitle = stringResource(R.string.str_330)) {
                OutlinedButton(onClick = onOpenDiagnostics) { Text(stringResource(R.string.open)) }
            }
        }

        Spacer(Modifier.height(80.dp))
    }

    if (blacklistDialog) {
        AppDialog(
            onDismissRequest = { blacklistDialog = false },
            title = stringResource(R.string.blocked_keywords),
            confirmText = stringResource(R.string.save),
            onConfirm = {
                viewModel.setContentBlacklist(normalizeBlacklistInput(blacklistText))
                blacklistDialog = false
            },
            dismissText = stringResource(R.string.cancel)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.blacklist_hint))
                OutlinedTextField(
                    value = blacklistText,
                    onValueChange = { blacklistText = it },
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                    placeholder = { Text(stringResource(R.string.blacklist_placeholder), color = MangaColors.Muted) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MangaColors.Primary,
                        unfocusedBorderColor = MangaColors.OutlineVariant,
                        focusedTextColor = MangaColors.OnSurface,
                        unfocusedTextColor = MangaColors.OnSurface
                    )
                )
            }
        }
    }

    backupMessage?.let { message ->
        LaunchedEffect(message) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearBackupMessage()
        }
        Snackbar(
            modifier = Modifier.padding(16.dp),
            containerColor = MangaColors.SurfaceContainer,
            contentColor = MangaColors.OnSurface
        ) { Text(message) }
    }
}

// Localised counterpart of formatDiagnosticBytes (which stays LTR for
// diagnostics logs/tests): an Arabic unit in the string resource keeps the
// number/unit order correct inside RTL text instead of "MB 127.9".
@Composable
private fun formatBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1 -> stringResource(R.string.settings_cache_size_gb_value, String.format(Locale.US, "%.1f", gb))
        mb >= 1 -> stringResource(R.string.settings_cache_size_mb_value, String.format(Locale.US, "%.1f", mb))
        else -> stringResource(R.string.settings_cache_size_kb_value, String.format(Locale.US, "%.0f", kb))
    }
}

// ─── Section Container ────────────────────────────────────────────────────────

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MangaColors.Cyan,
        modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 8.dp)
    )
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(MangaColors.SurfaceContainer, RoundedCornerShape(16.dp))
    ) { content() }
}

// ─── Settings Row ─────────────────────────────────────────────────────────────

// Chip colours mirror GenreChip's tokens (Components.kt): solid Primary
// container with white label when selected, MutedLight label unselected.
// The unselected container is SurfaceHigh (not GenreChip's SurfaceContainer)
// so the chip stays visible on the SurfaceContainer settings card — the
// same pairing the Browse filter sheet uses.
@Composable
private fun settingsChipColors(): FilterChipColors = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MangaColors.Primary,
    selectedLabelColor = Color.White,
    containerColor = MangaColors.SurfaceHigh,
    labelColor = MangaColors.MutedLight
)

@Composable
private fun SettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    // Full-width content rendered under the label row (chip groups). Wide
    // trailing content crushes the weighted title column to ~1-char width,
    // so chip rows belong here instead of in `trailing`.
    below: @Composable () -> Unit = {},
    trailing: @Composable () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                Modifier.size(36.dp)
                    .background(MangaColors.SurfaceHigh, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, null, tint = MangaColors.PrimaryLight, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium, color = MangaColors.OnSurface)
                if (subtitle != null)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MangaColors.Muted)
            }
            trailing()
        }
        below()
    }
}

@Composable
private fun SwitchItem(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    SettingsItem(icon = icon, title = title, subtitle = subtitle) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MangaColors.Primary,
                uncheckedThumbColor = MangaColors.Muted,
                uncheckedTrackColor = MangaColors.SurfaceHigh,
                uncheckedBorderColor = MangaColors.OutlineVariant
            )
        )
    }
}
